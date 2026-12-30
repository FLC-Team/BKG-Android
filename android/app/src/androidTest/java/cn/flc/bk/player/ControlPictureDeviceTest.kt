package cn.flc.bk.player

import android.net.Uri
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.LocalPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.PictureImage
import cn.flc.bk.PlayerPicture
import cn.flc.bk.palette
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Use the real settings dialog, editor lifetime and player scene. No SAF launch or stored preference. */
@RunWith(AndroidJUnit4::class)
class ControlPictureDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun sameDocumentCanRenewPermissionAndLateReadsCannotPublish() = runBlocking {
        val source = Uri.parse("content://fixture/stored")
        val original = PlayerPicture(source.toString(), true)
        val controls = ControlPreferences(background = PlayerBackground(mode = "custom"))
        val edit = ControlDraft("edit", original, controls, this)
        val image = ImageBitmap(16, 16)
        suspend fun finishRead() = withTimeout(5_000) { while (edit.reading) yield() }
        edit.pick {}
        edit.selected(null) { error("Unexpected read") }
        assertTrue(edit.enabled)
        assertNull(edit.preview)
        edit.pick {}
        edit.selected(source) { image }
        finishRead()
        assertSame(image, edit.preview)
        edit.pick {}
        edit.selected(Uri.parse("content://fixture/broken")) { error("Synthetic failure") }
        finishRead()
        assertSame(image, edit.preview)
        assertNotNull(edit.notice)
        assertEquals(original, edit.picture)
        var rechecked = false
        edit.save { next, _, reselected, committing ->
            assertEquals(original, next)
            rechecked = reselected
            committing()
            assertFalse(edit.cancel())
            true
        }
        withTimeout(5_000) { while (edit.saving) yield() }
        assertTrue(rechecked && edit.saved)
        val late = ControlDraft("closed", original, controls, this)
        val started = CompletableDeferred<Unit>()
        val end = CompletableDeferred<Unit>()
        late.pick {}
        late.selected(Uri.parse("content://fixture/late")) {
            started.complete(Unit)
            end.await()
            image
        }
        withTimeout(5_000) { started.await() }
        late.dispose()
        end.complete(Unit)
        withTimeout(5_000) { while (late.reading) yield() }
        assertEquals(original, late.picture)
        assertNull(late.preview)
        assertFalse(late.enabled)
    }

    @Test fun cancelledProviderCheckCannotProceedAfterAProviderIgnoresCancellation() = runBlocking {
        val original = PlayerPicture("content://fixture/blocked", true)
        val edit = ControlDraft("checking", original, ControlPreferences(), this)
        val checking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var wrote = false
        edit.save { _, _, _, committing ->
            withContext(NonCancellable) {
                checking.complete(Unit)
                release.await()
            }
            committing()
            wrote = true
            true
        }
        try {
            withTimeout(5_000) { checking.await() }
            assertTrue(edit.saving)
            assertFalse(edit.committing)
            assertTrue(edit.cancel())
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { while (edit.saving) yield() }
        assertFalse(wrote)
        assertFalse(edit.saved)
    }

    @Test fun previewStaysLocalAcrossCancelRotationFailureAndRetry() {
        val main = ImageBitmap(16, 12)
        val chosen = ImageBitmap(24, 20)
        val missing = PlayerPicture("content://fixture/missing", true)
        val damaged = PlayerPicture(independent = true, damaged = true)
        val source = Uri.parse("content://fixture/replacement")
        val replacement = PlayerPicture(source.toString(), true)
        var committed by mutableStateOf(missing)
        var shown by mutableStateOf(true)
        var attempts = 0
        val first = CompletableDeferred<Boolean>()
        val checking = CompletableDeferred<Unit>()
        var waitForCheck = false
        val requested = mutableListOf<Pair<PlayerPicture, Boolean>>()
        var host: View? = null
        var active: BackgroundLayer? = null
        var current: ControlDraft? = null
        val initial = ControlPreferences(background = PlayerBackground(mode = "custom"))
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                CompositionLocalProvider(LocalPalette provides palette(false)) {
                    MaterialTheme {
                        val art = remember { PlayerArtwork() }
                        val texture = when {
                            !committed.independent -> main
                            committed == replacement -> chosen
                            else -> null
                        }
                        active = rememberPlayerScene(initial.background, art, texture).layer
                        if (shown) {
                            val edit = rememberControlDraft(initial, committed)
                            current = edit
                            LaunchedEffect(edit) { edit.backgroundTab = true }
                            ControlSettingsPanel(edit, false, art, Color.Blue, false, true,
                                afterExit = { fail("Unexpected exit") }, close = { shown = false },
                                choose = { edit.pick { edit.selected(source) { chosen } } },
                                save = {
                                    edit.save { next, controls, reselected, committing ->
                                        assertEquals(initial, controls)
                                        if (waitForCheck) checking.await()
                                        committing()
                                        requested.add(next to reselected)
                                        if (++attempts == 1) first.await()
                                        else {
                                            committed = next
                                            true
                                        }
                                    }
                                },
                                image = {
                                    host = LocalView.current
                                    when {
                                        edit.picture.damaged -> rememberCustomPicture(edit.picture)
                                        !edit.picture.independent -> PictureImage(main)
                                        edit.preview != null -> rememberCustomPicture(edit.picture, edit.preview)
                                        edit.picture == replacement -> PictureImage(chosen)
                                        else -> PictureImage(unavailable = true)
                                    }
                                })
                        } else current = null
                    }
                }
            }
        }
        fun find(label: String): SemanticsNode? {
            val view = host?.takeIf { it.isAttachedToWindow } as? RootForTest ?: return null
            return view.semanticsOwner.rootSemanticsNode.tree().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, match: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 8_000L
                    do {
                        var done = false
                        scenario.onActivity { done = match() }
                        if (done) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(label)
                }
                fun click(label: String) {
                    scenario.onActivity {
                        assertTrue(label, find(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    }
                }
                val unavailable = "自选图预览，播放页独立图，暂用柔和光晕"
                val independent = "自选图预览，播放页独立图"
                val following = "自选图预览，跟随主背景"
                await("Unavailable independent picture") { find(unavailable) != null && active?.mode == "glow" }
                click("叠加流沙")
                await("Flow stays on the draft") {
                    current?.controls?.background?.flow == true && find("播放时流动") != null && active?.flow == null
                }
                click("播放控件")
                await("Controls page") { find("显示播放控件") != null }
                click("显示播放控件")
                await("Hide the strip independently") {
                    current?.controls?.show == false && current?.controls?.background?.flow == true
                }
                click("背景")
                await("Preview survives tab change") {
                    find(unavailable) != null && find("暂无歌曲封面，暂不叠加流沙。") != null &&
                        find("独立图片已不可用。请重新选择或改用主背景，当前显示柔和光晕。") != null
                }
                click("跟随主背景")
                await("Follow without forgetting") {
                    find(following) != null && current?.picture == missing.copy(independent = false)
                }
                click("播放页独立图")
                await("Back to independent") { find(unavailable) != null }
                click("更换独立图片")
                await("Preview only") {
                    current?.preview === chosen && find(independent) != null && active?.mode == "glow"
                }
                click("取消")
                await("Discarded") { current == null && committed == missing && attempts == 0 }
                scenario.onActivity { shown = true }
                await("Original retained") { find(unavailable) != null && current?.preview == null }
                scenario.onActivity { assertEquals(initial, current?.controls) }
                click("更换独立图片")
                await("Replacement") { find(independent) != null && current?.picture == replacement }
                click("保存")
                await("Committing") {
                    find("保存中…") != null && attempts == 1 &&
                        find("取消")?.config?.contains(SemanticsProperties.Disabled) == true
                }
                scenario.recreate()
                await("Reattached to same commit") {
                    current?.preview === chosen && current?.saving == true && find("保存中…") != null
                }
                first.complete(false)
                await("Failed save keeps editable preview") {
                    current?.notice != null && current?.enabled == true && current?.preview === chosen &&
                        find("保存") != null && committed == missing && active?.mode == "glow"
                }
                click("保存")
                await("Published once") { current == null && active?.texture === chosen && attempts == 2 }
                scenario.onActivity { shown = true }
                await("Reopened") { find(independent) != null && current?.preview == null }
                click("移除独立图片")
                await("Removal is a draft") {
                    find(following) != null && find("选择独立图片") != null && active?.texture === chosen
                }
                click("保存")
                await("Restored main background") { current == null && active?.texture === main }
                assertEquals(listOf(replacement to true, replacement to true, PlayerPicture() to false), requested)
                scenario.onActivity { committed = damaged; shown = true }
                await("Damaged record cannot fall through to main") {
                    find("独立图片记录损坏") != null && find("跟随主背景") == null &&
                        find("移除独立图片") != null && find("重新选择独立图片") != null &&
                        find("自选图预览，独立图片记录损坏，暂用柔和光晕") != null
                }
                click("保存")
                await("Unchanged damaged choice retained") { current == null && requested.last() == (damaged to false) }
                scenario.onActivity { shown = true; waitForCheck = true }
                await("Reopen damaged record") { find("独立图片记录损坏") != null }
                click("重新选择独立图片")
                await("Replacement for damaged record") { find(independent) != null && current?.preview === chosen }
                click("保存")
                await("Cancellable provider check") {
                    find("检查中…") != null && find("取消")?.config?.contains(SemanticsProperties.Disabled) == false
                }
                click("取消")
                await("Cancelled before commit") { current == null && attempts == 4 && committed == damaged }
                checking.complete(Unit)
                scenario.onActivity { shown = true; waitForCheck = false }
                await("Still damaged") { find("独立图片记录损坏") != null }
                click("移除独立图片")
                await("Explicit reset") { find(following) != null && find("独立图片记录损坏") == null }
                click("保存")
                await("Explicit removal follows main") { current == null && active?.texture === main && attempts == 5 }
            }
        } finally {
            first.cancel()
            checking.cancel()
            monitor.removeLifecycleCallback(hook)
        }
    }
}
