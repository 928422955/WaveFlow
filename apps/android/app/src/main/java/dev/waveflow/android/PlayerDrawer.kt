package dev.waveflow.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** 横屏抽屉沿物理右边缘进出，遮罩与面板共用位移进度，纵向手势交给内部列表。 */
@Composable
internal fun PlayerDrawer(
    label: String,
    modifier: Modifier,
    dismiss: () -> Unit,
    content: @Composable (hide: () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val onHidden by rememberUpdatedState(dismiss)
    val motion = remember { Animatable(1f) }
    val fling = with(LocalDensity.current) { 650.dp.toPx() }
    var width by remember { mutableIntStateOf(1) }
    var drag by remember { mutableFloatStateOf(Float.NaN) }
    var closing by remember { mutableStateOf(false) }
    val offset = { if (drag.isNaN()) { motion.value } else { drag } }
    val hide: () -> Unit = {
        if (!closing) {
            closing = true
            scope.launch {
                motion.snapTo(offset())
                drag = Float.NaN
                motion.animateTo(1f, tween(145, easing = FastOutLinearInEasing))
                onHidden()
            }
        }
    }
    val swipe = rememberDraggableState { delta ->
        drag = (offset() + delta / width).coerceIn(0f, 1f)
    }
    LaunchedEffect(motion) {
        motion.animateTo(0f, tween(190, easing = LinearOutSlowInEasing))
    }
    PanelBack(enabled = !closing, progress = { drag = it }, cancelled = {
        val start = offset()
        scope.launch {
            motion.snapTo(start)
            drag = Float.NaN
            motion.animateTo(0f, tween(150))
        }
    }, close = hide)
    val dismissLabel = stringResource(R.string.dismiss)
    Box(Modifier.fillMaxSize().clipToBounds()) {
        Box(
            Modifier.fillMaxSize().testTag("sheet-scrim")
                .graphicsLayer { alpha = (1f - offset()) * 0.18f }
                .background(Color.Black).semantics { contentDescription = dismissLabel }
                .clickable(interactionSource = null, indication = null, onClick = hide),
        )
        Box(
            Modifier.align(AbsoluteAlignment.CenterRight).fillMaxHeight()
                .onSizeChanged { width = it.width.coerceAtLeast(1) }
                .graphicsLayer { translationX = size.width * offset() }
                .clip(AbsoluteRoundedCornerShape(topLeft = 20.dp, bottomLeft = 20.dp))
                .background(Panel).testTag("player-drawer")
                .draggable(
                    state = swipe, orientation = Orientation.Horizontal, enabled = !closing,
                    onDragStarted = { motion.stop() },
                    onDragStopped = { velocity ->
                        if (velocity >= fling || (velocity > -fling && offset() >= 0.32f)) {
                            hide()
                        } else {
                            motion.snapTo(offset())
                            drag = Float.NaN
                            motion.animateTo(0f, tween(150, easing = LinearOutSlowInEasing))
                        }
                    },
                )
                .then(modifier).semantics {
                    paneTitle = label
                    dismiss { hide(); true }
                },
        ) {
            content(hide)
        }
    }
}
