package cn.flc.bk

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import cn.flc.bk.player.qualityOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.QualityInfo
import uniffi.bk_core.QualityState

/** Real menu sheet, narrow layout and large text. All catalogue responses are synthetic. */
@RunWith(AndroidJUnit4::class)
class QualityPanelDeviceTest {
    @Test fun aCollapsedPanelStaysIdleAndAVisibleMenuSharesOneLookup() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val idle = CountDownLatch(1)
        val menuPlaced = CountDownLatch(1)
        val hidden = CountDownLatch(1)
        var expanded by mutableStateOf(false)
        val hash = "a".repeat(32)
        val song = Track("kg:$hash:73:42", "合成录音", hash = hash, audioId = "73", albumId = "42")
        val requests = mutableListOf<Track>()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    val scope = rememberCoroutineScope()
                    val source = remember {
                        QualityDetails(scope, { true }) { request ->
                            requests.add(request)
                            qualityOptions.keys.map {
                                QualityInfo(it, QualityState.RESTRICTED, "flac", 4_194_304L, 1432, 10, 0, -1, 1)
                            }
                        }
                    }
                    val largeText = Density(LocalDensity.current.density, fontScale = 1.6f)
                    CompositionLocalProvider(LocalQualityDetails provides source, LocalDensity provides largeText) {
                        MaterialTheme(colorScheme = if (expanded) darkColorScheme() else lightColorScheme()) {
                            Box(Modifier.width(220.dp).onGloballyPositioned { idle.countDown() }) {
                                QualityPanel(song)
                                val second = rememberQualityInfo(song.copy(fileId = "9").asPlaylistRow(), expanded)
                                if (expanded) ActionSheet("首选音质", { expanded = false }) {
                                    val info = rememberQualityInfo(song, expanded)
                                    Column(Modifier.width(220.dp)) {
                                        MenuCard {
                                            for ((key, title) in qualityOptions) {
                                                MenuRow(MenuAction(title, MenuIcons.music, checked = key == "128") {}) {
                                                    QualityHint(info, key)
                                                }
                                            }
                                        }
                                    }
                                    val loaded = info?.result is QualityResult.Ready && second?.result is QualityResult.Ready
                                    QualityNotice(info, Modifier.padding(10.dp).onGloballyPositioned {
                                        if (loaded && it.size.width > 0 && it.size.height > 0) menuPlaced.countDown()
                                    })
                                }
                                if (!expanded && requests.isNotEmpty()) SideEffect { hidden.countDown() }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Collapsed panel not placed", idle.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertTrue(requests.isEmpty()); expanded = true }
                assertTrue("Quality dropdown was not measured", menuPlaced.await(5, TimeUnit.SECONDS))
                scenario.onActivity { expanded = false }
                assertTrue("Menu did not close", hidden.await(5, TimeUnit.SECONDS))
                scenario.onActivity { assertEquals(listOf(song.catalogueRequest()), requests) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
