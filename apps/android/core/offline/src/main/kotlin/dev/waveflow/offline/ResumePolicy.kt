package dev.waveflow.offline

data class DownloadCheckpoint(
    val media: MediaKey,
    val savedBytes: Long,
    val totalBytes: Long,
    val entityTag: String?,
)

data class PartialResponse(
    val status: Int,
    val contentRange: String?,
    val contentLength: Long?,
    val entityTag: String?,
    val contentEncoding: String?,
)

@ConsistentCopyVisibility
data class ResumeRequest internal constructor(
    val range: String,
    val ifRange: String,
)

private val strongTag = Regex("\"[!#-~\\x80-\\xff]*\"")
private val byteRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

/** 只有强实体标记才能证明断点两侧的字节属于同一个版本。 */
internal fun isStrongTag(value: String?): Boolean = value != null && strongTag.matches(value)

data class PlaybackRange(val last: Long, val total: Long, val strongTag: String?)

/** 每段在线读取只接受请求区间内的连续字节；跨段时必须保持相同的总长和已有强标记。 */
fun PartialResponse.playbackRange(start: Long, last: Long, size: Long?, tag: String?): PlaybackRange? {
    if (status != 206 || start < 0 || last < start ||
        (contentEncoding != null && !contentEncoding.equals("identity", ignoreCase = true)) ||
        (tag != null && tag != entityTag)
    ) {
        return null
    }
    val range = byteRange.matchEntire(contentRange ?: return null) ?: return null
    val (first, end, length) = range.destructured
    val total = length.toLongOrNull() ?: return null
    val limit = end.toLongOrNull() ?: return null
    if (first.toLongOrNull() != start || limit !in start..last || limit >= total ||
        (size != null && total != size) || (contentLength != null && contentLength >= 0 && contentLength != limit - start + 1)
    ) {
        return null
    }
    return PlaybackRange(limit, total, entityTag?.takeIf(::isStrongTag))
}

/** 仅从首字节请求的精确区间获取原片大小，不能把登录页或响应体长度当成原片长度。 */
fun PartialResponse.originalSize(): Long? {
    if (status != 206 || contentLength != 1L ||
        (contentEncoding != null && !contentEncoding.equals("identity", ignoreCase = true))
    ) {
        return null
    }
    val range = byteRange.matchEntire(contentRange ?: return null) ?: return null
    val (start, end, total) = range.destructured
    if (start != "0" || end != "0") {
        return null
    }
    return total.toLongOrNull()?.takeIf { it > 0 }
}

/** 只为同一原片的可信断点生成条件请求；不满足条件时保留临时文件，交由用户决定是否重下。 */
fun DownloadCheckpoint.resumeRequest(media: MediaKey, fileBytes: Long): ResumeRequest? {
    if (this.media != media || fileBytes != savedBytes || savedBytes <= 0 || savedBytes >= totalBytes) {
        return null
    }
    if (entityTag == null || !isStrongTag(entityTag)) {
        return null
    }
    return ResumeRequest("bytes=$savedBytes-", entityTag)
}

/** 返回本次最多可追加的字节数；整文件、压缩响应、错位区间和版本变化都拒绝追加。 */
fun DownloadCheckpoint.appendLimit(media: MediaKey, fileBytes: Long, response: PartialResponse): Long? {
    val request = resumeRequest(media, fileBytes) ?: return null
    if (response.status != 206 || response.entityTag != request.ifRange) {
        return null
    }
    if (response.contentEncoding != null && !response.contentEncoding.equals("identity", ignoreCase = true)) {
        return null
    }
    val match = byteRange.matchEntire(response.contentRange ?: return null) ?: return null
    val (start, end, total) = match.destructured
    val lastByte = end.toLongOrNull() ?: return null
    if (start.toLongOrNull() != savedBytes || total.toLongOrNull() != totalBytes) {
        return null
    }
    if (lastByte < savedBytes || lastByte >= totalBytes) {
        return null
    }
    val length = lastByte - savedBytes + 1
    if (response.contentLength != null && response.contentLength != length) {
        return null
    }
    return length
}
