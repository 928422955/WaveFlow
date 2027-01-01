package dev.waveflow.android

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.core.view.descendants
import dev.jdtech.mpv.MPVLib
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** 彩条任意一个通道有亮度就算有效，不能把纯蓝或纯绿误判成黑边。 */
private fun hasColor(pixel: Int): Boolean =
    maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 16

/** 样片的六列彩条位置不变，允许移动图案遮住个别采样点，不能整行横移或断开。 */
private fun intactBars(bitmap: Bitmap, width: Int, height: Int): Boolean {
    val columns = (0 until bitmap.width).count { column ->
        (38..58 step 4).any { row -> hasColor(bitmap.getPixel(column, row)) }
    }
    val rows = (0 until bitmap.height).count { row ->
        (38..58 step 4).any { column -> hasColor(bitmap.getPixel(column, row)) }
    }
    if (abs(columns - width) > 4 || abs(rows - height) > 4) {
        return false
    }
    val colors = listOf(4, 2, 6, 1, 5, 3)
    return (2..9).all { line ->
        colors.indices.count { column ->
            (2..8 step 3).any { offset ->
                val pixel = bitmap.getPixel(
                    (bitmap.width - width) / 2 + (column * 10 + offset) * width / 60,
                    (bitmap.height - height) / 2 + line * height / 10,
                )
                val red = if (Color.red(pixel) > 128) { 4 } else { 0 }
                val green = if (Color.green(pixel) > 128) { 2 } else { 0 }
                val blue = if (Color.blue(pixel) > 128) { 1 } else { 0 }
                red + green + blue == colors[column]
            }
        } >= 4
    }
}

/** 点旋转前即监听绘制，逐帧检查缓冲区、显示比例和过渡中的彩条，不能只验最终布局。 */
internal fun PlayerLayoutTest.verifyMovingRotation(
    host: MainActivity, player: LocalPlayer, engine: MPVLib, landscape: String, portrait: String,
) {
    val window = host.window.decorView as ViewGroup
    val surface = screen.runOnIdle { window.descendants.filterIsInstance<SurfaceView>().single() }
    val buffer = screen.runOnIdle { Rect(surface.holder.surfaceFrame) }
    val area = contentRect(buffer.width(), buffer.height(), player.aspect)
    val handler = Handler(Looper.getMainLooper())
    val start = player.seconds
    screen.runOnIdle { player.toggle() }
    for (target in listOf(landscape, portrait, landscape, portrait)) {
        val widths = mutableSetOf<Int>()
        val errors = mutableListOf<String>()
        var pending = 0
        var verified = 0
        val listener = ViewTreeObserver.OnPreDrawListener {
            val width = surface.width
            val height = surface.height
            if (surface.holder.surfaceFrame != buffer || !surface.holder.surface.isValid) {
                errors.add("Surface changed: ${surface.holder.surfaceFrame}, expected $buffer")
            } else {
                if (abs(width.toFloat() / buffer.width() - height.toFloat() / buffer.height()) > 0.001f) {
                    errors.add("Stretched view: ${width}x$height")
                }
                if (widths.add(width)) {
                    val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                    pending++
                    PixelCopy.request(surface, bitmap, { status ->
                        val expectedWidth = bitmap.width * area.width() / buffer.width()
                        val expectedHeight = bitmap.height * area.height() / buffer.height()
                        if (status == PixelCopy.SUCCESS && intactBars(bitmap, expectedWidth, expectedHeight)) {
                            verified++
                        } else {
                            errors.add("Broken color bars at ${width}x$height, copy=$status")
                        }
                        bitmap.recycle()
                        pending--
                    }, handler)
                }
            }
            true
        }
        screen.runOnUiThread { window.viewTreeObserver.addOnPreDrawListener(listener) }
        try {
            screen.onNodeWithContentDescription(target).performClick()
            screen.waitUntil(5_000) {
                screen.runOnUiThread {
                    val fit = minOf(window.width.toFloat() / area.width(), window.height.toFloat() / area.height())
                    (window.width > window.height) == (target == landscape) &&
                        abs(surface.width - buffer.width() * fit) <= 1f && pending == 0 && !player.redrawingSurface
                }
            }
            screen.waitForIdle()
        } finally {
            screen.runOnUiThread { window.viewTreeObserver.removeOnPreDrawListener(listener) }
        }
        screen.waitUntil(2000) { screen.runOnUiThread { pending == 0 } }
        assertTrue(errors.joinToString(), errors.isEmpty())
        assertTrue("No transition samples: $widths", verified >= 3)
        assertEquals(buffer.width(), engine.getPropertyInt("osd-dimensions/w"))
        assertEquals(buffer.height(), engine.getPropertyInt("osd-dimensions/h"))
        assertTrue(!player.paused && !player.failed)
    }
    screen.waitUntil(3_000) { player.seconds > start }
    screen.runOnIdle { player.pause() }
}
