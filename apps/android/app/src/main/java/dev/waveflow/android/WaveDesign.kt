package dev.waveflow.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Ink = Color(0xFF101115)
internal val Panel = Color(0xFF1B1C21)
internal val PanelQuiet = Color(0xFF141519)
internal val PanelLine = Color(0xFF34353C)
internal val Muted = Color(0xFFA3A4AB)
internal val Orange = Color(0xFFFFAE69)

internal object WaveStyle {
    val colors = darkColorScheme(
        primary = Orange, onPrimary = Ink, surface = Panel, background = Ink,
        onSurface = Color.White, onSurfaceVariant = Muted,
        inverseSurface = Color(0xFF302F36), inverseOnSurface = Color.White, inversePrimary = Orange,
    )
    val gutter = 20.dp
    val settingRowHeight = 55.dp
    val bottomSpace = 94.dp
    val poster = RoundedCornerShape(11.dp)
    val group = RoundedCornerShape(18.dp)
    val sheet = RoundedCornerShape(26.dp)
    val section = 17.sp
    val body = 14.sp
    val note = 12.sp
    val heroShade = Brush.verticalGradient(
        0f to Color(0x730D0A09), 0.28f to Color.Transparent,
        0.41f to Ink.copy(alpha = 0.13f), 0.72f to Ink.copy(alpha = 0.72f), 1f to Ink,
    )
    val titleShade = Brush.horizontalGradient(0f to Color(0x52100C0B), 0.78f to Color.Transparent)
    val tileShade = Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.55f))
}

/** 设置开关仅绘制状态，点击和读屏语义由外层整行承接。 */
@Composable
internal fun SettingSwitchIndicator(checked: Boolean) {
    val track by animateColorAsState(
        if (checked) { Orange } else { Color.White.copy(alpha = 0.19f) },
        tween(160), label = "setting-track",
    )
    val slide = animateDpAsState(if (checked) { 15.dp } else { 0.dp }, tween(200), label = "setting-thumb")
    Box(Modifier.size(38.dp, 23.dp).background(track, CircleShape).padding(3.dp)) {
        Box(Modifier.offset { IntOffset(slide.value.roundToPx(), 0) }.size(17.dp).background(Color.White, CircleShape))
    }
}

/** 按窗口短边限制横屏高度；竖屏给海报主体留出约半屏，避免平板出现巨幅封面。 */
@Composable
internal fun Modifier.heroFrame(detail: Boolean = false): Modifier {
    val window = LocalWindowInfo.current.containerSize
    val height = with(LocalDensity.current) { window.height.toDp() }
    val target = when {
        window.width > window.height -> (height * 0.86f).coerceIn(260.dp, 460.dp)
        detail -> (height * 0.39f).coerceIn(286.dp, 412.dp)
        else -> (height * 0.48f).coerceIn(370.dp, 502.dp)
    }
    return fillMaxWidth().height(target)
}

/** 仅在同一设置组的相邻操作间绘制一条细线。 */
@Composable
internal fun SettingRule() {
    HorizontalDivider(Modifier.padding(start = 52.dp, end = 16.dp), thickness = 0.5.dp, color = PanelLine)
}

/** 悬浮导航只移动选中底色，标签保留独立的点击语义和足够的触摸范围。 */
@Composable
internal fun ShelfDock(tab: Tab, running: Boolean, modifier: Modifier, select: (Tab) -> Unit) {
    val stacked = LocalDensity.current.fontScale > 1.18f
    BoxWithConstraints(
        modifier.padding(vertical = 12.dp).widthIn(max = 480.dp)
            .fillMaxWidth(if (stacked) { 0.9f } else { 0.78f }).height(if (stacked) { 72.dp } else { 58.dp })
            .background(Brush.verticalGradient(listOf(Color(0xF32C2D33), Color(0xF6191A1F))), CircleShape)
            .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape).padding(5.dp),
    ) {
        val width = maxWidth / Tab.entries.size
        val slide = animateDpAsState(width * tab.ordinal, tween(225), label = "navigation-indicator")
        Box(Modifier.offset { IntOffset(slide.value.roundToPx(), 0) }.width(width)
            .fillMaxHeight().background(Color.White.copy(alpha = 0.075f), CircleShape))
        Row(Modifier.fillMaxSize().selectableGroup()) {
            for (target in Tab.entries) {
                val selected = target == tab
                val tint by animateColorAsState(if (selected) { Orange } else { Muted }, label = "navigation-tint")
                val vertical = stacked || width < 86.dp
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
                        .selectable(selected, role = Role.Tab) { select(target) },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.padding(bottom = if (vertical) { 21.dp } else { 0.dp })) {
                            Icon(painterResource(target.icon), null, Modifier.size(if (vertical) { 18.dp } else { 20.dp }), tint)
                            if (target == Tab.PROFILE && running) {
                                Box(Modifier.align(Alignment.TopEnd).size(6.dp).background(Orange, CircleShape))
                            }
                        }
                        if (!vertical) {
                            Text(stringResource(target.label), color = tint, fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (vertical) {
                        Text(stringResource(target.label), Modifier.padding(top = 20.dp), color = tint,
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
