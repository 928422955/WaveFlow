package dev.waveflow.android

import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import org.junit.Assume.assumeTrue
import org.junit.Test

class OffscreenDecodeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as WaveFlowApp

    @Test
    fun hevcDoubleSpeed() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("offscreen") == "true")
        val trial = DecoderTrial(args.getString("decoder"))
        val file = File.createTempFile("hevc-test", ".mp4", app.cacheDir)
        try {
            val descriptor = instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/wave-perf-hevc-sdr.mp4")
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            check(file.length() > 0) { "Missing HEVC fixture" }
            ImageReader.newInstance(1920, 960, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).use { output ->
                val worker = HandlerThread("waveflow-decode-test").apply { start() }
                val delivered = AtomicInteger()
                val incompatible = AtomicBoolean()
                output.setOnImageAvailableListener({ reader ->
                    try {
                        reader.acquireLatestImage()?.use { delivered.incrementAndGet() }
                    } catch (_: UnsupportedOperationException) {
                        incompatible.set(true)
                    }
                }, Handler(worker.looper))
                try {
                    measure(file, trial, output, delivered, incompatible)
                } finally {
                    output.setOnImageAvailableListener(null, null)
                    worker.quitSafely()
                    worker.join(2000)
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun measure(
        file: File, trial: DecoderTrial, output: ImageReader, delivered: AtomicInteger, incompatible: AtomicBoolean,
    ) {
        val quality = trial.handoff(app)?.quality ?: app.preferences.quality
        val policy = DecoderPolicy(app)
        val engine = checkNotNull(MPVLib.create(app))
        try {
            engine.requestLogMessages("no")
            engine.setOptionString("config", "no")
            engine.setOptionString("idle", "yes")
            engine.setOptionString("vo", "gpu")
            engine.setOptionString("gpu-context", "android")
            engine.setOptionString("audio", "no")
            engine.setOptionString("sub-auto", "no")
            if (policy.codecs.isNotEmpty()) {
                engine.setOptionString("hwdec-codecs", policy.codecs)
                engine.setOptionString("hwdec-software-fallback", "yes")
            }
            val decoder = quality.decoder(policy.codecs.isNotEmpty())
            check(engine.setOptionString("hwdec", decoder) >= 0)
            for ((option, value) in quality.picture(policy.hdr)) {
                engine.setOptionString(option, value)
            }
            engine.setOptionString("speed", "2.0")
            engine.init()
            engine.attachSurface(output.surface)
            engine.setPropertyString("android-surface-size", "1920x960")
            val start = SystemClock.elapsedRealtime()
            engine.command(arrayOf("loadfile", file.absolutePath, "replace"))
            while (delivered.get() < 2 || (engine.getPropertyDouble("time-pos") ?: 0.0) <= 0.0) {
                check(!incompatible.get()) { "Unsupported output format" }
                check(SystemClock.elapsedRealtime() - start < 12000) { "No advancing video frames" }
                SystemClock.sleep(10)
            }
            val startupMs = SystemClock.elapsedRealtime() - start
            val startupDrops = checkNotNull(engine.getPropertyInt("frame-drop-count"))
            val startupSkips = checkNotNull(engine.getPropertyInt("decoder-frame-drop-count"))
            val begin = SystemClock.elapsedRealtime()
            val position = checkNotNull(engine.getPropertyDouble("time-pos"))
            val frames = delivered.get()
            check(engine.getPropertyString("video-format") == "hevc")
            check(engine.getPropertyInt("width") == 3840 && engine.getPropertyInt("height") == 1920)
            check(engine.getPropertyDouble("speed") == 2.0)
            SystemClock.sleep(4000)
            val elapsed = SystemClock.elapsedRealtime() - begin
            val advanced = checkNotNull(engine.getPropertyDouble("time-pos")) - position
            val actual = checkNotNull(engine.getPropertyString("hwdec-current")).let { if (it == "no") { "CPU" } else { it } }
            check(!incompatible.get()) { "Unsupported output format" }
            val dropped = checkNotNull(engine.getPropertyInt("frame-drop-count")) - startupDrops
            val skipped = checkNotNull(engine.getPropertyInt("decoder-frame-drop-count")) - startupSkips
            val received = delivered.get() - frames
            val matched = trial.matches(actual)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("offscreenMetrics", "requested=${trial.requested} actual=$actual matched=$matched " +
                    "startupMs=$startupMs startupDrops=$startupSkips/$startupDrops " +
                    "wallMs=$elapsed advanced=$advanced delivered=$received decoderDrops=$skipped outputDrops=$dropped")
            })
            check(matched) { "Decoder fallback" }
            check(received > 0 && abs(advanced - elapsed / 500.0) <= 0.5) { "Decode throughput outside 2x tolerance" }
            check(skipped == 0 && dropped == 0) { "Frames dropped during playback" }
        } finally {
            engine.setPropertyString("vo", "null")
            engine.detachSurface()
            engine.destroy()
        }
    }
}
