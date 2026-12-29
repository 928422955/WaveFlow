package dev.waveflow.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assume.assumeTrue
import org.junit.Test

class SeriesFrameTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** 仅在主线程读取本应用的可见节点，不使用 Compose 测试时钟或系统输入权限。 */
    private fun MainActivity.nodes(): Sequence<SemanticsNode> {
        val root = (window.decorView as ViewGroup).descendants.filterIsInstance<RootForTest>().firstOrNull() ?: return emptySequence()
        return root.semanticsOwner.rootSemanticsNode.walk()
    }

    /** 按当前布局顺序查找首个符合的片架项目。 */
    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        for (child in children) {
            yieldAll(child.walk())
        }
    }

    /** 等待真机前台和真实片架就绪；超时不点击其他页面。 */
    private fun awaitReady(condition: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 16000) {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) {
                return
            }
            SystemClock.sleep(120)
        }
        error("Detail screen unavailable")
    }

    /** 显式授权后只读打开首页剧集，按真实时钟采集进场帧，不输出片名或账号。 */
    @Test
    fun liveSeriesFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSeriesFrames") == "true")
        measureEntrance("Series")
    }

    /** 只点最新电影片架的海报，不使用顶部轮播，也不触发播放。 */
    @Test
    fun liveMovieFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveMovieFrames") == "true")
        measureEntrance("Movie")
    }

    /** 同一窗口在真实刷新节奏下反复打开同一张海报，分开记录慢帧和最慢帧的阶段耗时。 */
    private fun measureEntrance(section: String) {
        val movie = section == "Movie"
        lateinit var host: MainActivity
        awaitReady {
            val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().firstOrNull() ?: return@awaitReady false
            host = current
            val feeds = (host.application as WaveFlowApp).source.catalog
            feeds.section(section).isNotEmpty() && feeds.feeds.none { it.loading }
        }
        val source = (host.application as WaveFlowApp).source
        val frames = mutableListOf<Long>()
        val costs = mutableListOf<List<Long>>()
        val offsets = mutableListOf<Long>()
        var started = 0L
        var lastVsync = -1L
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            if (vsync != lastVsync && duration > 0 && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                lastVsync = vsync
                offsets.add((vsync - started) / 1_000_000)
                frames.add(duration)
                costs.add(listOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.ANIMATION_DURATION,
                    FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION)
                    .map { metrics.getMetric(it) / 1_000_000 })
            }
        }
        lateinit var title: HomeTitle
        instrumentation.runOnMainSync {
            val first = source.catalog.section(section).first()
            title = if (movie) { source.playableTitle(first) } else { first }
        }
        repeat(3) { round ->
            SystemClock.sleep(850)
            instrumentation.runOnMainSync {
                val card = host.nodes().first { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        (!movie || node.config.getOrNull(SemanticsProperties.TestTag) != "home-feature") &&
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title.entry.name } == true
                }
                started = System.nanoTime()
                offsets.clear()
                frames.clear()
                costs.clear()
                host.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
                check(card.config[SemanticsActions.OnClick].action?.invoke() == true)
            }
            try {
                SystemClock.sleep(950)
                awaitReady {
                    val opened = if (movie) { source.editions?.video?.key == title.entry.key } else { source.folder?.show != null }
                    opened && !source.loading
                }
            } finally {
                instrumentation.runOnMainSync { host.window.removeOnFrameMetricsAvailableListener(listener) }
            }
            val ordered = frames.sorted()
            check(ordered.isNotEmpty())
            val entrance = frames.filterIndexed { index, _ -> offsets[index] <= 300 }
            val report = "$section round=$round frames=${ordered.size} over32ms=${ordered.count { it > 32_000_000 }} " +
                "p95=${ordered[(ordered.size - 1) * 95 / 100] / 1000}us worst=${ordered.last() / 1000}us " +
                "delay/animation/layout/draw=${costs[frames.indexOf(ordered.last())]}ms " +
                "first300ms=${entrance.size} slowAt=${offsets.filterIndexed { index, _ -> frames[index] > 32_000_000 }}ms\n"
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", report) })
            instrumentation.runOnMainSync { host.onBackPressedDispatcher.onBackPressed() }
        }
    }
}
