package dev.waveflow.android

import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun safeFilenames() {
        assertEquals("双语字幕.ass", captionExportName("中文 · ../双语字幕.ass", "ass"))
        assertEquals("WaveFlow.vtt", captionExportName("../...", "vtt"))
        assertEquals("Show.ass", captionExportName("Show.ssa", "ass"))
        val longName = captionExportName("测试🎬".repeat(100) + ".srt", "srt")
        assertTrue(longName.toByteArray().size <= 224)
        assertTrue(longName.endsWith(".srt"))
        assertEquals(longName, longName.toByteArray().decodeToString())
    }

    @Test
    fun onlyExistingCaptionFiles() = runBlocking {
        val outside = File.createTempFile("other", ".ass", context.cacheDir)
        try {
            outside.writeText("not a subtitle")
            assertTrue(runCatching { exportCaption(context, outside, "outside") }.exceptionOrNull() is IOException)
        } finally {
            outside.delete()
        }
    }

    @Test
    fun preservesBytesAndDoesNotOverwrite() = runBlocking {
        val token = UUID.randomUUID().toString()
        val folder = File(context.filesDir, "captions/$token")
        check(folder.mkdirs())
        val resolver = context.contentResolver
        val written = mutableListOf<android.net.Uri>()
        try {
            for (extension in listOf("ass", "srt", "vtt")) {
                val name = "字幕 $token.$extension"
                val source = File(folder, "9.online.$extension")
                val bytes = "\uFEFF[Events]\r\nDialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,字幕\\NOne  two\\hthree\r\n".toByteArray()
                source.writeBytes(bytes)
                val first = exportCaption(context, source, "中英双语 · $name")
                written.add(first)
                val fields = arrayOf(MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.IS_PENDING)
                resolver.query(first, fields, null, null, null)!!.use { cursor ->
                    check(cursor.moveToFirst())
                    assertEquals(name, cursor.getString(0))
                    assertEquals(0, cursor.getInt(1))
                }
                assertArrayEquals(bytes, source.readBytes())
                source.writeText("Other")
                val second = exportCaption(context, source, name)
                written.add(second)
                assertNotEquals(first, second)
                assertArrayEquals(bytes, resolver.openInputStream(first)!!.use { it.readBytes() })
                assertEquals("Other", resolver.openInputStream(second)!!.bufferedReader().use { it.readText() })
            }
        } finally {
            for (uri in written) { resolver.delete(uri, null, null) }
            folder.deleteRecursively()
        }
    }
}
