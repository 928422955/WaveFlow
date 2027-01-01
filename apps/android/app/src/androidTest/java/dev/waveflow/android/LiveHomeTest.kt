package dev.waveflow.android

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.Os
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 只接收局域网主机，不允许通过测试参数传入登录表单、路径或自定义端口。 */
private fun liveFnHost(app: WaveFlowApp): String {
    val host = requireNotNull(InstrumentationRegistry.getArguments().getString("fnHost"))
    val address = requireNotNull(mediaAddress(host, Provider.FN))
    check(address.host == host && localAddress(host) && host != "127.0.0.1" && address.port == 8005)
    val manager = app.getSystemService(ConnectivityManager::class.java)
    val caps = requireNotNull(manager.getNetworkCapabilities(manager.activeNetwork))
    check(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
    return host
}

class LiveFnLoginTest {
    @get:Rule
    val screen = createEmptyComposeRule()

    /** 只代填地址。账号和密码由用户在系统输入法中填写；提交后仅检查错误类别和片架状态。 */
    @Test
    fun signInOnDevice() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveFn") == "interactive")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WaveFlowApp
        val host = liveFnHost(app)
        screen.waitUntil(20_000) { screen.runOnUiThread { app.visible } }
        val source = app.source
        screen.waitUntil(10_000) { !source.listingServers && !source.restoring }
        check(source.provider == null)
        val before = source.addedServer
        screen.onNodeWithContentDescription(app.getString(R.string.source_add)).performClick()
        screen.onNodeWithText(app.getString(R.string.fn_title)).performScrollTo().performClick()
        val fields = screen.onAllNodes(hasSetTextAction())
        fields[0].performTextInput(host)
        fields[1].performScrollTo().performClick()
        runBlocking {
            withTimeout(600_000) {
                snapshotFlow { source.error != null || source.addedServer != before || source.provider != Provider.FN }
                    .first { it }
            }
        }
        source.error?.let { error("FN_LOGIN_" + app.resources.getResourceEntryName(it)) }
        check(source.addedServer != before) { "FN_LOGIN_CANCELLED" }
        val owner = requireNotNull(source.artworkOwner)
        screen.waitUntil(30_000) { source.catalog.feeds.any { it.owner == owner && !it.loading } }
        val feed = source.catalog.feeds.single { it.owner == owner }
        check(!feed.expired) { "FN_SESSION_EXPIRED" }
        check(!feed.unavailable) { "FN_HOME_UNAVAILABLE" }
        check(feed.sections.values.any { it.isNotEmpty() }) { "FN_HOME_EMPTY" }
    }
}

class LiveHomeTest {
    /** 仅对指定内网飞牛地址做检查；可单独验证本机已有会话，不从测试参数接收凭据。 */
    @Test
    fun fnLoginPath() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("liveFn")
        assumeTrue(stage == "public" || stage == "saved")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WaveFlowApp
        val address = requireNotNull(mediaAddress(liveFnHost(app), Provider.FN))
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(manager.activeNetwork)
        if (stage == "public") {
            checkNotNull(publicMedia(app, network, address)) { "FN_PUBLIC_UNAVAILABLE" }
            return@runBlocking
        }
        val accounts = SavedServers(app)
        val saved = accounts.list().filter { it.type == Provider.FN && it.address == address.toString() }
        check(saved.isNotEmpty()) { "FN_NO_SAVED_ACCOUNT" }
        check(saved.size == 1) { "FN_AMBIGUOUS_ACCOUNT" }
        accounts.restore(saved.single()).use { library ->
            check(manager.activeNetwork == network)
            check(library.children("").isNotEmpty()) { "FN_EMPTY_ROOT" }
            check(manager.activeNetwork == network)
            check(library.homeItems("Library").isNotEmpty()) { "FN_EMPTY_SHELVES" }
        }
    }

    /** 仅用户明确指定时在真机读取片架、图片与详情，不打印媒体内容，也不写观看进度。 */
    @Test
    fun savedLibraryHasHomeContent() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveHome") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WaveFlowApp
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(manager.activeNetwork)
        check(manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        withContext(Dispatchers.Main) {
            app.attach()
            try {
                val source = app.source
                withTimeout(16_000) {
                    while (source.catalog.feeds.isEmpty() || source.catalog.feeds.any { it.loading }) {
                        delay(80)
                    }
                }
                val movie = source.catalog.section("Movie").first()
                check(movie.feed.poster(movie.entry, true) != null)
                check(source.openTitle(movie))
                withTimeout(15_000) {
                    while (source.loading) {
                        delay(80)
                    }
                }
                val details = requireNotNull(source.editions)
                check(details.video.key == movie.entry.key)
                if (args.getString("readOriginal") == "true") {
                    val ready = CompletableDeferred<OnlineMovie>()
                    source.playHome(movie, null) { ready.complete(it) }
                    val stream = withTimeout(12_000) { ready.await() }
                    check(stream.network == network)
                    withContext(Dispatchers.IO) {
                        val input = OnlineFile(stream, WifiTransfer(app).openSession(network))
                        input.open(app).use { descriptor ->
                            val bytes = ByteArray(4096)
                            for (offset in listOf(0L, descriptor.statSize / 2)) {
                                check(Os.pread(descriptor.fileDescriptor, bytes, 0, bytes.size, offset) == bytes.size)
                            }
                        }
                    }
                }
                source.catalog.section("Series").firstOrNull()?.let { show ->
                    check(source.openTitle(show))
                    withTimeout(12_000) {
                        while (source.loading) {
                            delay(80)
                        }
                    }
                    val folder = requireNotNull(source.folder)
                    check(folder.episodes.isNotEmpty()) { "Series opened without episodes" }
                    check(source.libraryName.isNotBlank())
                }
            } finally {
                app.detach()
            }
        }
    }
}
