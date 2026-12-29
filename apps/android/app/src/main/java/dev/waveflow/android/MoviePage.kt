package dev.waveflow.android

import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 本机和媒体库共用同一阅读顺序，滚动只驱动图层位移和标题交接。 */
@Composable
internal fun MoviePage(
    title: String, summary: String, overview: String, library: String,
    duration: Int, position: Int, finished: Boolean, back: () -> Unit,
    play: () -> Unit, artwork: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    tone: Color = Ink,
    logo: ImageBitmap? = null, hasArt: Boolean = true, busy: Boolean = false, retry: Boolean = false,
    format: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit,
    notice: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    val glassHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 56.dp
    val fadeDistance = with(LocalDensity.current) { 48.dp.toPx() }
    var heroHeight by remember { mutableIntStateOf(Int.MAX_VALUE) }
    var barHeight by remember { mutableIntStateOf(0) }
    val collapsed by remember(scroll) { derivedStateOf { scroll.value >= heroHeight - barHeight } }
    Box(modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tone, Ink))).navigationBarsPadding()) {
        Column(Modifier.fillMaxSize().testTag("movie-detail").frostedTop(glassHeight) {
            1f - (heroHeight - barHeight - scroll.value) / fadeDistance
        }.verticalScroll(scroll).padding(bottom = 32.dp)) {
            val size = if (hasArt) { Modifier.heightIn(max = 420.dp).aspectRatio(1.18f) } else { Modifier.height(218.dp) }
            Box(Modifier.fillMaxWidth().then(size).onSizeChanged { heroHeight = it.height }.clipToBounds().background(Panel)) {
                artwork(Modifier.matchParentSize().posterBounds().graphicsLayer { translationY = scroll.value * 0.24f })
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.46f), 0.32f to Color.Transparent,
                    0.58f to tone.copy(alpha = 0.18f), 0.88f to tone.copy(alpha = 0.86f), 1f to tone,
                )))
                val heading = Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp, vertical = 10.dp)
                Crossfade(logo, modifier = heading, label = "film-wordmark") { wordmark ->
                    if (wordmark != null) {
                        Image(wordmark, title, Modifier.fillMaxWidth(0.84f).heightIn(max = 96.dp).testTag("movie-logo"),
                            alignment = Alignment.BottomStart, contentScale = ContentScale.Fit)
                    } else {
                        Text(title, color = Color.White, fontSize = 34.sp, lineHeight = 39.sp, fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.8).sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (summary.isNotBlank()) {
                    Text(summary, color = Color.White.copy(alpha = 0.87f), fontSize = 14.sp, lineHeight = 20.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val time = if (duration > 0) { movieTime(duration) } else { "" }
                val origin = listOf(time, library).filter { it.isNotBlank() }.joinToString("   ·   ")
                if (origin.isNotBlank()) {
                    Text(origin, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                format()
                if (!finished && position in 1 until duration) {
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(progress = { position.toFloat() / duration },
                            modifier = Modifier.weight(1f).height(4.dp), color = Orange,
                            trackColor = Color.White.copy(alpha = 0.16f), drawStopIndicator = {})
                        Text(stringResource(R.string.movie_remaining, movieTime(duration - position)), color = Muted, fontSize = 13.sp)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val label = when {
                        retry -> R.string.retry
                        finished -> R.string.replay
                        position > 0 -> R.string.resume
                        else -> R.string.play
                    }
                    Button(onClick = play, enabled = !busy, modifier = Modifier.weight(1f).height(50.dp).testTag("movie-play"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Ink),
                        contentPadding = PaddingValues(horizontal = 10.dp)) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(19.dp), color = Muted, strokeWidth = 2.dp)
                        } else {
                            if (!retry) {
                                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(18.dp))
                            }
                            Text(stringResource(label), Modifier.padding(start = 8.dp), fontWeight = FontWeight.Bold,
                                fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    actions()
                }
                notice()
                if (overview.isNotBlank()) {
                    MovieSynopsis(overview)
                }
            }
            content()
        }
        Box(Modifier.fillMaxWidth().onSizeChanged { barHeight = it.height }) {
            AnimatedVisibility(collapsed, enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp),
                    contentAlignment = Alignment.Center) {
                    Text(title, Modifier.padding(horizontal = 64.dp).testTag("movie-bar"), color = Color.White,
                        fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(Modifier.statusBarsPadding().padding(horizontal = 10.dp, vertical = 4.dp)) {
                RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            }
        }
    }
}

/** 仅长简介可展开，整段都可点击，保留当前滚动位置。 */
@Composable
private fun MovieSynopsis(overview: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var overflow by remember(overview) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).animateContentSize()
        .clickable(enabled = overflow || expanded) { expanded = !expanded }) {
        Text(overview, color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp, lineHeight = 23.sp,
            maxLines = if (expanded) { Int.MAX_VALUE } else { 3 }, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) { overflow = it.hasVisualOverflow } })
        if (overflow || expanded) {
            Text(stringResource(if (expanded) { R.string.series_intro_less } else { R.string.series_intro_more }),
                Modifier.padding(vertical = 5.dp).testTag("movie-synopsis-toggle"), color = Orange, fontSize = 14.sp)
        }
    }
}

/** 电影按小时与分钟展示，短片与剩余时长沿用分钟单位。 */
@Composable
private fun movieTime(seconds: Int): String {
    val minutes = (seconds + 59) / 60
    if (minutes < 60) {
        return stringResource(R.string.series_minutes, minutes)
    }
    return stringResource(R.string.movie_hours, minutes / 60, minutes % 60)
}

/** 次要操作与主播放按钮等高，禁用时保留原有位置。 */
@Composable
internal fun MovieAction(@DrawableRes icon: Int, @StringRes label: Int, enabled: Boolean = true, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(50.dp).background(Panel, CircleShape)) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(23.dp), if (enabled) { Color.White } else { Muted })
    }
}

/** 收藏反馈只在按钮内过渡，不改变操作行宽度。 */
@Composable
internal fun MovieFavorite(liked: Boolean, enabled: Boolean = true, click: () -> Unit) {
    AnimatedContent(liked, label = "movie-favorite") { saved ->
        MovieAction(if (saved) { R.drawable.ic_starred } else { R.drawable.ic_heart },
            if (saved) { R.string.unfavorite } else { R.string.favorite }, enabled = enabled, click = click)
    }
}

/** 只列出确实可用的文件和轨道信息，不展示内部路径或空字段。 */
@Composable
internal fun MovieFacts(bytes: Long?, fields: List<Pair<Int, String>>, extra: @Composable () -> Unit = {}) {
    val rows = fields.filter { it.second.isNotBlank() }.toMutableList()
    if (bytes != null && bytes > 0) {
        rows.add(R.string.file_size to Formatter.formatFileSize(LocalContext.current, bytes))
    }
    if (rows.isEmpty()) {
        return
    }
    Text(stringResource(R.string.media_info), Modifier.padding(start = 20.dp, top = 24.dp, bottom = 12.dp),
        color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).background(Panel, RoundedCornerShape(18.dp))
        .padding(horizontal = 16.dp, vertical = 14.dp).testTag("movie-facts"),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((label, value) in rows) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(label), color = Muted, fontSize = 13.sp)
                Text(value, color = Color.White, fontSize = 15.sp, lineHeight = 22.sp)
            }
        }
        extra()
    }
}
