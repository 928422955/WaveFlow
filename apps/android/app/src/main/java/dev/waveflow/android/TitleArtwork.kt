package dev.waveflow.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.waveflow_mobile.LibraryEntry

private const val TITLE_WAIT_FALLBACK_MS = 2500L
private const val TITLE_LOAD_FALLBACK_MS = 2000L

/** 标题区域三态：加载中保持占位，确认有字标才显示图片，确认无字标才回退片名。 */
internal sealed interface TitleLogo {
    data object Loading : TitleLogo
    data object Absent : TitleLogo
    data class Ready(val image: ImageBitmap) : TitleLogo
}

/** 字标与剧照分开缓存，换账号、作品或图片版本后不沿用上一个标题。 */
@Composable
internal fun titleArtwork(
    source: MediaSource,
    entry: LibraryEntry?,
    tag: String?,
    feed: ServerFeed? = null,
    resolved: Boolean = false,
    wait: Boolean = false,
): TitleLogo {
    if (entry == null) {
        return if (wait) { TitleLogo.Loading } else { TitleLogo.Absent }
    }
    if (source.offline) {
        return TitleLogo.Absent
    }
    val owner = if (feed == null) { source.artworkOwner } else { feed.owner }
    val account = if (feed == null) { source.activeServer?.id } else { feed.server?.id }
    return key(owner, entry.key, tag, resolved, wait) {
        val initial = if (owner == null) {
            TitleLogo.Loading
        } else {
            when (val peek = source.titlePeek(owner, account, entry)) {
                TitlePeek.Loading -> TitleLogo.Loading
                TitlePeek.Absent -> TitleLogo.Absent
                is TitlePeek.Ready -> TitleLogo.Ready(peek.bitmap.asImageBitmap())
            }
        }
        val state by produceState<TitleLogo>(initial, owner, entry.key, tag, resolved, wait) {
            if (initial != TitleLogo.Loading) {
                return@produceState
            }
            if (wait) {
                delay(TITLE_WAIT_FALLBACK_MS)
                value = TitleLogo.Absent
                return@produceState
            }
            if (owner == null) {
                delay(TITLE_LOAD_FALLBACK_MS)
                value = TitleLogo.Absent
                return@produceState
            }
            if (resolved && tag == null) {
                value = TitleLogo.Absent
                return@produceState
            }
            val bitmap = withTimeoutOrNull(TITLE_LOAD_FALLBACK_MS) {
                source.titleImage(entry, tag, feed)
            }
            value = bitmap?.let { TitleLogo.Ready(it.asImageBitmap()) } ?: TitleLogo.Absent
        }
        state
    }
}

/** 保留字标的透明背景、原色和宽高比；纯文字与图片共用左下锚点。 */
@Composable
internal fun TitleHeading(title: String, logo: TitleLogo, tag: String, modifier: Modifier, featured: Boolean = false) {
    Box(modifier, contentAlignment = Alignment.BottomStart) {
        when (logo) {
            TitleLogo.Loading, TitleLogo.Absent -> Text(title, color = Color.White, fontSize = if (featured) { 27.sp } else { 29.sp }, lineHeight = 34.sp,
                fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            is TitleLogo.Ready -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(22.dp, 1.dp).background(Color.White.copy(alpha = 0.6f)))
                    Text(title, color = Color(0xFFFFEFDF), fontSize = 12.sp, letterSpacing = 1.2.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Image(logo.image, null, Modifier.fillMaxWidth(0.61f)
                    .heightIn(max = if (featured) { 72.dp } else { 84.dp }).testTag(tag),
                    alignment = Alignment.BottomStart, contentScale = ContentScale.Fit)
            }
        }
    }
}

/** 年份和地区先于类型，分隔符只出现在有内容的片段之间。 */
internal fun LibraryEntry.titleSummary(countries: List<String> = emptyList(), classification: String = ""): String =
    listOf(detail, countries.filter(String::isNotBlank).joinToString(" / "), genres.take(4).joinToString(" · "), classification)
        .filter(String::isNotBlank).joinToString("  /  ")

/** 同一片库标识用于电影和剧集，长库名不挤掉时长。 */
@Composable
internal fun TitleMetadata(summary: String, duration: String, library: String, rating: Double?) {
    val score = remember(rating) { rating?.let { String.format(Locale.ROOT, "★ %.1f", it) }.orEmpty() }
    val ink = Color.White.copy(alpha = 0.72f)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (summary.isNotBlank()) {
            Text(summary, color = ink, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (duration.isNotBlank() || library.isNotBlank() || score.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (duration.isNotBlank()) {
                    Text(duration, color = ink, fontSize = 12.sp, lineHeight = 17.sp)
                }
                if (library.isNotBlank()) {
                    if (duration.isNotBlank()) {
                        Text(" / ", color = ink, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    Icon(painterResource(R.drawable.ic_film_reel), null, Modifier.size(14.dp), ink)
                    Text(library, Modifier.weight(1f, fill = false), ink, fontSize = 12.sp, lineHeight = 17.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (score.isNotBlank()) {
                    Text(score, color = Color(0xFFE4C785), fontSize = 11.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
