package cn.flc.bk.player

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.ActionSheet
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuCard
import cn.flc.bk.MenuIcons
import cn.flc.bk.MenuRow
import cn.flc.bk.MenuSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A duration follows the listening session across tracks. End-of-song belongs to one turn only. */
internal data class SleepPlan(val deadline: Long?, val turn: Long?) {
    fun remaining(now: Long) = deadline?.let { (it - now).coerceAtLeast(0L) }

    companion object {
        fun create(minutes: Int, now: Long, turn: Long): SleepPlan? = when (minutes) {
            -1 -> SleepPlan(null, turn)
            15, 30, 45, 60, 90 -> SleepPlan(now + minutes * 60_000L, null)
            else -> null
        }
    }
}

/** The service owns the countdown. No Activity references, alarm, wake lock or cold resume. */
internal object SleepTimer {
    var plan by mutableStateOf<SleepPlan?>(null)
        private set
    val stopAtEnd get() = plan?.turn != null
    private var owner: PlaybackService? = null
    private var job: Job? = null

    fun set(service: PlaybackService, scope: CoroutineScope, minutes: Int, turn: Long) {
        job?.cancel()
        job = null
        val request = SleepPlan.create(minutes, SystemClock.elapsedRealtime(), turn)
        owner = if (request == null) null else service
        plan = request
        if (request?.deadline == null) return
        job = scope.launch {
            while (plan === request && owner === service) {
                val left = request.deadline - SystemClock.elapsedRealtime()
                if (left <= 0L) {
                    job = null
                    clear(service)
                    if (Playback.isCurrent(service)) service.exitPlayback()
                    return@launch
                }
                delay(left.coerceAtMost(10_000L))
            }
        }
    }

    fun stops(service: PlaybackService, turn: Long) = owner === service && plan?.turn == turn

    fun update(service: PlaybackService, turn: Long) {
        if (owner === service && stopAtEnd && !stops(service, turn)) clear(service)
    }

    fun clear(service: PlaybackService) {
        if (owner !== service) return
        owner = null
        plan = null
        job?.cancel()
        job = null
    }
}

/** Never submit the command against a song that changed while the menu was open. */
@Composable
internal fun SleepTimerButtonDialog(onDismiss: () -> Unit) {
    val state by Playback.state.collectAsStateWithLifecycle()
    val target = remember { SeekTarget(state.playbackTurn, state.currentIndex) }
    val current = target.matches(state.playbackTurn, state.currentIndex) && state.current != null
    if (!current) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val ready = state.sessionActive && state.pending == null && !state.waitingForStreamRetry
    val plan = SleepTimer.plan
    var now by remember(plan) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(plan) {
        while (plan?.deadline != null) {
            delay(1000)
            now = SystemClock.elapsedRealtime()
        }
    }
    val seconds = plan?.remaining(now)?.let { (it + 999) / 1000 }
    val heading = when {
        seconds != null -> "定时关闭 · 剩余 ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        plan != null -> "本曲结束后停止"
        else -> "定时关闭"
    }
    ActionSheet(heading, onDismiss) {
        if (!ready) MenuSection("请在歌曲准备完成后设置")
        MenuCard {
            fun item(minutes: Int, title: String) = MenuAction(title, MenuIcons.timing,
                enabled = ready || minutes == 0, checked = minutes == -1 && SleepTimer.stopAtEnd) {
                Playback.setTimer(target, minutes)
                onDismiss()
            }
            MenuRow(item(-1, "本曲结束后停止"))
            for (minutes in listOf(15, 30, 45, 60, 90)) MenuRow(item(minutes, "$minutes 分钟后关闭"))
            if (plan != null) MenuRow(item(0, "取消定时"))
        }
    }
}
