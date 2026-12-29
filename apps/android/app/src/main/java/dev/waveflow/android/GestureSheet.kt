package dev.waveflow.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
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
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 在当前窗口内使用 Material 拖拽与嵌套滚动。下拉和遮罩关闭整层，系统返回优先退回上一步。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GestureSheet(
    label: String, visible: Boolean = true, dismiss: () -> Unit, previous: (() -> Unit)? = null,
    background: Color = Ink, dock: Modifier? = null, content: @Composable (hide: () -> Unit) -> Unit,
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
    BackHandler(enabled = visible, onBack = previous ?: hide)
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
                    val opacity = if (dock == null) { 0.52f } else { 0.2f }
                    opacity * ((sheetOffsetHeight - sheet.requireOffset()) / 180.dp.toPx()).coerceIn(0f, 1f)
                } else {
                    0f
                }
            }.background(Color.Black).semantics { contentDescription = dismissLabel }
                .clickable(interactionSource = null, indication = null, onClick = hide))
        }
        val area = if (dock == null) {
            Modifier.fillMaxSize().statusBarsPadding()
        } else {
            Modifier.align(Alignment.BottomEnd).then(dock).fillMaxHeight()
        }
        BottomSheetScaffold(
            scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheet),
            sheetPeekHeight = 0.dp,
            containerColor = Color.Transparent,
            sheetContainerColor = background,
            sheetShape = if (dock == null) { BottomSheetDefaults.ExpandedShape } else { RoundedCornerShape(22.dp) },
            sheetDragHandle = {
                if (dock == null) {
                    BottomSheetDefaults.DragHandle()
                } else {
                    Box(Modifier.height(20.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.width(30.dp).height(3.dp).background(Muted, RoundedCornerShape(2.dp)))
                    }
                }
            },
            sheetContent = {
                val insets = if (dock == null) { Modifier.navigationBarsPadding() } else { Modifier }
                Column(Modifier.fillMaxWidth().graphicsLayer().then(insets).testTag("gesture-sheet").semantics {
                    paneTitle = label
                    dismiss { hide(); true }
                }) { content(hide) }
            },
            modifier = area.onSizeChanged { sheetOffsetHeight = it.height },
        ) {}
    }
}
