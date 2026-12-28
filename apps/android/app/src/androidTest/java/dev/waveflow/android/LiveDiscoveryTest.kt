package dev.waveflow.android

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveDiscoveryTest {
    /** 仅显式指定真机回归时查找局域网媒体服务，不读取账号或向测试报告输出设备地址。 */
    @Test
    fun findMediaServer() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDiscovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val known = InstrumentationRegistry.getArguments().getString("knownHost")?.let { mediaAddress(it, Provider.FN) }
        val result = discoverServers(context, Provider.FN, known).firstOrNull { server ->
            known == null || mediaAddress(server.address, Provider.FN) == known
        }
        check(result != null) { "No media advertisement" }
        check(mediaAddress(result.address, Provider.FN) != null)
        if (known != null && InstrumentationRegistry.getArguments().getString("useRecent") == "true") {
            val app = context.applicationContext as WaveFlowApp
            app.source.rememberServer(Provider.FN, result.address)
        }
    }
}
