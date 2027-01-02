package dev.waveflow.android

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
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
import okhttp3.mockwebserver.MockWebServer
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

    @Test
    fun isolatedDetailFrames() {
        val section = InstrumentationRegistry.getArguments().getString("detailFixture")
        assumeTrue(section == "Movie" || section == "Series")
        check(instrumentation.targetContext.packageName == "dev.waveflow.android.benchmark")
        val app = instrumentation.targetContext.applicationContext as WaveFlowApp
        val source = app.source
        awaitReady { app.foreground && !source.restoring && !source.listingServers }
        check(source.servers.isEmpty() && source.catalog.feeds.isEmpty() && !source.running)
        MockWebServer().use { server ->
            startDetailFixture(server, app)
            try {
                instrumentation.runOnMainSync {
                    source.choose(Provider.EMBY)
                    source.connect("http://127.0.0.1:${server.port}", "fixture", "fixture")
                }
                awaitReady { source.folder != null && !source.loading }
                instrumentation.runOnMainSync { source.refreshHome() }
                measureEntrance(requireNotNull(section))
            } finally {
                instrumentation.runOnMainSync { source.disconnect() }
            }
        }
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
        val deadlines = mutableListOf<Long>()
        var lost = 0
        var started = 0L
        var lastVsync = -1L
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val elapsed = vsync - started
            if (elapsed in 0L..950_000_000L && vsync != lastVsync && duration > 0 &&
                metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                lastVsync = vsync
                offsets.add(elapsed / 1_000_000)
                frames.add(duration)
                lost += dropped
                deadlines.add(if (Build.VERSION.SDK_INT >= 31) { metrics.getMetric(FrameMetrics.DEADLINE) } else { -1L })
                costs.add(listOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.ANIMATION_DURATION,
                    FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION, FrameMetrics.SYNC_DURATION,
                    FrameMetrics.COMMAND_ISSUE_DURATION)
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
            val worker = HandlerThread("DetailFrames")
            worker.start()
            try {
                instrumentation.runOnMainSync {
                    val card = host.nodes().first { node ->
                        node.config.getOrNull(SemanticsActions.OnClick) != null &&
                            (!movie || node.config.getOrNull(SemanticsProperties.TestTag) != "home-feature") &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title.entry.name } == true
                    }
                    Trace.beginAsyncSection("WaveFlow.$section", round)
                    started = System.nanoTime()
                    offsets.clear()
                    deadlines.clear()
                    lost = 0
                    frames.clear()
                    costs.clear()
                    host.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper))
                    check(card.config[SemanticsActions.OnClick].action?.invoke() == true)
                }
                SystemClock.sleep(950)
            } finally {
                try {
                    instrumentation.runOnMainSync {
                        host.window.removeOnFrameMetricsAvailableListener(listener)
                        Trace.endAsyncSection("WaveFlow.$section", round)
                    }
                } finally {
                    worker.quitSafely()
                    worker.join()
                }
            }
            awaitReady {
                val opened = if (movie) { source.editions?.video?.key == title.entry.key } else { source.folder?.show?.key == title.entry.key }
                opened && !source.loading
            }
            val ordered = frames.sorted()
            check(ordered.isNotEmpty())
            val entrance = frames.indices.filter { offsets[it] in 0L..300L }
            val measured = frames.indices.filter { deadlines[it] > 0L }
            val missed = measured.filter { frames[it] > deadlines[it] }
            val report = "$section round=$round frames=${ordered.size} over32ms=${ordered.count { it > 32_000_000 }} " +
                "missed=${missed.size}/${measured.size} lost=$lost firstMissed=${missed.count { it in entrance }} " +
                "p95=${ordered[(ordered.size * 95 + 99) / 100 - 1] / 1000}us worst=${ordered.last() / 1000}us " +
                "delay/animation/layout/draw/sync/command=${costs[frames.indexOf(ordered.last())]}ms " +
                "first300ms=${entrance.size} slowAt=${offsets.filterIndexed { index, _ -> frames[index] > 32_000_000 }}ms\n"
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", report) })
            check(lost == 0 && (Build.VERSION.SDK_INT < 31 || measured.isNotEmpty())) { "Incomplete frame sample" }
            instrumentation.runOnMainSync { host.onBackPressedDispatcher.onBackPressed() }
        }
    }
}
