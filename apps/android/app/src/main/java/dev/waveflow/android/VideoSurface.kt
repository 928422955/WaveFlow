package dev.waveflow.android

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.graphics.createBitmap
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** 计算去掉播放器留白后的原画区域，画中画和黑边识别共用。 */
internal fun contentRect(width: Int, height: Int, aspect: Float): Rect {
    if (aspect <= 0f || width <= 0 || height <= 0) {
        return Rect(0, 0, width, height)
    }
    val left = (width - height * aspect).coerceAtLeast(0f).roundToInt() / 2
    val top = (height - width / aspect).coerceAtLeast(0f).roundToInt() / 2
    return Rect(left, top, width - left, height - top)
}

/** 只接受明亮主体两侧连续、对称的黑边，不把全黑转场或单侧阴影当裁切依据。 */
internal fun borderZoom(pixels: IntArray, width: Int, height: Int, aspect: Float, screen: Float): Float? {
    val horizontal = screen > aspect
    val depth = if (horizontal) { height } else { width }
    val across = if (horizontal) { width } else { height }
    val light = IntArray(depth)
    for (line in 0 until depth) {
        for (index in 0 until across) {
            if (horizontal && index in across / 5 until across * 4 / 5) {
                continue
            }
            val pixel = pixels[if (horizontal) { line * width + index } else { index * width + line }]
            if (maxOf(pixel and 255, (pixel shr 8) and 255, (pixel shr 16) and 255) > 26) {
                light[line]++
            }
        }
    }
    if (light.count { it > across / 7 } < depth / 4) {
        return null
    }
    val threshold = if (horizontal) { across / 5 } else { across / 12 }
    val first = light.indexOfFirst { it > threshold }
    val last = depth - 1 - light.indexOfLast { it > threshold }
    val bars = min(first, last)
    if (abs(first - last) > 2 || bars !in 3..depth / 4) {
        return null
    }
    val fit = if (horizontal) { screen / aspect } else { aspect / screen }
    return min(fit, depth.toFloat() / (depth - 2 * bars))
}

/** 只复制当前播放表面的低分辨率画面；转屏、无有效帧时放弃本次采样。 */
private suspend fun sample(view: SurfaceView, area: Rect): IntArray? = suspendCancellableCoroutine { pending ->
    val bitmap = createBitmap(128, 80)
    try {
        PixelCopy.request(view, area, bitmap, { status ->
            val pixels = if (pending.isActive && status == PixelCopy.SUCCESS) {
                IntArray(128 * 80).also { bitmap.getPixels(it, 0, 128, 0, 0, 128, 80) }
            } else {
                null
            }
            bitmap.recycle()
            pending.resume(pixels)
        }, Handler(Looper.getMainLooper()))
    } catch (_: IllegalArgumentException) {
        bitmap.recycle()
        pending.resume(null)
    }
}

/** 仅用户选择智能画幅才采样，连续两次一致才缩放；旋转后按新窗口重新计算。 */
@Composable
internal fun VideoSurface(player: LocalPlayer, miniature: Boolean, allowPip: Boolean) {
    val activity = LocalActivity.current as? MainActivity
    var size by remember { mutableStateOf(IntSize.Zero) }
    val surface = remember(player) {
        SurfaceView(requireNotNull(activity)).apply { holder.addCallback(player) }
    }
    AndroidView(factory = { surface }, modifier = Modifier.fillMaxSize().onSizeChanged { size = it })
    val aspect = player.aspect
    val area = remember(size, aspect) { contentRect(size.width, size.height, aspect) }
    val enabled = allowPip && player.ready && !player.paused && !player.completed && !player.failed && !player.closing
    DisposableEffect(activity) {
        onDispose { activity?.configurePip(false, 1f, Rect()) }
    }
    LaunchedEffect(enabled, aspect, area, miniature, player.cropped) {
        if (!miniature && !area.isEmpty) {
            activity?.configurePip(enabled, aspect, if (player.cropped) { Rect(0, 0, size.width, size.height) } else { area })
        }
    }
    LaunchedEffect(player.ready, player.smartFrame, area, miniature) {
        if (!player.smartFrame || !player.ready || miniature || area.isEmpty || aspect <= 0f) {
            return@LaunchedEffect
        }
        player.scale(1f)
        var previous = 0f
        repeat(5) {
            delay(480)
            val pixels = sample(surface, area) ?: return@repeat
            val factor = withContext(Dispatchers.Default) {
                borderZoom(pixels, 128, 80, aspect, size.width.toFloat() / size.height)
            } ?: return@repeat
            if (abs(factor - previous) < 0.03f) {
                player.scale(min(previous, factor))
                return@LaunchedEffect
            }
            previous = factor
        }
    }
}

/** 仅正在播放且未打开面板时允许回桌面进入画中画，系统拒绝时保持普通后台暂停。 */
internal fun MainActivity.configurePip(enabled: Boolean, aspect: Float, area: Rect) {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) || isDestroyed) {
        return
    }
    val ratio = aspect.takeIf { it > 0f }?.coerceIn(0.42f, 2.38f) ?: (16f / 9)
    val params = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).roundToInt(), 1000))
    if (!area.isEmpty) {
        params.setSourceRectHint(area)
    }
    if (Build.VERSION.SDK_INT >= 31) {
        params.setAutoEnterEnabled(enabled)
    }
    try {
        setPictureInPictureParams(params.build())
        pipAllowed = enabled
    } catch (_: IllegalStateException) {
        pipAllowed = false
    }
}
