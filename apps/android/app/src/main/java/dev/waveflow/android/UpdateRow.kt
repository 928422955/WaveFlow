package dev.waveflow.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONException

/** 正式版和测试包共用版本入口；离开设置或切换离线时，随页面取消网络操作。 */
@Composable
internal fun UpdateRow(source: MediaSource) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updater = remember { PreviewUpdate(context.applicationContext as WaveFlowApp) }
    var asset by remember { mutableStateOf<PreviewAsset?>(null) }
    var ready by remember { mutableStateOf<File?>(null) }
    val network = remember { context.getSystemService(ConnectivityManager::class.java) }
    var cellular by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(opened, progress < 0) {
        if (opened && progress < 0) {
            cellular = network.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }
    }
    val install = {
        val file = ready
        when {
            source.offline -> Unit
            source.running || source.removing -> error = R.string.update_busy
            file == null || !file.isFile -> {
                ready = null
                error = R.string.update_failed
            }
            !context.packageManager.canRequestPackageInstalls() -> error = R.string.update_permission
            else -> {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
                val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    context.startActivity(view)
                } catch (_: ActivityNotFoundException) {
                    error = R.string.update_failed
                } catch (_: SecurityException) {
                    error = R.string.update_permission
                }
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { install() }
    val action: () -> Unit = {
        error = null
        when {
            asset != null && (source.running || source.removing) -> error = R.string.update_busy
            ready != null && !context.packageManager.canRequestPackageInstalls() -> {
                try {
                    permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
                } catch (_: ActivityNotFoundException) {
                    error = R.string.update_permission
                }
            }
            ready != null -> install()
            else -> {
                job = scope.launch {
                    try {
                        val update = asset
                        if (update == null) {
                            asset = updater.check()
                            if (asset == null) {
                                Toast.makeText(context, R.string.update_latest, Toast.LENGTH_SHORT).show()
                            }
                            opened = asset != null
                        } else {
                            progress = 0
                            ready = updater.download(update, cellular) { progress = it }
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: DownloadError) {
                        error = failure.label
                    } catch (failure: IOException) {
                        Log.w("PreviewUpdate", failure.javaClass.simpleName)
                        error = when (failure) {
                            is SocketTimeoutException, is UnknownHostException -> R.string.update_connect
                            else -> R.string.update_failed
                        }
                    } catch (_: JSONException) {
                        error = R.string.update_failed
                    } catch (_: SecurityException) {
                        error = R.string.update_permission
                    } finally {
                        progress = -1
                        job = null
                    }
                }
            }
        }
    }
    val update = asset
    val label = when {
        update != null -> R.string.update_title
        job != null -> R.string.update_checking
        else -> R.string.update_check
    }
    SettingsRow(
        icon = R.drawable.ic_arrow_down_up,
        label = label,
        value = update?.version ?: BuildConfig.VERSION_NAME,
        enabled = job == null, tint = Color(0xFFB3A4FF), busy = job != null,
    ) {
        if (update == null) {
            action()
        } else {
            opened = true
        }
    }
    LaunchedEffect(error) {
        val message = error
        if (message != null && (update == null || message == R.string.update_busy)) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            error = null
        }
    }
    if (opened && update != null) {
        UpdateSheet(
            update, progress, ready != null, context.packageManager.canRequestPackageInstalls(), error,
            cellular = cellular, confirm = action,
            dismiss = {
                if (job != null) {
                    job?.cancel()
                } else {
                    opened = false
                }
            },
        )
    }
}

/** 更新说明、传输和系统授权共用一个面板；取消下载后保留版本说明。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateSheet(
    asset: PreviewAsset,
    progress: Int,
    ready: Boolean,
    allowed: Boolean,
    error: Int?,
    cellular: Boolean = false,
    confirm: () -> Unit,
    dismiss: () -> Unit,
) {
    val downloading = progress >= 0
    val size = Formatter.formatShortFileSize(LocalContext.current, asset.size)
    val primary = when {
        ready && !allowed -> R.string.update_allow
        ready -> R.string.update_ready
        cellular -> R.string.update_data
        error != null -> R.string.retry
        else -> R.string.update_download
    }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).animateContentSize()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(
                    painterResource(R.drawable.wave_mark), null,
                    Modifier.size(54.dp).background(Orange.copy(alpha = 0.12f), RoundedCornerShape(16.dp)).padding(10.dp),
                    tint = Orange,
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(stringResource(R.string.update_title), color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                    Text("${BuildConfig.VERSION_NAME}  →  ${asset.version}   ·   $size", color = Muted, fontSize = 14.sp)
                }
            }
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(20.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (line in asset.notes) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("•", color = Orange)
                        Text(line, color = Color.White, fontSize = 15.sp, lineHeight = 22.sp)
                    }
                }
            }
            if (error != null) {
                Text(stringResource(error), color = Orange, fontSize = 14.sp)
            }
            if (ready && !allowed && error == null) {
                Text(stringResource(R.string.update_permission), color = Muted)
            }
            Crossfade(targetState = downloading, label = "previewTransfer") { active ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = dismiss) {
                        Text(stringResource(if (active) { R.string.cancel } else { R.string.update_later }), color = Muted)
                    }
                    if (active) {
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0, 100) / 100f },
                            modifier = Modifier.weight(1f), color = Orange, trackColor = Panel,
                        )
                        val label = if (progress == 100) { stringResource(R.string.update_verifying) } else { "${progress.coerceAtLeast(0)}%" }
                        Text(label, color = Color.White)
                    } else {
                        Button(
                            onClick = confirm, enabled = !downloading, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Ink),
                        ) {
                            val title = if (primary == R.string.update_data) {
                                stringResource(primary, size)
                            } else {
                                stringResource(primary)
                            }
                            Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
