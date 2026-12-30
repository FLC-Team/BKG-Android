package cn.flc.bk.widget

import android.annotation.TargetApi
import android.app.StatusBarManager
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

// Host JVM tests only use API 33 constants and fake the SystemUI callback.
@TargetApi(33)
class TileSettingsTest {
    @Test fun systemReplyDistinguishesAddedAlreadyPresentDeclinedAndUnavailable() = runBlocking {
        val replies = mapOf(
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED to TileAddition.Added,
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED to TileAddition.AlreadyAdded,
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED to TileAddition.Declined,
            StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS to TileAddition.InProgress,
            StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE to TileAddition.Manual,
            -1 to TileAddition.Manual
        )
        for ((code, result) in replies) {
            var prompts = 0
            assertEquals(result, requestTileAddition { reply ->
                prompts++
                reply(code)
                reply(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
            })
            assertEquals(1, prompts)
        }
        assertEquals(TileAddition.Manual, requestTileAddition { throw SecurityException() })
    }

    @Test fun cancelledOrTimedOutRequestsCannotAnswerTheNextPrompt() = runBlocking {
        lateinit var old: (Int) -> Unit
        lateinit var expired: (Int) -> Unit
        lateinit var current: (Int) -> Unit
        val dismissed = async(start = CoroutineStart.UNDISPATCHED) { requestTileAddition { old = it } }
        dismissed.cancelAndJoin()
        assertTrue(dismissed.isCancelled)
        assertEquals(TileAddition.Unconfirmed, requestTileAddition(timeoutMs = 1L) { expired = it })
        val next = async(start = CoroutineStart.UNDISPATCHED) { requestTileAddition { current = it } }
        old(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
        expired(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
        yield()
        assertFalse(next.isCompleted)
        current(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED)
        assertEquals(TileAddition.Declined, next.await())
    }
}
