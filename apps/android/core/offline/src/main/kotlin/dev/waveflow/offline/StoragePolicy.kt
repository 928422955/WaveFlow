package dev.waveflow.offline

private const val SAFETY_MARGIN = 16L * 1024 * 1024

data class StorageEstimate(val knownBytes: Long, val incomplete: Boolean) {
    /** 留出应用索引与封面空间，不预支操作系统可能清理的缓存。 */
    fun fits(available: Long): Boolean = available >= SAFETY_MARGIN && knownBytes <= available - SAFETY_MARGIN
}

/** 合计所选原片还需写入的字节；未知大小单独标记，极端输入饱和而不回绕。 */
fun estimateStorage(remaining: List<Long?>): StorageEstimate {
    var total = 0L
    var incomplete = false
    for (bytes in remaining) {
        if (bytes == null || bytes < 0) {
            incomplete = true
            continue
        }
        total += bytes.coerceAtMost(Long.MAX_VALUE - total)
    }
    return StorageEstimate(total, incomplete)
}
