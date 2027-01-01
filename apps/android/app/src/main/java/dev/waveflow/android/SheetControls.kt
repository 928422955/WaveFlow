package dev.waveflow.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

internal data class SheetSegment(val label: String, val icon: Int? = null)

internal data class SheetTab(val label: String, val tag: String, val icon: Int? = null)

/** 播放器页签只移动底部指示线，文字和触控区始终等宽，切页不改动外层高度。 */
@Composable
internal fun PlayerTabs(
    options: List<SheetTab>,
    selected: Int,
    modifier: Modifier,
    scrollable: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    if (scrollable) {
        ScrollablePlayerTabs(options, selected, modifier, onSelect)
        return
    }
    val vibration = LocalHapticFeedback.current
    val position by animateFloatAsState(selected.toFloat(), tween(160), label = "playerTab")
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) { -1 } else { 1 }
    Box(modifier.height(48.dp)) {
        Row(Modifier.fillMaxSize().selectableGroup()) {
            options.forEachIndexed { index, option ->
                val active = selected == index
                Box(
                    Modifier.weight(1f).fillMaxHeight().testTag(option.tag)
                        .selectable(active, role = Role.Tab) {
                            if (!active) {
                                vibration.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(index)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        option.label, color = if (active) { Orange } else { Muted },
                        fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (active) { FontWeight.SemiBold } else { FontWeight.Medium },
                    )
                }
            }
        }
        Box(
            Modifier.align(Alignment.BottomStart).fillMaxWidth(1f / options.size)
                .graphicsLayer { translationX = size.width * position * direction },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.width(20.dp).height(2.dp).background(Orange, RoundedCornerShape(1.dp)))
        }
    }
}

/** 窄屏或大字号下按文字宽度排布，选中页签自动滚入可见区。 */
@Composable
private fun ScrollablePlayerTabs(
    options: List<SheetTab>,
    selected: Int,
    modifier: Modifier,
    onSelect: (Int) -> Unit,
) {
    val vibration = LocalHapticFeedback.current
    val state = rememberLazyListState(initialFirstVisibleItemIndex = selected.coerceAtLeast(0))
    LaunchedEffect(selected) {
        val layout = state.layoutInfo
        val tab = layout.visibleItemsInfo.firstOrNull { it.index == selected }
        if (selected in options.indices &&
            (tab == null || tab.offset < 0 || tab.offset + tab.size > layout.viewportEndOffset)) {
            state.animateScrollToItem(selected)
        }
    }
    Box(modifier.height(48.dp)) {
        LazyRow(Modifier.fillMaxSize().testTag("player-tabs-scroll"), state = state) {
            itemsIndexed(options) { index, option ->
                val active = index == selected
                Box(
                    Modifier.fillMaxHeight().widthIn(min = 48.dp).testTag(option.tag)
                        .selectable(active, role = Role.Tab) {
                            if (!active) {
                                vibration.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(index)
                            }
                        }.padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        option.label, color = if (active) { Orange } else { Muted },
                        fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1,
                        fontWeight = if (active) { FontWeight.SemiBold } else { FontWeight.Medium },
                    )
                    if (active) {
                        Box(
                            Modifier.align(Alignment.BottomCenter).width(20.dp).height(2.dp)
                                .background(Orange, RoundedCornerShape(1.dp)),
                        )
                    }
                }
            }
        }
    }
}

/** 播放器和选集面板的 Material 开关使用品牌配色。 */
@Composable
internal fun waveSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Ink,
    checkedTrackColor = Orange,
    checkedBorderColor = Orange,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = Color.White.copy(alpha = 0.16f),
    uncheckedBorderColor = Color.Transparent,
)

/** 面板标题只保留图标、标题和可选说明，避免重复放置关闭按钮。 */
@Composable
internal fun SheetHeader(
    icon: Int,
    title: Int,
    modifier: Modifier = Modifier,
    subtitle: Int? = null,
) {
    Row(
        modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(13.dp))
                .background(Orange.copy(alpha = 0.14f))
                .border(1.dp, Orange.copy(alpha = 0.22f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, Modifier.size(21.dp), Orange)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(title), color = Color.White, fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    stringResource(subtitle), color = Muted, fontSize = 13.sp,
                    lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 分段选项使用滑动选中块和轻触感，保留调用方的选中语义与测试标签。 */
@Composable
internal fun SheetSegmented(
    options: List<SheetSegment>,
    selected: Int,
    modifier: Modifier = Modifier,
    role: Role = Role.RadioButton,
    height: Dp = 54.dp,
    subtle: Boolean = false,
    tag: ((Int) -> String)? = null,
    onSelect: (Int) -> Unit,
) {
    if (options.isEmpty()) {
        return
    }
    val vibration = LocalHapticFeedback.current
    val density = LocalDensity.current
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier.fillMaxWidth().height(height).clip(shape)
            .background(PanelQuiet)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .padding(4.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val segmentWidth = maxWidth / options.size
            val target = with(density) { segmentWidth.toPx() } * selected.coerceIn(0, options.lastIndex)
            val offset by animateFloatAsState(target, tween(220, easing = FastOutSlowInEasing), label = "segment")
            Box(
                Modifier.offset { IntOffset(offset.roundToInt(), 0) }
                    .width(segmentWidth).fillMaxHeight().clip(RoundedCornerShape(14.dp))
                    .background(if (subtle) { Orange.copy(alpha = 0.13f) } else { Orange }),
            )
            Row(Modifier.fillMaxSize().selectableGroup()) {
                options.forEachIndexed { index, option ->
                    val active = index == selected
                    val selectedColor = if (subtle) { Orange } else { Ink }
                    val color by animateColorAsState(if (active) { selectedColor } else { Color.White }, label = "segmentText")
                    val item = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(14.dp))
                        .then(if (tag != null) { Modifier.testTag(tag(index)) } else { Modifier })
                        .selectable(active, role = role) {
                            vibration.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(index)
                        }
                    Row(
                        item, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (option.icon != null) {
                            Icon(painterResource(option.icon), null, Modifier.size(18.dp), color)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            option.label, color = color, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 横向胶囊标签用于位数不固定的面板入口，避免文字按钮把工具区排成普通菜单。 */
@Composable
internal fun SheetTabRow(
    options: List<SheetTab>,
    selected: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    val vibration = LocalHapticFeedback.current
    val state = rememberLazyListState(initialFirstVisibleItemIndex = selected.coerceAtLeast(0))
    LaunchedEffect(selected) {
        val layout = state.layoutInfo
        val tab = layout.visibleItemsInfo.firstOrNull { it.index == selected }
        if (selected in options.indices && (tab == null || tab.offset < 0 || tab.offset + tab.size > layout.viewportEndOffset)) {
            state.animateScrollToItem(selected)
        }
    }
    LazyRow(
        modifier, state = state, horizontalArrangement = Arrangement.spacedBy(5.dp),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
    ) {
        itemsIndexed(options) { index, option ->
            val active = index == selected
            val color by animateColorAsState(if (active) Orange else Muted, label = "tabColor")
            val background by animateColorAsState(
                if (active) Orange.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.045f),
                label = "tabBackground",
            )
            Row(
                Modifier.height(40.dp).clip(CircleShape).background(background)
                    .then(if (active) { Modifier.border(1.dp, Orange.copy(alpha = 0.28f), CircleShape) } else { Modifier })
                    .testTag(option.tag)
                    .selectable(active, enabled = enabled, role = Role.Tab) {
                        vibration.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(index)
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (option.icon != null) {
                    Icon(painterResource(option.icon), null, Modifier.size(15.dp), color)
                }
                Text(
                    option.label, color = color, fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1,
                )
            }
        }
    }
}

/** 播放器和面板内的图标按钮统一触控尺寸、圆形底板和禁用透明度。 */
@Composable
internal fun LocalIconButton(
    icon: Int,
    label: Int,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
    tint: Color = Color.White,
    enabled: Boolean = true,
    background: Boolean = true,
    click: () -> Unit,
) {
    IconButton(onClick = click, enabled = enabled, modifier = modifier.size(48.dp)) {
        Box(
            Modifier.size(40.dp).clip(CircleShape)
                .then(
                    if (background) {
                        Modifier.background(Color.Black.copy(alpha = 0.28f))
                            .border(1.dp, Color.White.copy(alpha = 0.09f), CircleShape)
                    } else {
                        Modifier
                    },
                )
                .graphicsLayer { alpha = if (enabled) { 1f } else { 0.36f } },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), stringResource(label), Modifier.size(21.dp).then(iconModifier), tint)
        }
    }
}

/** 播放面板内以细线分隔操作区，列表分隔线缩进到正文起点。 */
@Composable
internal fun SheetDivider(inset: Boolean = false) {
    val modifier = if (inset) { Modifier.padding(horizontal = 12.dp) } else { Modifier }
    HorizontalDivider(modifier, color = Color.White.copy(alpha = if (inset) { 0.10f } else { 0.15f }))
}
