package dev.waveflow.offline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResumePolicyTest {
    private val media = MediaKey("nas", "alice", "s1e3", "original")
    private val checkpoint = DownloadCheckpoint(media, 4_294_967_296L, 5_000_000_000L, "\"cut-a\"")
    private val response = PartialResponse(
        status = 206,
        contentRange = "bytes 4294967296-4999999999/5000000000",
        contentLength = 705_032_704L,
        entityTag = "\"cut-a\"",
        contentEncoding = null,
    )

    /** 未提供强校验标识仍能估算大小，但不能接受整页、压缩或错位响应。 */
    @Test
    fun measuresOnlyTheRequestedFirstByte() {
        val probe = PartialResponse(206, "bytes 0-0/11185515836", 1, null, null)
        assertEquals(11185515836L, probe.originalSize())
        assertNull(probe.copy(status = 200, contentLength = 4303).originalSize())
        assertNull(probe.copy(contentEncoding = "gzip").originalSize())
        assertNull(probe.copy(contentLength = 2).originalSize())
        assertNull(probe.copy(contentLength = null).originalSize())
        for (range in listOf(null, "bytes 0-1/8", "bytes 1-1/8", "bytes 0-0/0", "bytes 0-0/*", "bytes 0-0/9223372036854775808")) {
            assertNull(probe.copy(contentRange = range).originalSize())
        }
    }

    /** 大文件偏移量不能截为 32 位；服务端分段返回时不提前标记完成。 */
    @Test
    fun acceptsValidatedRangesAboveFourGiB() {
        assertEquals(
            ResumeRequest("bytes=4294967296-", "\"cut-a\""),
            checkpoint.resumeRequest(media, checkpoint.savedBytes),
        )
        assertEquals(705_032_704L, checkpoint.appendLimit(media, checkpoint.savedBytes, response))
        val chunk = response.copy(contentRange = "bytes 4294967296-4294967395/5000000000", contentLength = null)
        assertEquals(100L, checkpoint.appendLimit(media, checkpoint.savedBytes, chunk))
    }

    /** 版本、磁盘长度或校验标识不可靠时，不能发送续传请求。 */
    @Test
    fun rejectsStaleCheckpoints() {
        assertNull(checkpoint.resumeRequest(media.copy(versionId = "other"), checkpoint.savedBytes))
        assertNull(checkpoint.resumeRequest(media, checkpoint.savedBytes - 1))
        assertNull(checkpoint.copy(savedBytes = 0).resumeRequest(media, 0))
        assertNull(checkpoint.copy(savedBytes = checkpoint.totalBytes).resumeRequest(media, checkpoint.totalBytes))
        for (tag in listOf(null, "cut-a", "W/\"cut-a\"", "\"cut-a\"\r\n")) {
            assertNull(checkpoint.copy(entityTag = tag).resumeRequest(media, checkpoint.savedBytes))
        }
    }

    /** 不能把服务端回退的整文件或其他版本写到旧文件末尾。 */
    @Test
    fun refusesMismatchedResponses() {
        val invalid = listOf(
            response.copy(status = 200),
            response.copy(status = 416),
            response.copy(entityTag = null),
            response.copy(entityTag = "\"cut-b\""),
            response.copy(contentEncoding = "gzip"),
            response.copy(contentLength = 12),
            response.copy(contentRange = null),
            response.copy(contentRange = "bytes 4294967295-4999999998/5000000000"),
            response.copy(contentRange = "bytes 4294967296-4999999999/5000000001"),
            response.copy(contentRange = "bytes 4294967296-4999999999/*"),
            response.copy(contentRange = "bytes 4294967296-9223372036854775808/5000000000"),
        )
        for (candidate in invalid) {
            assertNull(checkpoint.appendLimit(media, checkpoint.savedBytes, candidate))
        }
    }
}
