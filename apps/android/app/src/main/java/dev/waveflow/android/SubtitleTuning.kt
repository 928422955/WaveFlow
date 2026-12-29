package dev.waveflow.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/** 保持播放画面可见并即时生效；位图字幕仅提供时间调整。 */
@Composable
internal fun SubtitleTuning(player: LocalPlayer, back: () -> Unit, secondary: Boolean = false, align: () -> Unit = {}) {
    val selected = player.subtitles.firstOrNull { if (secondary) { it.id == player.secondaryId } else { it.selected } }
    val bitmap = selected?.codec in setOf("HDMV_PGS_SUBTITLE", "DVD_SUBTITLE", "DVB_SUBTITLE", "PGS", "VOBSUB")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.caption_hide), Modifier.size(22.dp), Color.White)
        }
        Text(stringResource(R.string.caption_tune), Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = {
            if (secondary) {
                player.adjustSecondary(90, 76)
                return@TextButton
            }
            player.resetTiming()
            if (!bitmap) {
                player.adjustSubtitles(100, 0, 0)
            }
        }) {
            Text(stringResource(R.string.caption_reset), color = Orange)
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 12.dp)) {
        if (secondary) {
            if (!bitmap) {
                val size = player.secondarySize
                Adjustment(stringResource(R.string.caption_size), "$size%", size, 60..180, 10) {
                    player.adjustSecondary(size = it)
                }
            }
            val position = player.secondaryPosition
            Adjustment(stringResource(R.string.caption_position), "$position%", position, 60..100, 2) {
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
            Adjustment(stringResource(R.string.caption_raise), "$raise%", raise, 0..40, 2) {
                player.adjustSubtitles(raise = it)
            }
        }
        if (!bitmap && player.activeCaption != null) {
            TextButton(onClick = align) { Text(stringResource(R.string.alignment)) }
        }
        val offset = player.subtitleOffset
        val time = String.format(LocalConfiguration.current.locales[0], "%.1f", abs(offset) / 10.0)
        val value = when {
            offset < 0 -> stringResource(R.string.caption_ahead, time)
            offset > 0 -> stringResource(R.string.caption_later, time)
            else -> stringResource(R.string.caption_seconds, time)
        }
        Adjustment(stringResource(R.string.caption_delay), value, offset, -3000..3000, 1,
            stringResource(R.string.caption_earlier), stringResource(R.string.caption_after)) {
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Color.White, fontSize = 15.sp)
        IconButton(onClick = { change(current - step) }, enabled = current > range.first,
            modifier = Modifier.semantics { contentDescription = decrease }) {
            Text("−", fontSize = 24.sp, color = if (current > range.first) { Orange } else { Muted })
        }
        Text(value, Modifier.widthIn(min = 100.dp, max = 112.dp), textAlign = TextAlign.Center,
            color = Color.White, fontSize = 14.sp)
        IconButton(onClick = { change(current + step) }, enabled = current < range.last,
            modifier = Modifier.semantics { contentDescription = increase }) {
            Text("+", fontSize = 22.sp, color = if (current < range.last) { Orange } else { Muted })
        }
    }
}
