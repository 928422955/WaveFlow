package dev.waveflow.android

import android.os.Build
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

internal class ShelfScroll(val inset: Dp, distance: Float) {
    var viewport by mutableStateOf<ScrollableState?>(null)
        private set
    val fraction by derivedStateOf {
        val offset = when (val state = viewport) {
            is LazyListState -> if (state.firstVisibleItemIndex == 0) { state.firstVisibleItemScrollOffset } else { Int.MAX_VALUE }
            is LazyGridState -> if (state.firstVisibleItemIndex == 0) { state.firstVisibleItemScrollOffset } else { Int.MAX_VALUE }
            else -> 0
        }
        (offset / distance).coerceIn(0f, 1f)
    }

    /** 绑定当前列表的实际位置，筛选切换或空页移除列表时解除绑定。 */
    @Composable
    fun Track(state: ScrollableState) {
        DisposableEffect(state, this@ShelfScroll) {
            viewport = state
            onDispose {
                if (viewport === state) {
                    viewport = null
                }
            }
        }
    }

    /** 只响应当前栏目的再次点击，滚动途中允许手势接管。 */
    suspend fun toTop() {
        when (val state = viewport) {
            is LazyListState -> state.animateScrollToItem(0)
            is LazyGridState -> state.animateScrollToItem(0)
        }
    }
}

/** 只模糊标题背后的窄条，按半分辨率采样。旧系统使用高不透明度底色。 */
@Composable
internal fun Modifier.frostedTop(height: Dp, reveal: () -> Float): Modifier {
    val scene = rememberGraphicsLayer()
    val strip = rememberGraphicsLayer()
    return drawWithCache {
        val edge = height.toPx().coerceAtMost(size.height)
        val factor = if (size.width > 1080) { 3f } else { 2f }
        val sample = IntSize((size.width / factor).toInt(), ((edge + 16.dp.toPx()) / factor).toInt())
        val blur = Build.VERSION.SDK_INT >= 31 && sample.width > 0 && sample.height > 0
        if (blur) {
            val radius = 12.dp.toPx() / factor
            strip.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
        }
        onDrawWithContent {
            val progress = reveal().coerceIn(0f, 1f)
            if (progress == 0f) {
                drawContent()
                return@onDrawWithContent
            }
            if (blur) {
                scene.record { this@onDrawWithContent.drawContent() }
                drawLayer(scene)
            } else {
                drawContent()
            }
            clipRect(bottom = edge) {
                if (blur) {
                    strip.record(size = sample) {
                        scale(1f / factor, pivot = Offset.Zero) { drawLayer(scene) }
                    }
                    strip.alpha = progress
                    scale(factor, pivot = Offset.Zero) { drawLayer(strip) }
                }
                drawRect(Ink, alpha = progress * if (blur) { 0.64f } else { 0.96f })
                drawLine(Color.White, Offset(0f, edge - 0.5f), Offset(size.width, edge - 0.5f), alpha = 0.12f * progress)
            }
        }
    }
}

/** 标题收束为固定工具栏，分类随内容滑出。只移动上层，不反复改变列表的内容边距。 */
@Composable
internal fun ShelfFrame(
    title: Int, actions: @Composable RowScope.() -> Unit,
    filters: (@Composable () -> Unit)? = null, content: @Composable (ShelfScroll) -> Unit,
) {
    val density = LocalDensity.current
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val chips = if (filters == null) { 0.dp } else { 50.dp + 20.dp * (density.fontScale - 1f).coerceAtLeast(0f) }
    val compact = status + 52.dp
    val brand = title == R.string.brand_name && filters == null
    val travel = if (brand) { 8.dp } else { 40.dp }
    val distance = with(density) { if (brand) { 112.dp.toPx() } else { (travel + chips).toPx() } }
    val scroll = remember(compact, distance, chips, travel) { ShelfScroll(compact + travel + chips, distance) }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().frostedTop(compact) { scroll.fraction }) {
            content(scroll)
        }
        val drag = scroll.viewport?.let { state ->
            Modifier.scrollable(state, Orientation.Vertical, reverseDirection = true)
        } ?: Modifier
        Column(Modifier.fillMaxWidth().padding(top = status).graphicsLayer {
            translationY = travel.toPx() * (1f - scroll.fraction)
        }.then(drag)) {
            Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 20.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0.5f)
                    scaleX = 1f - (if (brand) { 0.12f } else { 0.3f }) * scroll.fraction
                    scaleY = scaleX
                }.testTag("shelf-title"), verticalAlignment = Alignment.CenterVertically) {
                    if (brand) {
                        Icon(painterResource(R.drawable.wave_mark), null, Modifier.padding(end = 5.dp).size(23.dp), Orange)
                    }
                    Text(stringResource(title), color = Color.White, fontSize = if (brand) { 20.sp } else { 26.sp }, letterSpacing = (-0.8).sp,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                actions()
            }
            if (filters != null) {
                Box(
                    Modifier.fillMaxWidth().clipToBounds().layout { measurable, constraints ->
                        val strip = measurable.measure(constraints)
                        val visible = (strip.height * (1f - scroll.fraction)).roundToInt()
                        layout(strip.width, visible) {
                            if (visible > 0) {
                                strip.placeRelativeWithLayer(0, visible - strip.height) {
                                    alpha = 1f - scroll.fraction
                                }
                            }
                        }
                    }.height(chips),
                    contentAlignment = Alignment.CenterStart,
                ) { filters() }
            }
        }
    }
}
