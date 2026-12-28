package dev.waveflow.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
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
    background: Color = Ink, content: @Composable () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismissLabel = stringResource(R.string.dismiss)
    val onHidden by rememberUpdatedState(dismiss)
    val hide: () -> Unit = { scope.launch { sheet.hide() } }
    LaunchedEffect(sheet, visible) {
        if (!visible) {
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
    val host = if (visible) {
        Modifier
    } else {
        Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
            measurable.measure(constraints)
            layout(0, 0) {}
        }
    }
    BottomSheetScaffold(
        scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheet),
        sheetPeekHeight = 0.dp,
        containerColor = Color.Transparent,
        sheetContainerColor = background,
        sheetContent = {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().testTag("gesture-sheet").semantics {
                paneTitle = label
                dismiss { hide(); true }
            }) { content() }
        },
        modifier = host.fillMaxSize().statusBarsPadding(),
    ) {
        if (!visible) {
            return@BottomSheetScaffold
        }
        Box(Modifier.fillMaxSize().testTag("sheet-scrim").drawBehind {
            if (sheet.hasExpandedState) {
                val visible = (size.height - sheet.requireOffset()).coerceAtLeast(0f)
                drawRect(Color.Black, alpha = 0.55f * (visible / 180.dp.toPx()).coerceAtMost(1f))
            }
        }.semantics { contentDescription = dismissLabel }
            .clickable(interactionSource = null, indication = null, onClick = hide))
    }
}
