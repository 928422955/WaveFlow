package dev.waveflow.android

import android.content.SharedPreferences
import java.util.Locale
import uniffi.waveflow_mobile.LibraryEntry

internal data class MovieInfo(val tag: String = "", val summary: String = "", val overview: String = "")

/** 保留服务端已验证的图片标识，不将带签名的请求或完整地址写进片库。 */
internal fun LibraryEntry.info(): MovieInfo {
    val score = rating?.let { String.format(Locale.ROOT, "★ %.1f", it) }
    val fields = listOfNotNull(detail.takeIf { it.isNotBlank() }, score) + genres.take(3)
    return MovieInfo(coverTag, fields.joinToString("  ·  ").take(160), overview.trim().take(2000))
}

/** 断点与离线片库共用一份非敏感展示字段；删除时同步移除。 */
internal fun SharedPreferences.Editor.putInfo(key: String, info: MovieInfo?) {
    putString("art:$key", info?.tag?.ifBlank { null })
    putString("summary:$key", info?.summary?.ifBlank { null })
    putString("overview:$key", info?.overview?.ifBlank { null })
}

/** 无服务端元数据的本机视频和旧版任务保留原先的本地显示方式。 */
internal fun SharedPreferences.info(key: String): MovieInfo = MovieInfo(
    getString("art:$key", null).orEmpty(),
    getString("summary:$key", null).orEmpty(),
    getString("overview:$key", null).orEmpty(),
)
