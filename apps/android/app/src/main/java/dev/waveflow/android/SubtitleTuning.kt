package dev.waveflow.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/** 保持播放画面可见并即时生效；位图字幕仅提供时间调整。 */
@Composable
internal fun SubtitleTuning(player: LocalPlayer, back: () -> Unit, secondary: Boolean = false, align: () -> Unit = {}) {
    val selected = player.subtitles.firstOrNull { if (secondary) { it.id == player.secondaryId } else { it.selected } }
    val bitmap = selected?.codec in setOf("HDMV_PGS_SUBTITLE", "DVD_SUBTITLE", "DVB_SUBTITLE", "PGS", "VOBSUB")
    Row(
        Modifier.fillMaxWidth().padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LocalIconButton(R.drawable.ic_back, R.string.caption_hide, background = false, click = back)
        Text(
            stringResource(R.string.caption_tune), Modifier.weight(1f), color = Color.White,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        TextButton(
            onClick = {
                if (secondary) {
                    player.adjustSecondary(90, 76)
                    return@TextButton
                }
                player.resetTiming()
                if (!bitmap) {
                    player.adjustSubtitles(100, 0, 0)
                }
            },
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.height(40.dp).background(Orange.copy(alpha = 0.10f), RoundedCornerShape(8.dp)),
            contentPadding = PaddingValues(horizontal = 13.dp),
        ) {
            Text(stringResource(R.string.caption_reset), color = Orange, fontSize = 13.sp)
        }
    }
    SheetDivider()
    val presets = CaptionPreset.entries
    if (!secondary && !bitmap) {
        PlayerTabs(
            options = presets.map { preset -> SheetTab(stringResource(preset.label), "subtitle-preset-${preset.name}") },
            selected = presets.indexOf(player.captionPreset),
            modifier = Modifier.fillMaxWidth(),
            scrollable = true,
        ) { index ->
            player.adjustCaptionPreset(presets[index])
        }
        SheetDivider()
    }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (secondary) {
            if (!bitmap) {
                val size = player.secondarySize
                Adjustment(stringResource(R.string.caption_size), "$size%", size, 60..180, 10) {
                    player.adjustSecondary(size = it)
                }
            }
            if (!bitmap) {
                SheetDivider(inset = true)
            }
            val position = player.secondaryPosition
            Adjustment(stringResource(R.string.caption_position), "$position%", position, 30..100, 2) {
                player.adjustSecondary(position = it)
            }
            return@Column
        }
        if (!bitmap) {
            val size = player.subtitleSize
            val raise = player.subtitleRaise
            Adjustment(stringResource(R.string.caption_size), "$size%", size, 60..180, 10) {
                player.adjustSubtitles(size = it)
            }
            SheetDivider(inset = true)
            Adjustment(stringResource(R.string.caption_raise), "$raise%", raise, 0..40, 2) {
                player.adjustSubtitles(raise = it)
            }
        }
        if (!bitmap) {
            SheetDivider(inset = true)
        }
        val caption = player.activeCaption
        if (!bitmap && caption != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = align,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.height(44.dp).background(Color.White.copy(alpha = 0.045f), RoundedCornerShape(8.dp)),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) {
                    Text(stringResource(R.string.alignment), color = Color.White, fontSize = 13.sp)
                }
                CaptionExportButton(caption, selected?.name.orEmpty())
            }
        }
        val offset = player.subtitleOffset
        val time = String.format(LocalConfiguration.current.locales[0], "%.1f", abs(offset) / 10.0)
        val value = when {
            offset < 0 -> stringResource(R.string.caption_ahead, time)
            offset > 0 -> stringResource(R.string.caption_later, time)
            else -> stringResource(R.string.caption_seconds, time)
        }
        Adjustment(
            stringResource(R.string.caption_delay), value, offset, -3000..3000, 1,
            stringResource(R.string.caption_earlier), stringResource(R.string.caption_after),
        ) {
            player.adjustSubtitles(offset = it)
        }
    }
}

/** 两侧步进按钮固定位置，触底禁用，数值变化时不挤动触控区。 */
@Composable
internal fun Adjustment(
    label: String, value: String, current: Int, range: IntRange, step: Int,
    decrease: String = stringResource(R.string.caption_less, label),
    increase: String = stringResource(R.string.caption_more, label),
    change: (Int) -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            label, Modifier.weight(1f), color = Color.White, fontSize = 13.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        AdjustmentButton(R.drawable.ic_minus, decrease, current > range.first) {
            change(current - step)
        }
        Box(
            Modifier.widthIn(min = 92.dp, max = 104.dp).height(38.dp).clip(shape)
                .background(PanelQuiet).border(1.dp, Color.White.copy(alpha = 0.06f), shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                value, textAlign = TextAlign.Center, color = Color.White,
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            )
        }
        AdjustmentButton(R.drawable.ic_plus, increase, current < range.last) {
            change(current + step)
        }
    }
}

/** 校准按钮和数值框共用圆角，禁用时保留占位并降低对比度。 */
@Composable
private fun AdjustmentButton(icon: Int, label: String, enabled: Boolean, click: () -> Unit) {
    IconButton(
        onClick = click,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(8.dp))
                .background(Color.White.copy(alpha = 0.045f))
                .border(
                    1.dp,
                    if (enabled) { Orange.copy(alpha = 0.24f) } else { Color.White.copy(alpha = 0.06f) },
                    RoundedCornerShape(8.dp),
                )
                .graphicsLayer { alpha = if (enabled) { 1f } else { 0.42f } },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, Modifier.size(18.dp), if (enabled) { Orange } else { Muted })
        }
    }
}
