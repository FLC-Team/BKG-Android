package cn.flc.bk

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.ControlPreferences
import cn.flc.bk.player.PlayerBackground
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated Android preference files, no selected user images. Model grants per document,
 * including a commit that updates SharedPreferences in memory but reports a disk error.
 */
@RunWith(AndroidJUnit4::class)
class PlayerPictureDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = UUID.randomUUID().toString()
    private val appearancePrefs = app.getSharedPreferences("theme-$id", Context.MODE_PRIVATE)
    private val prefs = app.getSharedPreferences("player-$id", Context.MODE_PRIVATE)
    private val reject = AtomicBoolean(false)
    private var onTentative: (() -> Unit)? = null
    private val store = object : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val editor = prefs.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    val success = editor.commit()
                    onTentative?.invoke()
                    return success && !reject.getAndSet(false)
                }
            }
        }
    }
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = when (name) {
            "lyrics" -> store
            "preferences" -> appearancePrefs
            else -> error("Unexpected preferences")
        }
    }
    private val red = "content://fixture/image/red"
    private val blue = "content://fixture/image/blue"
    private val held = mutableSetOf<String>()
    private val access = object : ImageAccess {
        override fun held(document: String) = document in held
        override fun take(document: String) { assertTrue(held.add(document)) }
        override fun verify(document: String) { assertTrue(document in held) }
        override fun release(document: String) { assertTrue(held.remove(document)) }
    }
    private val controls = ControlPreferences(true, true, PlayerBackground("custom", 74, false))

    @org.junit.After fun cleanup() {
        app.deleteSharedPreferences("theme-$id")
        app.deleteSharedPreferences("player-$id")
    }

    private suspend fun mainPicture(next: String?) = pictureLock.withLock {
        context.saveBackground(savedBackground(appearancePrefs), next?.let { BackgroundChoice(it) }, null, access)
    }

    @Test fun sharingChangingAndRemovingRetainOnlyNeededGrants() = runBlocking {
        val initial = PlayerPicture()
        val own = PlayerPicture(red, true)
        val follow = own.copy(independent = false)
        assertTrue(prefs.edit().putInt("style", 25).commit())
        mainPicture(red)
        assertTrue(context.commitPlayerPicture(initial, own, controls, ControlPreferences(), access = access))
        assertEquals(ImageGrant(red, true), prefs.pictureGrant())
        assertEquals(controls, prefs.readControls())
        mainPicture(blue)
        assertEquals(setOf(red, blue), held)
        assertTrue(context.commitPlayerPicture(own, follow, controls, controls, access = access))
        assertEquals(ImageGrant(red, true), prefs.pictureGrant())
        assertFalse(context.commitPlayerPicture(own, initial, controls, controls, access = access))
        assertEquals(setOf(red, blue), held)
        held.remove(red)
        assertTrue(context.commitPlayerPicture(follow, own, controls, controls, reselected = true, access = access))
        assertEquals(setOf(red, blue), held)
        val shared = PlayerPicture(blue, true)
        assertTrue(context.commitPlayerPicture(own, shared, controls, controls, access = access))
        assertEquals(setOf(blue), held)
        assertTrue(context.commitPlayerPicture(shared, initial, controls, controls, access = access))
        assertEquals(ImageGrant(), prefs.pictureGrant())
        assertEquals(setOf(blue), held)
        mainPicture(null)
        assertTrue(held.isEmpty())
        assertEquals(25, prefs.getInt("style", 0))
    }

    @Test fun brokenChoiceStaysIndependentUntilExplicitlyRemoved() = runBlocking {
        mainPicture(red)
        val key = "playerPicture.v1"
        val broken = """{"document":"$blue","independent":true,"owned":"true"}"""
        assertTrue(prefs.edit().putString(key, broken).commit())
        val damaged = store.confirmedPicture()
        assertEquals(PlayerPicture(independent = true, damaged = true), damaged)
        assertTrue(context.commitPlayerPicture(damaged, damaged, controls, ControlPreferences(), access = access))
        assertEquals(broken, prefs.getString(key, null))
        assertTrue(context.commitPlayerPicture(damaged, PlayerPicture(), controls, controls, access = access))
        assertFalse(prefs.contains(key))
        assertEquals(setOf(red), held)
        assertEquals(red, savedBackground(appearancePrefs)?.document)
    }

    @Test fun reacquiredGrantMovesToTheRemainingBorrowerInEitherDirection() = runBlocking {
        val empty = PlayerPicture()
        val own = PlayerPicture(red, true)
        held.add(red)
        mainPicture(red)
        assertEquals(false, savedBackground(appearancePrefs)?.ownsGrant)
        held.remove(red)
        reject.set(true)
        assertFalse(context.commitPlayerPicture(empty, own, controls, ControlPreferences(), access = access))
        assertTrue(held.isEmpty())
        assertTrue(context.commitPlayerPicture(empty, own, controls, ControlPreferences(), access = access))
        assertTrue(context.commitPlayerPicture(own, empty, controls, controls, access = access))
        assertEquals(true, savedBackground(appearancePrefs)?.ownsGrant)
        mainPicture(null)
        assertTrue(held.isEmpty())

        held.add(red)
        assertTrue(context.commitPlayerPicture(empty, own, controls, controls, access = access))
        assertEquals(ImageGrant(red, false), store.pictureGrant())
        held.remove(red)
        mainPicture(red)
        mainPicture(null)
        assertEquals(ImageGrant(red, true), store.pictureGrant())
        assertTrue(context.commitPlayerPicture(own, empty, controls, controls, access = access))
        assertTrue(held.isEmpty())
    }

    @Test fun cancellationDuringProbeDoesNotLockPreferencesOrPersistAccess() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val blocked = object : ImageAccess by access {
            override suspend fun probe(document: String) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val job = launch {
            context.commitPlayerPicture(PlayerPicture(), PlayerPicture(red, true), controls,
                ControlPreferences(), access = blocked, onCommitting = { fail("cancelled probe") })
        }
        withTimeout(5000) {
            started.await()
            pictureLock.withLock { assertTrue(held.isEmpty()) }
            job.cancelAndJoin()
        }
        assertTrue(held.isEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun rollbackPreservesMissingKeysAndAnOutdatedWindowCannotChangeControls() = runBlocking {
        val initial = PlayerPicture()
        val own = PlayerPicture(red, true)
        val empty = ControlPreferences()
        assertTrue(prefs.edit().putInt("offset.fixture", 350).putBoolean("reading", true).commit())
        val original = prefs.all
        var tentative: PlayerPicture? = null
        onTentative = { if (tentative == null) tentative = store.confirmedPicture() }
        reject.set(true)
        assertFalse(context.commitPlayerPicture(initial, own, controls, empty, access = access))
        onTentative = null
        assertEquals(initial, tentative)
        assertEquals(original, prefs.all)
        assertTrue(held.isEmpty())
        assertTrue(context.commitPlayerPicture(initial, own, controls, empty, access = access))
        val saved = prefs.all
        assertFalse(context.commitPlayerPicture(own, PlayerPicture(blue, true), empty, empty, access = access))
        assertEquals(saved, prefs.all)
        assertEquals(setOf(red), held)
        reject.set(true)
        assertFalse(context.commitPlayerPicture(own, PlayerPicture(blue, true), empty, controls, access = access))
        assertEquals(saved, prefs.all)
        assertEquals(setOf(red), held)
    }
}
