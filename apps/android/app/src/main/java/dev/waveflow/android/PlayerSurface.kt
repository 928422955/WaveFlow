package dev.waveflow.android

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.view.Choreographer
import android.view.PixelCopy
import android.view.SurfaceHolder
import androidx.core.graphics.createBitmap
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal class PlayerSurface(
    private val player: LocalPlayer,
    private val engine: MPVLib,
    private val main: Handler,
    private val start: () -> Unit,
) : SurfaceHolder.Callback2 {
    private val closed get() = player.closed
    private val closing get() = player.closing
    private val failed get() = player.failed
    private val completed get() = player.completed
    private val paused get() = player.paused
    private val buffering get() = player.buffering
    private val ready get() = player.ready
    var attached = false
        private set
    private var outputSize = ""
    private var pendingDraw: SurfaceRedraw? = null
    internal val redrawingSurface get() = pendingDraw != null
    private val drawTimeout = Runnable { finishRedraw() }
    private var started = false
    private var bound: SurfaceHolder? = null

    suspend fun snapshot(): Bitmap? {
        val holder = bound ?: return null
        val size = holder.surfaceFrame
        if (!attached || !holder.surface.isValid || size.isEmpty || closed) {
            return null
        }
        val scale = minOf(1f, 960f / maxOf(size.width(), size.height()))
        val image = createBitmap((size.width() * scale).roundToInt().coerceAtLeast(1),
            (size.height() * scale).roundToInt().coerceAtLeast(1))
        return withTimeoutOrNull(100L) {
            suspendCancellableCoroutine { result ->
                try {
                    PixelCopy.request(holder.surface, image, { status ->
                        if (result.isActive && status == PixelCopy.SUCCESS && bound === holder) {
                            result.resume(image)
                        } else {
                            image.recycle()
                            if (result.isActive) {
                                result.resume(null)
                            }
                        }
                    }, main)
                } catch (_: IllegalArgumentException) {
                    image.recycle()
                    result.resume(null)
                }
            }
        }
    }

    /** 画面恢复时只重绑输出，不重复打开文件或重置进度。 */
    override fun surfaceCreated(holder: SurfaceHolder) {
        if (closed) {
            return
        }
        if (bound === holder && attached) {
            return
        }
        finishRedraw()
        detach()
        bound = holder
        engine.attachSurface(holder.surface)
        attached = true
        if (started) {
            engine.setPropertyString("vo", "gpu")
        }
    }

    /** 只有实际缓冲区变化才通知 libmpv，切换观看方向不重配输出。 */
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (bound === holder && !closed && attached && width > 0 && height > 0) {
            val size = "${width}x$height"
            if (size == outputSize) {
                return
            }
            finishRedraw()
            outputSize = size
            engine.setPropertyString("android-surface-size", size)
            if (!started) {
                started = true
                start()
                return
            }
        }
    }

    /** 尺寸变更由 libmpv 直接重绘，暂停时也不发 seek，避免重新读取原片。 */
    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        if (bound === holder && attached && !closing && !closed && outputSize.isNotEmpty()) {
            engine.setPropertyString("android-surface-size", outputSize)
        }
    }

    /** OSD 尺寸是渲染目标，不是出帧通知。播放时等帧号前进，暂停时等重绘周期，再确认缓冲区可读。 */
    private inner class SurfaceRedraw(val holder: SurfaceHolder, val complete: Runnable) : Choreographer.FrameCallback {
        private val target = Rect(holder.surfaceFrame)
        private var aligned = false
        private var frame: Int? = null

        /** 只在切换窗口的短时间内查询；重复旋转时旧请求不得完成新窗口的回调。 */
        override fun doFrame(frameTimeNanos: Long) {
            if (pendingDraw !== this) {
                return
            }
            if (closed || closing || !attached || failed || !holder.surface.isValid || target != holder.surfaceFrame) {
                finishRedraw()
                return
            }
            if (!aligned) {
                aligned = engine.getPropertyInt("osd-dimensions/w") == target.width() &&
                    engine.getPropertyInt("osd-dimensions/h") == target.height()
                if (aligned && !paused) {
                    frame = engine.getPropertyInt("estimated-frame-number")
                }
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            if (!paused && !buffering && !completed && frame != null && frame == engine.getPropertyInt("estimated-frame-number")) {
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            val pixel = createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val corner = Rect(target.right - 1, target.bottom - 1, target.right, target.bottom)
            try {
                PixelCopy.request(holder.surface, corner, pixel, { status ->
                    pixel.recycle()
                    if (pendingDraw === this) {
                        when (status) {
                            PixelCopy.SUCCESS, PixelCopy.ERROR_SOURCE_INVALID, PixelCopy.ERROR_DESTINATION_INVALID -> finishRedraw()
                            else -> Choreographer.getInstance().postFrameCallback(this)
                        }
                    }
                }, main)
            } catch (_: IllegalArgumentException) {
                pixel.recycle()
                finishRedraw()
            }
        }
    }

    /** 旋转时异步等待内核跟上窗口，再允许系统提交转场；首次开播由首帧遮罩处理。 */
    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) {
        if (bound !== holder) {
            drawingFinished.run()
            return
        }
        finishRedraw()
        if (!ready || !attached || closed || closing || failed || !holder.surface.isValid || holder.surfaceFrame.isEmpty) {
            drawingFinished.run()
            return
        }
        val request = SurfaceRedraw(holder, drawingFinished)
        pendingDraw = request
        Choreographer.getInstance().postFrameCallback(request)
        main.postDelayed(drawTimeout, 300L)
    }

    /** 重复旋转、输出销毁或内核超时都要交还系统回调，且每次只完成一次。 */
    fun finishRedraw() {
        val finished = pendingDraw ?: return
        pendingDraw = null
        Choreographer.getInstance().removeFrameCallback(finished)
        main.removeCallbacks(drawTimeout)
        finished.complete.run()
    }

    /** Surface 销毁前先让渲染线程停止使用旧窗口。 */
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (bound === holder) {
            finishRedraw()
            detach()
        }
    }

    /** 避免页面退出和系统回调重复释放同一窗口。 */
    @Synchronized
    fun detach() {
        if (!attached) {
            return
        }
        engine.setPropertyString("vo", "null")
        engine.detachSurface()
        bound = null
        attached = false
        outputSize = ""
    }
}
