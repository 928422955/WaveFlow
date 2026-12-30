package dev.waveflow.android

import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.border
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
    tone: State<Color>? = null,
    entered: Boolean = true,
    rating: Double? = null,
    logo: TitleLogo = TitleLogo.Absent, hasArt: Boolean = true, busy: Boolean = false, retry: Boolean = false,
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
    Box(modifier.fillMaxSize().background(Ink).navigationBarsPadding()) {
        Column(Modifier.fillMaxSize().testTag("movie-detail").frostedTop(glassHeight) {
            1f - (heroHeight - barHeight - scroll.value) / fadeDistance
        }.verticalScroll(scroll).drawBehind {
            val start = heroHeight.toFloat()
            if (start < size.height) {
                drawRect(Brush.verticalGradient(listOf(tone?.value ?: Ink, Ink), startY = start,
                    endY = minOf(size.height, start + 460.dp.toPx())))
            }
        }.padding(bottom = 32.dp)) {
            val size = if (hasArt) { Modifier.heroFrame(detail = true) } else { Modifier.height(218.dp) }
            Box(Modifier.fillMaxWidth().then(size).onSizeChanged { heroHeight = it.height }.clipToBounds().background(Panel)) {
                artwork(Modifier.matchParentSize().posterBounds().graphicsLayer { translationY = scroll.value * 0.24f })
                Box(Modifier.matchParentSize().drawBehind {
                    val tint = tone?.value ?: Ink
                    drawRect(Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.46f), 0.32f to Color.Transparent,
                        0.52f to tint.copy(alpha = 0.16f), 0.82f to tint.copy(alpha = 0.76f), 1f to tint,
                    ))
                })
                val heading = Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp, vertical = 10.dp)
                TitleHeading(title, logo, "movie-logo", heading)
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) metadata@{
                TitleMetadata(summary, if (duration > 0) { movieTime(duration) } else { "" }, library, rating)
                if (!entered) {
                    return@metadata
                }
                format()
                if (!finished && position in 1 until duration) {
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(progress = { position.toFloat() / duration },
                            modifier = Modifier.weight(1f).height(4.dp), color = Orange,
                            trackColor = Color.White.copy(alpha = 0.16f), drawStopIndicator = {})
                        Text(stringResource(R.string.movie_remaining, movieTime(duration - position)), color = Muted, fontSize = 12.sp)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val label = when {
                        retry -> R.string.retry
                        finished -> R.string.replay
                        position > 0 -> R.string.resume
                        else -> R.string.play
                    }
                    Button(onClick = play, enabled = !busy, modifier = Modifier.weight(1f).height(48.dp).testTag("movie-play"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Ink),
                        contentPadding = PaddingValues(horizontal = 10.dp)) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(19.dp), color = Muted, strokeWidth = 2.dp)
                        } else {
                            if (!retry) {
                                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(18.dp))
                            }
                            Text(stringResource(label), Modifier.padding(start = 8.dp), fontWeight = FontWeight.Bold,
                                fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    actions()
                }
                notice()
                if (overview.isNotBlank()) {
                    SheetDivider()
                    MovieSynopsis(overview)
                }
            }
            if (entered) {
                content()
            }
        }
        Box(Modifier.fillMaxWidth().onSizeChanged { barHeight = it.height }) {
            AnimatedVisibility(collapsed, enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp),
                    contentAlignment = Alignment.Center) {
                    Text(title, Modifier.padding(horizontal = 64.dp).testTag("movie-bar"), color = Color.White,
                        fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        Text(overview, color = Color.White.copy(alpha = 0.82f), fontSize = 14.sp, lineHeight = 22.sp,
            maxLines = if (expanded) { Int.MAX_VALUE } else { 3 }, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) { overflow = it.hasVisualOverflow } })
        if (overflow || expanded) {
            Text(stringResource(if (expanded) { R.string.series_intro_less } else { R.string.series_intro_more }),
                Modifier.padding(vertical = 5.dp).testTag("movie-synopsis-toggle"), color = Orange, fontSize = 12.sp)
        }
    }
}

/** 电影按小时与分钟展示，短片与剩余时长沿用分钟单位。 */
@Composable
internal fun movieTime(seconds: Int): String {
    val minutes = (seconds + 59) / 60
    if (minutes < 60) {
        return stringResource(R.string.series_minutes, minutes)
    }
    return stringResource(R.string.movie_hours, minutes / 60, minutes % 60)
}

/** 次要操作与主播放按钮等高，禁用时保留原有位置。 */
@Composable
internal fun MovieAction(@DrawableRes icon: Int, @StringRes label: Int, enabled: Boolean = true, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(48.dp).background(Color.White.copy(alpha = 0.08f), CircleShape)
        .border(1.dp, Color.White.copy(alpha = 0.08f), CircleShape)) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(21.dp), when {
            !enabled -> Muted
            icon == R.drawable.ic_starred -> Orange
            else -> Color.White
        })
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
internal fun MovieFacts(
    bytes: Long?, fields: List<Pair<Int, String>>,
    checkSize: (() -> Unit)? = null, checking: Boolean = false,
) {
    val rows = fields.filter { it.second.isNotBlank() }.toMutableList()
    if (bytes != null && bytes > 0) {
        rows.add(R.string.file_size to Formatter.formatFileSize(LocalContext.current, bytes))
    }
    if (rows.isEmpty() && checkSize == null) {
        return
    }
    val title = stringResource(R.string.media_info)
    val preview = listOf(R.string.resolution, R.string.video_codec, R.string.dynamic_range,
        R.string.file_format, R.string.frame_rate, R.string.video_format).mapNotNull { label ->
        rows.firstOrNull { it.first == label && it.second.length <= 18 }
    }.take(3)
    var expanded by rememberSaveable { mutableStateOf(false) }
    HorizontalDivider(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), color = PanelLine)
    Column(Modifier.fillMaxWidth().testTag("movie-facts").clickable { expanded = true }.padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            rows.firstOrNull { it.first == R.string.file_size }?.let { (_, value) ->
                Text(value, color = Muted, fontSize = 12.sp)
            }
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
        }
        if (preview.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((index, field) in preview.withIndex()) {
                    if (index > 0) {
                        VerticalDivider(Modifier.height(26.dp), color = PanelLine)
                    }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(field.second, color = Color.White, fontSize = 13.sp, lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(field.first), color = Muted, fontSize = 11.sp, lineHeight = 17.sp)
                    }
                }
            }
        }
    }
    if (expanded) {
        WaveModalSheet(title, dismiss = { expanded = false }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp)) {
                MediaFacts(rows, compact = true, checkSize = checkSize, checking = checking)
            }
        }
    }
}
