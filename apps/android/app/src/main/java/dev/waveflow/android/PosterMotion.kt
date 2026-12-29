package dev.waveflow.android

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

internal class PosterSelection {
    var origin by mutableStateOf<String?>(null)
}

internal class PosterMotion(
    val layout: SharedTransitionScope,
    val page: AnimatedVisibilityScope,
    val selection: PosterSelection,
    val menu: (HomeTitle) -> Unit,
)

internal val LocalPosterMotion = compositionLocalOf<PosterMotion?> { null }

/** 同一部作品在不同片架上的锚点独立；没有配对的详情沿用普通页面过渡。 */
@Composable
internal fun Modifier.posterBounds(anchor: String? = null): Modifier {
    val motion = LocalPosterMotion.current ?: return this
    val token = anchor ?: motion.selection.origin ?: return this
    return with(motion.layout) {
        this@posterBounds.sharedBounds(
            rememberSharedContentState(token), motion.page,
            boundsTransform = { _, _ -> tween(285) },
            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(),
        )
    }
}
