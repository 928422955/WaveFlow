package dev.waveflow.android

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import java.util.Locale

internal enum class CaptionLanguage(val label: Int) {
    SYSTEM(R.string.caption_system),
    SIMPLE(R.string.caption_simple),
    TRADITIONAL(R.string.caption_traditional),
    ENGLISH(R.string.caption_english);

    /** 跟随界面语言区分简繁；未提供匹配规则的地区沿用英文排序。 */
    fun preferred(locale: Locale): Int = when {
        this != SYSTEM -> label
        locale.language != "zh" -> ENGLISH.label
        locale.country in listOf("TW", "HK", "MO") || locale.script == "Hant" -> TRADITIONAL.label
        else -> SIMPLE.label
    }
}

internal class PlaybackPreferences(context: Context) {
    private val store = context.getSharedPreferences("playback_options", Context.MODE_PRIVATE)
    var language by mutableStateOf(CaptionLanguage.entries.find { it.name == store.getString("language", null) }
        ?: CaptionLanguage.SYSTEM)
        private set
    var online by mutableStateOf(store.getBoolean("online", false))
        private set
    var sync by mutableStateOf(store.getBoolean("sync", false))
        private set

    var autoplay by mutableStateOf(store.getBoolean("autoplay", false))
        private set

    /** 连播只在已确认的播放场景生效，不自动下载或越过缺集。 */
    fun allowNext(enabled: Boolean) {
        autoplay = enabled
        store.edit { putBoolean("autoplay", enabled) }
    }

    /** 只影响没有手动选择的影片。 */
    fun prefer(choice: CaptionLanguage) {
        language = choice
        store.edit { putString("language", choice.name) }
    }

    /** 联网补字幕独立授权，不跟随语种选择自动开启。 */
    fun allowSearch(enabled: Boolean) {
        online = enabled
        store.edit { putBoolean("online", enabled) }
    }

    /** 关闭后保留待同步记录，仍可从来源手动提交。 */
    fun allowSync(enabled: Boolean) {
        sync = enabled
        store.edit { putBoolean("sync", enabled) }
    }
}

/** 整行可切换，辅助功能只读一次开关状态。 */
@Composable
private fun PreferenceSwitch(
    label: Int, enabled: Boolean, tag: String, icon: Int? = null, hint: Int? = null, change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).toggleable(enabled, role = Role.Switch, onValueChange = change)
            .padding(horizontal = if (icon == null) { 20.dp } else { 14.dp }, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            SettingIcon(icon, Orange)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), color = Color.White)
            if (hint != null) {
                Text(stringResource(hint), color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        Switch(checked = enabled, onCheckedChange = null)
    }
}

/** 我的页面直接切换进度同步，字幕语种和联网权限收在同一张底部面板。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackSettings() {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    var choosing by remember { mutableStateOf(false) }
    Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel)) {
        SettingsRow(R.drawable.ic_cc, R.string.caption_preference, stringResource(settings.language.label)) { choosing = true }
        PreferenceSwitch(R.string.allow_next, settings.autoplay, "autoplay", icon = R.drawable.ic_next, change = settings::allowNext)
        PreferenceSwitch(R.string.sync_automatic, settings.sync, "sync-auto", icon = R.drawable.ic_cloud, change = settings::allowSync)
    }
    if (choosing) {
        ModalBottomSheet(
            onDismissRequest = { choosing = false }, containerColor = Ink,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Column(Modifier.selectableGroup()) {
                    for (choice in CaptionLanguage.entries) {
                        val selected = settings.language == choice
                        Row(
                            Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) { settings.prefer(choice) }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(choice.label), Modifier.weight(1f), color = Color.White)
                            RadioButton(selected, onClick = null)
                        }
                    }
                }
                PreferenceSwitch(R.string.caption_automatic, settings.online, "caption-auto",
                    hint = R.string.caption_privacy, change = settings::allowSearch)
            }
        }
    }
}
