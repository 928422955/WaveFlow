package dev.waveflow.android

import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlin.math.abs

internal fun secondaryPlacement(primary: Int, requested: Int, size: Int): Int {
    val gap = (size / 8).coerceIn(12, 24)
    val position = requested.coerceIn(30, 100)
    if (abs(primary - position) >= gap) { return position }
    return if (position > primary && primary + gap <= 100) { primary + gap } else { primary - gap }
}

@Composable
internal fun RemoveCaption(player: LocalPlayer, id: Int) {
    var confirm by remember(player, id) { mutableStateOf(false) }
    val context = LocalContext.current
    LocalIconButton(R.drawable.ic_trash, R.string.remove, background = false) { confirm = true }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.remove_caption)) },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(android.R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    if (!player.removeCaption(id)) {
                        Toast.makeText(context, R.string.caption_error, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.remove)) }
            },
        )
    }
}
