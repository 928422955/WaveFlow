package dev.waveflow.android

import org.json.JSONException
import org.json.JSONObject

private val publicWork = Regex("""(Movie|Episode):(tmdb:[1-9]\d{0,15}|imdb:tt\d{5,12})""")
private val fingerprint = Regex("[a-f0-9]{64}")
private val language = Regex("(?:[a-z]{2,3}(?:-[A-Za-z]{2,8}){0,2})?")

/** 仅承载公开作品编号和播放偏好，不接受路径、服务器、账号或轨道文件。 */
internal data class Handoff(
    val work: String, val edition: String, val position: Int, val duration: Int,
    val audio: String, val subtitles: String, val issued: Long,
) {
    /** 发送和接收使用同一字段约束，时间戳为 UTC 秒。 */
    private fun valid(): Boolean =
        publicWork.matches(work) && fingerprint.matches(edition) && duration in 1..604800 &&
            position in 0 until duration && language.matches(audio) &&
            (subtitles == "off" || language.matches(subtitles)) && issued > 0

    /** 只在已配对通道中发送，非法内容不生成报文。 */
    fun encode(): String {
        require(valid())
        return JSONObject().put("v", 1).put("work", work).put("edition", edition)
            .put("position", position).put("duration", duration).put("audio", audio)
            .put("subtitles", subtitles).put("issued", issued).toString()
    }

    companion object {
        /** 仅返回待确认候选，拒绝未配对、过期、版本冲突或本机有更新进度的请求。 */
        fun candidate(message: String, paired: Boolean, now: Long, lastChanged: Long,
            localWork: String, localEdition: String, localDuration: Int): Handoff? {
            if (!paired || message.length > 1024) { return null }
            try {
                val data = JSONObject(message)
                if (data.length() != 8 || data.get("v") != 1) { return null }
                val issued = when (val stamp = data.get("issued")) {
                    is Long -> stamp
                    is Int -> stamp.toLong()
                    else -> return null
                }
                if (issued !in (now - 120)..(now + 5) || issued <= lastChanged) { return null }
                val entry = Handoff(
                    data.getString("work"), data.getString("edition"),
                    data.get("position") as? Int ?: return null, data.get("duration") as? Int ?: return null,
                    data.get("audio") as? String ?: return null, data.get("subtitles") as? String ?: return null, issued,
                )
                return entry.takeIf {
                    it.valid() && it.work == localWork && it.edition == localEdition && it.duration == localDuration
                }
            } catch (_: JSONException) {
                return null
            }
        }
    }
}
