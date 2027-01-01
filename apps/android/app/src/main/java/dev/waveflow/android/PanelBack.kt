package dev.waveflow.android

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException

@Composable
internal fun PanelBack(enabled: Boolean, progress: (Float) -> Unit, cancelled: () -> Unit, close: () -> Unit) {
    PredictiveBackHandler(enabled) { events ->
        try {
            events.collect { event -> progress(event.progress.coerceIn(0f, 1f)) }
            close()
        } catch (failure: CancellationException) {
            cancelled()
            throw failure
        }
    }
}
