package dev.waveflow.android

import android.content.pm.PackageManager
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 37, maxSdkVersion = 37)
class PreviewUpdateTest {
    @get:Rule
    val screen = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val digest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val asset = PreviewAsset("0.1.1", 1_001_001, 3, digest, listOf("Offline playback"))

    /** 只接受更高编号、可信跳转和当前语言的说明，清单不能重定向到第三方。 */
    @Test
    fun channel() {
        val feed = JSONObject(
            """{"channel":"stable","version":"0.1.1","code":1001001,"size":3,"digest":"$digest",
                "notes":{"en":["Offline playback"],"zh":["离线播放"],"zh-Hant":["離線播放"]}}""",
        )
        assertEquals(asset, newestPreview(feed, 100, Locale.US))
        assertEquals(listOf("離線播放"), newestPreview(feed, 99, Locale.TAIWAN)?.notes)
        assertNull(newestPreview(feed, asset.code, Locale.US))
        assertNull(newestPreview(feed, asset.code + 1, Locale.US))
        val manifest = asset.url.substringBeforeLast('/') + "/android-update.json"
        assertTrue(taggedManifest(manifest.toHttpUrl()))
        assertFalse(taggedManifest(manifest.replace("/WaveFlow/", "/another/").toHttpUrl()))
        assertFalse(taggedManifest(manifest.replace("v0.1.1", "android-preview").toHttpUrl()))
        assertTrue(runCatching { newestPreview(feed.put("code", 101), 1, Locale.US) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { newestPreview(feed.put("code", 4294967397L), 1, Locale.US) }.exceptionOrNull() is IOException)
        assertTrue(trustedAsset("https://release-assets.githubusercontent.com/download".toHttpUrl()))
        assertFalse(trustedAsset("http://release-assets.githubusercontent.com/download".toHttpUrl()))
        assertFalse(trustedAsset("https://objects.githubusercontent.com.example.org/".toHttpUrl()))
        assertFalse(trustedAsset("https://objects.githubusercontent.com:8443/".toHttpUrl()))
    }

    /** 对照已安装应用的实际签名，拒绝不同签名、包名和回退版本。 */
    @Test
    fun verifyPackage() {
        val manager = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val current = manager.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(manager.getPackageArchiveInfo(context.applicationInfo.sourceDir, flags))
        assertFalse(matchesPreview(current, candidate, 1))
        candidate.longVersionCode = 101
        assertTrue(matchesPreview(current, candidate, 101))
        assertFalse(matchesPreview(current, candidate, 102))
        candidate.packageName = "dev.waveflow.other"
        assertFalse(matchesPreview(current, candidate, 101))
        candidate.packageName = current.packageName
        candidate.signingInfo = manager.getPackageInfo("android", flags).signingInfo
        assertFalse(matchesPreview(current, candidate, 101))
    }

    /** 截断、摘要错误与取消都不留下可安装包或残片。 */
    @Test
    fun integrity() = runBlocking {
        val folder = File(context.cacheDir, "test-update").apply { mkdirs() }
        val target = File(folder, "test.apk")
        try {
            for (value in listOf("ab", "abd", "abcd")) {
                val result = runCatching { storePreview(value.toResponseBody(), target, asset) {} }
                assertTrue(result.exceptionOrNull() is IOException)
                assertTrue(folder.list().isNullOrEmpty())
            }
            val task = launch {
                storePreview("abc".toResponseBody(), target, asset) { cancel() }
            }
            task.join()
            assertTrue(task.isCancelled)
            assertTrue(folder.list().isNullOrEmpty())
            storePreview("abc".toResponseBody(), target, asset) {}
            assertEquals("abc", target.readText())
        } finally {
            target.delete()
            folder.delete()
        }
    }

    /** 面板原地切换下载进度、取消和安装确认，不在点击下载时提前打开安装器。 */
    @Test
    fun sheet() {
        val progress = mutableIntStateOf(-1)
        screen.setContent {
            val value = progress.intValue
            UpdateSheet(
                asset.copy(size = 90_000_000), value, value == -2, true, null,
                confirm = { progress.intValue = 42 },
                dismiss = { progress.intValue = -1 },
            )
        }
        screen.onNodeWithText("Offline playback").assertIsDisplayed()
        screen.onNodeWithText(context.getString(R.string.update_download)).performClick()
        screen.onNodeWithText("42%").assertIsDisplayed()
        screen.onNodeWithText(context.getString(R.string.cancel)).performClick()
        screen.onNodeWithText(context.getString(R.string.update_download)).assertIsDisplayed()
        screen.runOnIdle { progress.intValue = -2 }
        screen.onNodeWithText(context.getString(R.string.update_ready)).assertIsDisplayed()
    }
}
