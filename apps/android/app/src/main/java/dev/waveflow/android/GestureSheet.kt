package dev.waveflow.android

import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 在当前窗口内使用 Material 拖拽与嵌套滚动。下拉和遮罩关闭整层，系统返回优先退回上一步。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GestureSheet(
    label: String, visible: Boolean = true, dismiss: () -> Unit, previous: (() -> Unit)? = null,
    background: Color = Panel, panelWidth: Dp? = null, content: @Composable (hide: () -> Unit) -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismissLabel = stringResource(R.string.dismiss)
    val onHidden by rememberUpdatedState(dismiss)
    val hide: () -> Unit = { scope.launch { sheet.hide() } }
    LaunchedEffect(sheet, visible) {
        if (!visible) {
            if (sheet.isVisible || sheet.isAnimationRunning) {
                sheet.hide()
            }
            return@LaunchedEffect
        }
        snapshotFlow { sheet.hasExpandedState }.first { it }
        launch { sheet.expand() }
        snapshotFlow {
            sheet.isVisible || sheet.targetValue != SheetValue.Hidden || sheet.isAnimationRunning
        }.dropWhile { !it }.first { !it }
        onHidden()
    }
    var progress by remember(visible) { mutableFloatStateOf(0f) }
    val back = animateFloatAsState(progress, tween(if (progress == 0f) { 145 } else { 40 }), label = "sheetBack")
    PanelBack(enabled = visible, progress = {
        if (previous == null) { progress = it }
    }, cancelled = { progress = 0f }, close = previous ?: hide)
    val host = if (visible) { Modifier } else { Modifier.clearAndSetSemantics {} }
    val show by rememberUpdatedState(visible)
    var sheetOffsetHeight by remember { mutableIntStateOf(0) }
    Box(host.fillMaxSize().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            if (show) {
                placeable.place(0, 0)
            }
        }
    }) {
        if (visible) {
            Box(Modifier.fillMaxSize().testTag("sheet-scrim").graphicsLayer {
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = if (sheet.hasExpandedState) {
                    val opacity = if (panelWidth == null) { 0.58f } else { 0.2f }
                    opacity * (1f - back.value) * ((sheetOffsetHeight - sheet.requireOffset()) / 180.dp.toPx()).coerceIn(0f, 1f)
                } else {
                    0f
                }
            }.background(Color.Black).semantics { contentDescription = dismissLabel }
                .clickable(interactionSource = null, indication = null, onClick = hide))
        }
        BottomSheetScaffold(
            scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheet),
            sheetPeekHeight = 0.dp,
            containerColor = Color.Transparent,
            sheetContainerColor = background,
            sheetShape = WaveStyle.sheet,
            sheetDragHandle = { SheetHandle() },
            sheetContent = {
                Column(Modifier.fillMaxWidth().graphicsLayer().testTag("gesture-sheet").semantics {
                    paneTitle = label
                    dismiss { hide(); true }
                }) { content(hide) }
            },
            modifier = Modifier.align(Alignment.BottomCenter).statusBarsPadding().navigationBarsPadding()
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp)
                .then(if (panelWidth == null) { Modifier.fillMaxSize() } else { Modifier.width(panelWidth) })
                .graphicsLayer {
                    val scale = 1f - 0.045f * back.value
                    scaleX = scale
                    scaleY = scale
                    translationY = 36.dp.toPx() * back.value
                }
                .clipToBounds().onSizeChanged { sheetOffsetHeight = it.height },
        ) {}
    }
}

/** 仅底部面板显示下拉手柄。 */
@Composable
private fun SheetHandle() {
    Box(
        Modifier.fillMaxWidth().height(26.dp).padding(top = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(34.dp).height(4.dp).background(Color.White.copy(alpha = 0.22f), CircleShape))
    }
}

/** 使用 Material 弹窗宿主承载外部设置面板，避免嵌在列表项时无法覆盖整屏。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WaveModalSheet(
    label: String,
    dismiss: () -> Unit,
    background: Color = Panel,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheet,
        containerColor = Color.Transparent,
        contentWindowInsets = { WindowInsets.statusBars },
        shape = WaveStyle.sheet,
        dragHandle = null,
        scrimColor = Color.Black.copy(alpha = 0.58f),
        tonalElevation = 0.dp,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 10.dp).padding(bottom = 10.dp)
                .clip(WaveStyle.sheet).background(background)
                .border(1.dp, Color.White.copy(alpha = 0.09f), WaveStyle.sheet)
                .semantics {
                    paneTitle = label
                    dismiss { dismiss(); true }
                },
        ) {
            SheetHandle()
            content()
        }
    }
}
