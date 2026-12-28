package dev.waveflow.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import okhttp3.HttpUrl

/** 查找入口和最近地址共用一张卡；只有主动选择才写入表单。 */
@Composable
internal fun ServerShortcuts(
    source: MediaSource,
    type: Provider,
    recent: String?,
    forget: () -> Unit,
    discover: () -> Unit,
    choose: (String) -> Unit,
) {
    if (!type.mediaServer && recent == null) {
        return
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Panel).animateContentSize()) {
        if (type.mediaServer) {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !source.loading, onClick = discover).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_search), null,
                    Modifier.size(36.dp).background(type.tint.copy(alpha = 0.16f), RoundedCornerShape(12.dp)).padding(8.dp),
                    type.tint,
                )
                Text(stringResource(R.string.find_server), Modifier.weight(1f), Color.White, fontWeight = FontWeight.SemiBold)
                Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
            }
        }
        recent?.let { url ->
            Row(Modifier.fillMaxWidth().padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(enabled = !source.loading) { choose(url) }.padding(14.dp)) {
                    Text(stringResource(R.string.recent_server), color = Muted, fontSize = 12.sp)
                    Text(url, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                RoundIcon(R.drawable.ic_close, R.string.forget_server, click = forget)
            }
        }
    }
}

/** 打开面板才开始发现，关闭时取消接收；从结果选地址不会自动登录。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerDiscoverySheet(type: Provider, known: HttpUrl?, dismiss: () -> Unit, choose: (String) -> Unit) {
    val context = LocalContext.current
    var round by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(true) }
    var failure by remember { mutableIntStateOf(0) }
    var results by remember { mutableStateOf(emptyList<LocalServer>()) }
    LaunchedEffect(type, round) {
        results = emptyList()
        searching = true
        failure = 0
        try {
            discoverServers(context, type, known).collect { results = (results + it).distinctBy(LocalServer::address) }
        } catch (_: SecurityException) {
            failure = R.string.local_permission
        } catch (_: IOException) {
            failure = R.string.discovery_wifi
        }
        searching = false
    }
    ModalBottomSheet(
        onDismissRequest = dismiss, containerColor = Ink,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().animateContentSize().verticalScroll(rememberScrollState())
                .padding(start = 22.dp, end = 22.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val title = if (searching) { R.string.finding_servers } else { R.string.find_server }
                Text(stringResource(title), Modifier.weight(1f), Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                RoundIcon(R.drawable.ic_close, R.string.dismiss, click = dismiss)
            }
            AnimatedVisibility(searching) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = type.tint, trackColor = Panel)
            }
            for (server in results) {
                SourceRow(server.name, server.address, type.icon, true) { choose(server.address) }
            }
            if (!searching) {
                if (results.isEmpty()) {
                    Text(stringResource(failure.takeIf { it != 0 } ?: R.string.no_servers), color = Muted)
                }
                TextButton(onClick = { round++ }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(stringResource(R.string.search_again))
                }
            }
        }
    }
}
