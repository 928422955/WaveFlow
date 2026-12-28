package dev.waveflow.android

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class Provider(
    val key: String,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    val tint: Color,
    val mediaServer: Boolean = false,
) {
    FN("fn", R.string.fn_title, R.drawable.ic_server, Color(0xFF659DFF), true),
    EMBY("emby", R.string.provider_emby, R.drawable.ic_diamond, Color(0xFF87CB62), true),
    JELLYFIN("jellyfin", R.string.provider_jellyfin, R.drawable.ic_triangle, Color(0xFFBC94FF), true),
    LOCAL("local", R.string.provider_local, R.drawable.ic_clapperboard, Orange),
    DAV("dav", R.string.provider_dav, R.drawable.ic_cloud, Color(0xFF62CADA)),
    HTTP("http", R.string.provider_http, R.drawable.ic_link, Color(0xFFFFC778)),
}

/** 首页与来源面板使用相同的账号标识，避免同一服务器上的多个用户混淆。 */
@Composable
private fun ServerIdentity(server: SavedServer, active: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        SettingIcon(server.type.icon, server.type.tint)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(server.label, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                "${stringResource(server.type.label)} · ${server.username}",
                color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (active) {
            Box(Modifier.size(7.dp).background(Orange, CircleShape))
        }
    }
}

/** 有本机内容时位于续播下方，没有影片时也可直接进入已保存的片库。 */
@Composable
internal fun ServerShelf(source: MediaSource, manage: () -> Unit, open: (SavedServer) -> Unit) {
    Column {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = manage).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.my_servers), Modifier.weight(1f), Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), Muted)
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(source.servers, key = { it.id }) { server ->
                val active = server == source.activeServer
                ServerIdentity(
                    server, active,
                    Modifier.animateItem().fillParentMaxWidth(0.82f).clip(RoundedCornerShape(18.dp))
                        .background(Panel).clickable(enabled = active || (!source.running && !source.loading)) {
                            open(server)
                        }.padding(16.dp),
                )
            }
        }
    }
}

/** 单独移除已保存的登录状态，不把断开和清除本机影片混在一起。 */
@Composable
private fun ServerList(source: MediaSource, open: (SavedServer) -> Unit) {
    var removing by remember { mutableStateOf<SavedServer?>(null) }
    Text(stringResource(R.string.my_servers), Modifier.padding(bottom = 12.dp), Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    Column(Modifier.clip(RoundedCornerShape(20.dp)).background(Panel)) {
        for (server in source.servers) {
            val active = source.activeServer == server
            val idle = !source.running && !source.loading
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ServerIdentity(
                    server, active,
                    Modifier.weight(1f).clickable(enabled = idle || active) { open(server) }.padding(14.dp),
                )
                IconButton(onClick = { removing = server }, enabled = idle || server != source.selectedServer) {
                    Icon(painterResource(R.drawable.ic_trash), stringResource(R.string.remove_server), Modifier.size(18.dp))
                }
            }
        }
    }
    removing?.let { server ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.remove_server)) },
            text = { Text("${server.label} · ${server.username}\n${stringResource(R.string.remove_server_hint)}") },
            confirmButton = {
                TextButton(onClick = { source.removeServer(server); removing = null }) {
                    Text(stringResource(R.string.remove_server), color = Color.Red)
                }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** 与桌面端按相同的两组展示来源，本机文件交由系统选择器打开。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderSheet(source: MediaSource, dismiss: () -> Unit, open: (SavedServer) -> Unit, select: (Provider) -> Unit) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            if (source.folder != null && !source.running) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val label = source.activeServer?.label ?: source.provider?.let { stringResource(it.label) }.orEmpty()
                    Text(label, Modifier.weight(1f), Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { source.disconnect(); dismiss() }, enabled = !source.loading) {
                        Text(stringResource(R.string.disconnect))
                    }
                }
            }
            val saved = !source.offline && source.servers.isNotEmpty()
            if (saved) {
                ServerList(source, open)
            }
            Text(stringResource(R.string.source_add), Modifier.padding(top = if (saved) { 22.dp } else { 0.dp }), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            for (servers in listOf(true, false)) {
                val rows = Provider.entries.filter { it.mediaServer == servers && (!source.offline || it == Provider.LOCAL) }
                if (rows.isEmpty()) {
                    continue
                }
                val label = if (servers) { R.string.server_group } else { R.string.files_group }
                Text(stringResource(label), Modifier.padding(top = 20.dp, bottom = 8.dp), Muted, fontSize = 14.sp)
                Column(Modifier.clip(RoundedCornerShape(20.dp)).background(Panel)) {
                    for (type in rows) {
                        val connected = source.activeServer == null && source.folder != null && source.provider == type
                        val enabled = type == Provider.LOCAL || connected || (!source.running && !source.loading)
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = enabled) { select(type) }.padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val tint = if (enabled) { type.tint } else { Muted }
                            Icon(
                                painterResource(type.icon), null,
                                Modifier.size(36.dp).background(tint.copy(alpha = 0.13f), RoundedCornerShape(11.dp)).padding(7.dp),
                                tint,
                            )
                            Text(stringResource(type.label), Modifier.weight(1f), if (enabled) { Color.White } else { Muted })
                            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(17.dp), Muted)
                        }
                    }
                }
            }
        }
    }
}
