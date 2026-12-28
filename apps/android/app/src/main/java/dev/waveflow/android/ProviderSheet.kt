package dev.waveflow.android

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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

/** 与桌面端按相同的两组展示来源，本机文件交由系统选择器打开。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderSheet(source: MediaSource, dismiss: () -> Unit, select: (Provider) -> Unit) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Text(stringResource(R.string.source_add), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            for (servers in listOf(true, false)) {
                val rows = Provider.entries.filter { it.mediaServer == servers && (!source.offline || it == Provider.LOCAL) }
                if (rows.isEmpty()) {
                    continue
                }
                val label = if (servers) { R.string.server_group } else { R.string.files_group }
                Text(stringResource(label), Modifier.padding(top = 20.dp, bottom = 8.dp), Muted, fontSize = 14.sp)
                Column(Modifier.clip(RoundedCornerShape(20.dp)).background(Panel)) {
                    for (type in rows) {
                        val connected = source.folder != null && source.provider == type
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
                            val icon = if (connected) { R.drawable.ic_check } else { R.drawable.ic_chevron_right }
                            Icon(painterResource(icon), null, Modifier.size(17.dp), if (connected) { Orange } else { Muted })
                        }
                    }
                }
            }
        }
    }
}
