package dev.waveflow.android

import android.system.ErrnoException
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import okio.buffer
import okio.source

internal class OriginalStream(private val input: OnlineFile) : Closeable {
    private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
    private val host = "127.0.0.1:" + listener.localPort
    private val path = "/" + UUID.randomUUID().toString()
    val address = "http://" + host + path
    private val active = AtomicReference<Socket?>()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "waveflow-range").apply { isDaemon = true }
    }
    private val buffer = ByteArray(128 * 1024)
    @Volatile private var parsing: Socket? = null

    fun start() {
        thread(name = "waveflow-original", isDaemon = true) {
            try {
                while (!listener.isClosed) {
                    val peer = listener.accept()
                    parsing = peer
                    try {
                        if (!listener.isClosed) {
                            serve(peer)
                        }
                    } catch (_: IOException) {
                        if (listener.isClosed) { break }
                    } finally {
                        parsing = null
                        if (active.get() !== peer) {
                            runCatching { peer.close() }
                        }
                    }
                }
            } catch (_: IOException) {
                return@thread
            } finally {
                close()
                writer.execute { input.onRelease() }
                writer.shutdown()
            }
        }
    }

    private fun serve(peer: Socket) {
        peer.soTimeout = 1500
        val request = peer.source().buffer()
        val line = request.readUtf8LineStrict(256)
        val head = line == "HEAD $path HTTP/1.1"
        if (!head && line != "GET $path HTTP/1.1") {
            return
        }
        var range: String? = null
        var local = false
        var remaining = 8192L
        while (remaining > 0) {
            val header = request.readUtf8LineStrict(remaining)
            remaining -= header.length + 2
            if (header.isEmpty()) {
                break
            }
            val value = header.substringAfter(':', "").trim()
            when (header.substringBefore(':').lowercase()) {
                "host" -> {
                    if (local || value != host) {
                        return
                    }
                    local = true
                }
                "range" -> {
                    if (range != null || !value.startsWith("bytes=")) {
                        return
                    }
                    range = value.removePrefix("bytes=")
                }
            }
        }
        if (!local || remaining <= 0) {
            return
        }
        val size = input.onGetSize()
        val output = peer.getOutputStream()
        val first = if (range == null) {
            0L
        } else {
            range.substringBefore('-', "").toLongOrNull() ?: return
        }
        val last = range?.substringAfter('-')?.takeIf { it.isNotEmpty() }?.let {
            it.toLongOrNull()?.coerceAtMost(size - 1) ?: return
        } ?: (size - 1)
        if (first !in 0..last) {
            output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val headers = buildString {
            if (range == null) {
                append("HTTP/1.1 200 OK\r\n")
            } else {
                append("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $first-$last/$size\r\n")
            }
            append("Accept-Ranges: bytes\r\nContent-Type: application/octet-stream\r\n")
            append("Content-Length: ").append(last - first + 1).append("\r\nConnection: close\r\n\r\n")
        }
        output.write(headers.toByteArray())
        if (head) {
            return
        }
        val previous = active.getAndSet(peer)
        if (previous != null) {
            runCatching { previous.close() }
            val probingIndex = size > 1024 * 1024 && first >= size - 1024 * 1024 && input.bytesRead < STREAM_PROBE_BYTES
            if (probingIndex) {
                val drained = CountDownLatch(1)
                writer.execute { drained.countDown() }
                if (!drained.await(32, TimeUnit.MILLISECONDS)) {
                    input.supersede()
                }
            } else {
                input.supersede()
            }
        }
        writer.execute {
            try {
                peer.use {
                    var offset = first
                    while (offset <= last && !listener.isClosed && active.get() === peer) {
                        val length = minOf(buffer.size.toLong(), last - offset + 1).toInt()
                        val received = input.relayRead(offset, length, buffer) { active.get() === peer }
                        if (received <= 0) { break }
                        output.write(buffer, 0, received)
                        offset += received
                    }
                }
            } catch (_: ErrnoException) {
                return@execute
            } catch (_: IOException) {
                return@execute
            } finally {
                active.compareAndSet(peer, null)
            }
        }
    }

    override fun close() {
        runCatching { listener.close() }
        runCatching { parsing?.close() }
        runCatching { active.getAndSet(null)?.close() }
    }
}
