package dev.waveflow.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp

internal data class EpisodePreview(
    val overview: String, val position: Int, val duration: Int, val finished: Boolean,
    val copy: Video?, val art: (() -> ImageBitmap?)? = null,
) {
    val progress get() = when {
        finished -> 1f
        duration <= 0 -> 0f
        else -> (position.toFloat() / duration).coerceIn(0f, 1f)
    }
}

@Composable
internal fun EpisodeThumb(preview: EpisodePreview) {
    val art = preview.art?.invoke()
    if (art == null && preview.copy == null) { return }
    Box(Modifier.size(76.dp, 44.dp).clip(RoundedCornerShape(6.dp))) {
        if (art != null) {
            Image(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (preview.copy != null) {
            Artwork(preview.copy, Modifier.fillMaxSize())
        }
        if (preview.progress > 0f) {
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(preview.progress).height(2.dp).background(Orange))
        }
    }
}
