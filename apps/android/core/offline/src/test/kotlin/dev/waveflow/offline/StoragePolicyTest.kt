package dev.waveflow.offline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoragePolicyTest {
    /** 已缓存文件不重复占用，未知大小不得掩盖已知部分的空间不足。 */
    @Test
    fun countsKnownBytesAndPreservesHeadroom() {
        val batch = estimateStorage(listOf(0, 4_294_967_296L, null, 100))
        assertTrue(batch.incomplete)
        assertEquals(4_294_967_396L, batch.knownBytes)
        assertFalse(batch.fits(batch.knownBytes))
        assertTrue(batch.fits(batch.knownBytes + 16L * 1024 * 1024))
    }

    /** 畸形总大小按最大值处理，避免溢出后误认为可以下载。 */
    @Test
    fun neverWrapsOnOversizedSeasons() {
        val batch = estimateStorage(listOf(Long.MAX_VALUE, 1))
        assertEquals(Long.MAX_VALUE, batch.knownBytes)
        assertFalse(batch.fits(Long.MAX_VALUE))
    }
}
