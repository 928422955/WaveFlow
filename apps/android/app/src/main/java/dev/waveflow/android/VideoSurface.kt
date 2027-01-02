package dev.waveflow.android

import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.withTimeoutOrNull
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import android.content.BroadcastReceiver
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import androidx.compose.runtime.rememberUpdatedState
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.graphics.createBitmap
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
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
    if (width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong() ||
        !aspect.isFinite() || !screen.isFinite() || aspect <= 0f || screen <= 0f) {
        return null
    }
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

/** 按用途读取表面，取消后等复制结束再回收位图，避免转屏时访问已释放的目标。 */
private suspend fun <Result> readSurface(
    view: SurfaceView, area: Rect, width: Int, height: Int, read: (Bitmap) -> Result,
): Result? = suspendCancellableCoroutine { pending ->
    val bitmap = createBitmap(width, height)
    try {
        PixelCopy.request(view, area, bitmap, { status ->
            try {
                if (pending.isActive) {
                    pending.resume(if (status == PixelCopy.SUCCESS) { read(bitmap) } else { null })
                }
            } finally {
                bitmap.recycle()
            }
        }, Handler(Looper.getMainLooper()))
    } catch (_: IllegalArgumentException) {
        bitmap.recycle()
        pending.resume(null)
    }
}

/** 仅智能画幅需要读取像素，首帧确认无需分配整幅采样数组。 */
private suspend fun sample(view: SurfaceView, area: Rect): IntArray? =
    readSurface(view, area, 128, 80) { bitmap ->
        IntArray(128 * 80).also { bitmap.getPixels(it, 0, 128, 0, 0, 128, 80) }
    }

/** 横竖屏共用同一组缓冲区，转屏只在窗口里等比缩放，不让旧帧按新行宽显示。 */
@Composable
internal fun VideoSurface(player: LocalPlayer, miniature: Boolean, allowPip: Boolean, next: (() -> Unit)?,
    onFrame: (() -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
        if (viewport.width > 0 && viewport.height > 0) {
            VideoOutput(player, viewport, miniature, allowPip, next, onFrame)
        }
    }
}

/** 缓冲区按片源方向分配，画中画位置用窗口坐标，黑边采样用缓冲区坐标。 */
@Composable
private fun VideoOutput(
    player: LocalPlayer, size: IntSize, miniature: Boolean, allowPip: Boolean, next: (() -> Unit)?, onFrame: (() -> Unit)?,
) {
    val activity = LocalActivity.current as? MainActivity
    val aspect = player.aspect
    val longEdge = maxOf(size.width, size.height)
    val shortEdge = minOf(size.width, size.height)
    val buffer = if (aspect > 0f && aspect < 1f) { IntSize(shortEdge, longEdge) } else { IntSize(longEdge, shortEdge) }
    val picture = remember(buffer, aspect) { contentRect(buffer.width, buffer.height, aspect) }
    val fitWidth = size.width.toFloat() / picture.width()
    val fitHeight = size.height.toFloat() / picture.height()
    val target = if (player.cropped) { maxOf(fitWidth, fitHeight) } else { minOf(fitWidth, fitHeight) }
    val scale = animateFloatAsState(
        target, tween(if (miniature || !player.ready) { 0 } else { 230 }, easing = FastOutSlowInEasing),
        label = "videoViewport",
    )
    val surface = remember(player) {
        SurfaceView(requireNotNull(activity)).apply {
            holder.setFixedSize(buffer.width, buffer.height)
            holder.addCallback(player)
        }
    }
    DisposableEffect(surface) {
        onDispose {
            surface.holder.removeCallback(player)
            player.surfaceDestroyed(surface.holder)
        }
    }
    LaunchedEffect(surface, buffer) {
        if (surface.holder.surfaceFrame.width() != buffer.width || surface.holder.surfaceFrame.height() != buffer.height) {
            surface.holder.setFixedSize(buffer.width, buffer.height)
        }
    }
    LaunchedEffect(player, size.width < size.height) {
        player.subtitleViewport(size.width < size.height)
    }
    AndroidView(
        factory = { surface },
        modifier = Modifier.fillMaxSize().layout { measurable, constraints ->
            val factor = scale.value
            val width = (buffer.width * factor).roundToInt().coerceAtLeast(1)
            val height = (buffer.height * factor).roundToInt().coerceAtLeast(1)
            val view = measurable.measure(Constraints.fixed(width, height))
            layout(constraints.maxWidth, constraints.maxHeight) {
                view.place((constraints.maxWidth - width) / 2, (constraints.maxHeight - height) / 2)
            }
        },
        update = { view ->
            view.keepScreenOn = !player.paused && !player.completed && !player.failed && !player.closing
        },
    )
    val frameCallback by rememberUpdatedState(onFrame)
    LaunchedEffect(surface, player.ready, onFrame != null, miniature) {
        if (!player.ready || onFrame == null || miniature) {
            return@LaunchedEffect
        }
        withTimeoutOrNull(if (player.awaitingPicture) { 12_000L } else { 280L }) {
            while (true) {
                if (!player.redrawingSurface && surface.holder.surface.isValid && surface.width > 0 && surface.height > 0 &&
                    readSurface(surface, Rect(0, 0, 1, 1), 1, 1) { Unit } != null
                ) {
                    player.pictureReady()
                    break
                }
                withFrameNanos { }
            }
        }
        if (!player.awaitingPicture && !player.failed && !player.closing) {
            frameCallback?.invoke()
        }
    }
    val area = remember(size, aspect) { contentRect(size.width, size.height, aspect) }
    val enabled = allowPip && player.ready && !player.paused && !player.completed && !player.failed && !player.closing
    val advance by rememberUpdatedState(next)
    val action = player.pipActionName()
    DisposableEffect(activity, player) {
        val host = requireNotNull(activity)
        val receiver = object : BroadcastReceiver() {
            /** 小窗动作只控制当前播放实例，切集后旧操作立即失效。 */
            override fun onReceive(context: Context, intent: Intent) {
                if (!host.miniature || player.closing || intent.action != action) {
                    return
                }
                when (intent.getIntExtra("command", 0)) {
                    1 -> if (!player.paused && !player.completed) { player.pause() }
                    2 -> player.seek(player.displaySeconds + player.gestures.forward)
                    3 -> advance?.invoke()
                    4 -> player.seek(player.displaySeconds - player.gestures.rewind)
                    5 -> if (player.paused || player.completed) { player.toggle() }
                }
            }
        }
        ContextCompat.registerReceiver(host, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        player.onPausePlayback = {
            if (host.pipAllowed && !host.miniature) {
                host.configurePip(false, player.aspect, Rect())
            }
        }
        onDispose {
            player.onPausePlayback = null
            host.unregisterReceiver(receiver)
            host.configurePip(false, 1f, Rect())
        }
    }
    val gestures = player.gestures
    val sourceArea = when {
        miniature -> null
        player.cropped -> Rect(0, 0, size.width, size.height)
        else -> area
    }
    LaunchedEffect(enabled, aspect, sourceArea, player.paused, next != null, player.completed, gestures) {
        if (activity != null && sourceArea?.isEmpty != true) {
            val actions = activity.playbackActions(player, next != null)
            activity.configurePip(enabled && !player.paused, aspect, sourceArea ?: Rect(), actions)
        }
    }
    LaunchedEffect(player.ready, player.smartFrame, area, miniature) {
        if (!player.smartFrame || !player.ready || miniature || area.isEmpty || aspect <= 0f) {
            return@LaunchedEffect
        }
        while (player.redrawingSurface) {
            withFrameNanos { }
        }
        player.scale(1f)
        var previous = 0f
        repeat(10) { attempt ->
            delay(if (attempt < 5) { 480L } else { 1800L })
            if (player.closing || player.failed || player.completed || !player.smartFrame) {
                return@LaunchedEffect
            }
            if (player.redrawingSurface || player.buffering || (attempt >= 5 && player.paused)) {
                previous = 0f
                return@repeat
            }
            val pixels = sample(surface, picture)
            val factor = if (pixels != null) {
                withContext(Dispatchers.Default) {
                    borderZoom(pixels, 128, 80, aspect, size.width.toFloat() / size.height)
                }
            } else { null }
            if (factor == null) {
                previous = 0f
                return@repeat
            }
            if (abs(factor - previous) < 0.03f) {
                player.scale(min(previous, factor))
                return@LaunchedEffect
            }
            previous = factor
        }
    }
}

/** 仅正在播放且未打开面板时允许回桌面进入画中画，系统拒绝时保持普通后台暂停。 */
internal fun MainActivity.configurePip(enabled: Boolean, aspect: Float, area: Rect, actions: List<RemoteAction> = emptyList()) {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) || isDestroyed) {
        return
    }
    val ratio = aspect.takeIf { it > 0f }?.coerceIn(0.42f, 2.38f) ?: (16f / 9)
    val params = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).roundToInt(), 1000))
    params.setActions(actions)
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

/** 每个播放实例使用独立的动作名称，旧小窗按钮不会控制新影片。 */
private fun LocalPlayer.pipActionName(): String = "dev.waveflow.android.pip." + System.identityHashCode(this)

/** 小窗最多放三个常用操作，有下一集时优先保留换集；完播后不提供无效的跳转。 */
internal fun MainActivity.playbackActions(player: LocalPlayer, hasNext: Boolean): List<RemoteAction> {
    val action = player.pipActionName()
    val stopped = player.paused || player.completed
    return buildList {
        if (!hasNext && !player.completed) {
            add(pipAction(action, 4, R.drawable.ic_replay10, getString(R.string.rewind, player.gestures.rewind)))
        }
        add(pipAction(action, if (stopped) { 5 } else { 1 }, if (stopped) { R.drawable.ic_play } else { R.drawable.ic_pause },
            getString(if (stopped) { R.string.play } else { R.string.pause })))
        if (!player.completed) {
            add(pipAction(action, 2, R.drawable.ic_forward, getString(R.string.forward, player.gestures.forward)))
        }
        if (hasNext) {
            add(pipAction(action, 3, R.drawable.ic_next, getString(R.string.next_episode)))
        }
    }
}

/** 广播绑定当前包与不可变操作号，不向外部暴露播放地址和标题。 */
private fun MainActivity.pipAction(action: String, code: Int, icon: Int, label: String): RemoteAction {
    val intent = Intent(action).setPackage(packageName).putExtra("command", code)
    val pending = PendingIntent.getBroadcast(this, code, intent, PendingIntent.FLAG_IMMUTABLE)
    return RemoteAction(Icon.createWithResource(this, icon), label, label, pending)
}
