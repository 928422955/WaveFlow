package dev.waveflow.android

import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 只在专用模拟器按需采集，素材由外部提供，不打进应用或修改本机索引。 */
class CatalogVisualTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    /** 仅在内存中按名称读取静态响应，不解压到应用的片库目录。 */
    private fun fixtures(): Map<String, ByteArray> {
        val archive = automation.executeShellCommand("cat /data/local/tmp/waveflow-gallery.zip")
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(archive)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                files[entry.name] = input.readBytes()
            }
        }
        return files
    }

    /** 用兼容接口返回目录、播放版本与图片；未配置的请求不转发到外部网络。 */
    private fun catalog(files: Map<String, ByteArray>): Dispatcher {
        val json = JSONObject(files.getValue("catalog.json").decodeToString())
        return object : Dispatcher() {
            /** 同一条目在片架、详情、字标及演员头像请求中复用相同标识。 */
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = requireNotNull(request.requestUrl)
                val path = url.encodedPath
                val id = path.removeSuffix("/PlaybackInfo").substringBefore("/Images").substringAfterLast('/')
                val image = json.getJSONObject("images").optString(path)
                if (image.isNotBlank()) {
                    return MockResponse().setBody(Buffer().write(files.getValue(image)))
                }
                val data = when {
                    path == "/Users/AuthenticateByName" -> """{"User":{"Id":"review"},"AccessToken":"fixture"}"""
                    path == "/Users/review/Views" -> """{"Items":[{"Id":"films","Name":"家庭影院","Type":"CollectionFolder"}]}"""
                    path == "/Users/review/Items/Resume" -> json.getJSONObject("Resume").toString()
                    path == "/Users/review/Items" -> {
                        val group = if (url.queryParameter("IncludeItemTypes") == "Series") { "Series" } else { "Movie" }
                        json.getJSONObject(group).toString()
                    }
                    path.endsWith("/Images") -> if (json.getJSONObject("images").has("$path/Logo")) {
                        """[{"ImageType":"Logo","ImageTag":"mark"}]"""
                    } else { "[]" }
                    path.startsWith("/Users/review/Items/") || path.endsWith("/PlaybackInfo") ->
                        json.getJSONObject("details").optJSONObject(id)?.toString()
                    else -> null
                }
                return if (data == null) { MockResponse().setResponseCode(404) } else { MockResponse().setBody(data) }
            }
        }
    }

    /** 只在含完整素材的样本中等待封面，缺图超时直接失败，不改变正式页面加载。 */
    private fun awaitCovers(minimum: Int) {
        screen.waitUntil(25_000) {
            screen.onAllNodesWithTag("home-cover", useUnmergedTree = true).fetchSemanticsNodes().size >= minimum &&
                screen.onAllNodesWithTag("home-cover-loading", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    /** 通过系统返回取消浮层，不提交筛选或排序偏好。 */
    private fun closeSheet() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        screen.waitForIdle()
    }

    /** 以系统截图保留状态栏、窗口与浮层，防止只采到单个 Compose 根节点。 */
    private fun capture(name: String) {
        screen.waitForIdle()
        val committed = screen.runOnIdle {
            val windows = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.isHardwareAccelerated }
            check(windows.isNotEmpty())
            val frames = CountDownLatch(windows.size)
            for (window in windows) {
                window.viewTreeObserver.registerFrameCommitCallback { frames.countDown() }
                window.invalidate()
            }
            frames
        }
        check(committed.await(15, TimeUnit.SECONDS)) { "Frame not committed: $name" }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            val folder = requireNotNull(screen.activity.getExternalFilesDir("gallery"))
            File(folder, "$name.png").outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** 让测试只替换数据源，并用真实导航和详情交互验证首页、资料库与偏好设置。 */
    @Test
    fun compareCatalog() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gallery") == "true")
        check(Build.VERSION.SDK_INT == 37 && Build.HARDWARE.startsWith("ranchu"))
        val host = screen.activity
        val source = (host.application as WaveFlowApp).source
        screen.waitUntil(20_000) { !source.restoring && !source.listingServers }
        check(source.servers.isEmpty() && source.catalog.feeds.isEmpty() && !source.running)
        MockWebServer().use { server ->
            server.dispatcher = catalog(fixtures())
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                screen.runOnIdle {
                    host.setContent {
                        MaterialTheme(colorScheme = WaveStyle.colors) {
                            LibraryScreen(emptyList(), false, false, source, true, { _, _ -> }, { _, _ -> }, {}, {}, {})
                        }
                    }
                    source.choose(Provider.EMBY)
                    source.connect("http://127.0.0.1:${server.port}", "review", "fixture")
                }
                screen.waitUntil(15_000) { source.folder != null && !source.loading }
                screen.runOnIdle { source.refreshHome() }
                screen.waitUntil(25_000) { source.catalog.section("Movie").isNotEmpty() }
                awaitCovers(7)
                val hero = screen.onNodeWithTag("home-feature")
                hero.assertIsDisplayed()
                screen.waitUntil(12_000) {
                    screen.onAllNodesWithTag("featured-logo", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                capture("home")
                hero.performSemanticsAction(SemanticsActions.OnClick)
                screen.waitUntil(25_000) { source.editions != null && !source.loading }
                screen.waitUntil(15_000) {
                    screen.onAllNodesWithTag("movie-logo", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        screen.onAllNodesWithTag("movie-facts").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("movie-play").assertIsDisplayed()
                awaitCovers(3)
                capture("detail")
                screen.onNodeWithTag("movie-facts").performScrollTo().performClick()
                screen.onNodeWithTag("media-section-${R.string.video_info}").assertIsDisplayed()
                screen.onNodeWithTag("media-section-${R.string.tracks}").assertIsDisplayed()
                capture("media")
                closeSheet()
                screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
                screen.onNode(hasText(host.getString(R.string.library)) and hasClickAction()).performClick()
                screen.onNodeWithTag("library-posters").assertIsDisplayed()
                awaitCovers(9)
                capture("library")
                screen.onNodeWithContentDescription(host.getString(R.string.order_by)).performClick()
                capture("order")
                closeSheet()
                screen.onNodeWithContentDescription(host.getString(R.string.refine)).performClick()
                screen.onNodeWithTag("apply-filters").assertIsDisplayed()
                capture("filters")
                closeSheet()
                screen.onNodeWithTag("apply-filters").assertDoesNotExist()
                screen.onNode(hasText(host.getString(R.string.profile)) and hasClickAction()).performClick()
                capture("mine")
                screen.onNode(hasText(host.getString(R.string.caption_preference)) and hasClickAction()).performClick()
                screen.waitUntil(10_000) {
                    screen.onAllNodesWithTag("caption-art").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("caption-auto").assertIsDisplayed()
                capture("subtitles")
                screen.onNodeWithContentDescription(host.getString(R.string.back)).performClick()
                screen.onNode(hasText(host.getString(R.string.playback_gestures)) and hasClickAction()).performScrollTo().performClick()
                screen.onNodeWithTag("autoplay").assertDoesNotExist()
                capture("gestures")
                screen.runOnIdle { host.onBackPressedDispatcher.onBackPressed() }
                screen.onNode(hasText(host.getString(R.string.shelves)) and hasClickAction()).performClick()
                screen.onNodeWithTag("shelf-HISTORY").assertIsDisplayed()
                capture("shelves")
                closeSheet()
                screen.onNode(hasText(host.getString(R.string.history_row)) and hasClickAction()).performClick()
                screen.onNode(hasText(host.getString(R.string.history_row)) and isSelected()).assertIsDisplayed()
                screen.onNodeWithTag("library-posters").assertIsDisplayed()
            } finally {
                screen.runOnUiThread { source.disconnect() }
            }
        }
    }
}
