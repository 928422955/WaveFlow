package dev.waveflow.android

import uniffi.waveflow_mobile.Original

internal data class VersionHandoff(
    val seconds: Int, val duration: Int, val paused: Boolean, val speed: Double,
    val quality: PlaybackQuality, val statistics: Boolean, val preserve: Boolean = false,
) {
    /** 仅时长相近的版本沿用当前位置，不将较长剪辑的进度跳到短版片尾。 */
    fun resume(length: Int): Int = when {
        preserve -> seconds.coerceIn(0, maxOf(0, length - 1))
        duration <= 0 || seconds !in 1 until length - 2 -> 0
        kotlin.math.abs(duration - length) > maxOf(2, duration / 100) -> 0
        else -> seconds
    }
}

internal enum class QualityChoice(val label: Int) {
    LIBRARY(R.string.quality_original),
    RESOLUTION(R.string.quality_largest),
    SMALL(R.string.quality_smallest),
    AUTO(R.string.quality_auto),
    HARDWARE(R.string.quality_direct),
    COMPATIBLE(R.string.quality_copy),
    SOFTWARE(R.string.quality_cpu),
    BALANCED(R.string.quality_default),
    SMOOTH(R.string.quality_fast),
    HIGH(R.string.quality_high),
    SDR(R.string.quality_sdr),
    SOFT(R.string.quality_soft),
    BASE(R.string.quality_base),
    ORIGINAL(R.string.quality_standard),
    NIGHT(R.string.quality_night),
    LEVEL(R.string.quality_level),
}

internal enum class QualityField(val label: Int, val icon: Int, val choices: List<QualityChoice>) {
    SOURCE(R.string.quality_source, R.drawable.ic_film_reel,
        listOf(QualityChoice.LIBRARY, QualityChoice.RESOLUTION, QualityChoice.SMALL)),
    DECODER(R.string.quality_decoder, R.drawable.ic_screen,
        listOf(QualityChoice.AUTO, QualityChoice.HARDWARE, QualityChoice.COMPATIBLE, QualityChoice.SOFTWARE)),
    RENDER(R.string.quality_render, R.drawable.ic_tune,
        listOf(QualityChoice.BALANCED, QualityChoice.SMOOTH, QualityChoice.HIGH)),
    OUTPUT(R.string.quality_output, R.drawable.ic_sun,
        listOf(QualityChoice.AUTO, QualityChoice.SDR, QualityChoice.SOFT)),
    DOLBY(R.string.quality_dolby, R.drawable.ic_film_reel,
        listOf(QualityChoice.AUTO, QualityChoice.BASE)),
    SOUND(R.string.quality_audio, R.drawable.ic_volume,
        listOf(QualityChoice.ORIGINAL, QualityChoice.NIGHT, QualityChoice.LEVEL));

    val key get() = "quality-$name"
}

internal class PlaybackQuality(private val values: Map<QualityField, QualityChoice> = emptyMap()) {
    operator fun get(field: QualityField): QualityChoice = values[field] ?: field.choices.first()

    /** 片内调整生成新快照，不写回全局偏好。 */
    fun with(field: QualityField, choice: QualityChoice): PlaybackQuality {
        require(choice in field.choices)
        return PlaybackQuality(values + (field to choice))
    }

    /** 只在没有手选版本、副本或断点时排序；缺少规格不按文件名猜测。 */
    fun preferred(versions: List<Original>): Original? = when (get(QualityField.SOURCE)) {
        QualityChoice.RESOLUTION -> versions.maxByOrNull {
            it.title.substringAfterLast(" · ", "").removeSuffix("p").toIntOrNull() ?: 0
        }
        QualityChoice.SMALL -> versions.minByOrNull { it.bytes?.takeIf { size -> size > 0 } ?: Long.MAX_VALUE }
        else -> versions.firstOrNull()
    }

    /** 硬解优先允许直接纹理输出；自动使用内核安全列表，避免强制 RGB 转换。 */
    fun decoder(hasHardware: Boolean): String = when {
        !hasHardware -> "no"
        get(QualityField.DECODER) == QualityChoice.HARDWARE -> "mediacodec,mediacodec-copy"
        get(QualityField.DECODER) == QualityChoice.COMPATIBLE -> "mediacodec-copy"
        get(QualityField.DECODER) == QualityChoice.SOFTWARE -> "no"
        else -> "auto"
    }

    /** 仅为已知兼容的杜比视界版本去除动态元数据，不能剥离 Profile 5 的色彩信息。 */
    fun videoFilter(profile: Int?): String =
        if (get(QualityField.DOLBY) == QualityChoice.BASE && (profile == 7 || profile == 8)) {
            "format=dolbyvision=no:enhancement-layer=no"
        } else {
            ""
        }

    /** 仅使用轨道自带的动态范围或增益数据，不给无标记音轨强行增益。 */
    fun sound(): Map<String, String> = mapOf(
        "ad-lavc-ac3drc" to if (get(QualityField.SOUND) == QualityChoice.NIGHT) { "1" } else { "0" },
        "replaygain" to if (get(QualityField.SOUND) == QualityChoice.LEVEL) { "track" } else { "no" },
    )

    /** 输出目标与片源格式分离，自动模式不强制把普通视频拉到 PQ。 */
    fun picture(hdr: Boolean): Map<String, String> {
        val rendering = get(QualityField.RENDER)
        val output = get(QualityField.OUTPUT)
        val automatic = hdr && output == QualityChoice.AUTO
        return mapOf(
            "scale" to when (rendering) {
                QualityChoice.SMOOTH -> "bilinear"
                QualityChoice.HIGH -> "lanczos"
                else -> "spline16"
            },
            "dscale" to if (rendering == QualityChoice.HIGH) { "mitchell" } else { "bilinear" },
            "cscale" to if (rendering == QualityChoice.HIGH) { "spline16" } else { "bilinear" },
            "target-prim" to if (automatic) { "auto" } else { "bt.709" },
            "target-trc" to if (automatic) { "auto" } else { "bt.1886" },
            "tone-mapping" to when {
                automatic -> "auto"
                output == QualityChoice.SOFT -> "reinhard"
                else -> "mobius"
            },
        )
    }
}
