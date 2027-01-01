package dev.waveflow.android

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

internal fun sampleCopy(file: File): Long {
    val checksum = CRC32()
    RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        val buffer = ByteArray(minOf(4096L, length).toInt())
        val last = length - buffer.size
        for (offset in setOf(0L, last / 2, last)) {
            input.seek(offset)
            input.readFully(buffer)
            checksum.update(buffer)
        }
    }
    return checksum.value
}
