package dev.waveflow.android

import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 整行负责点击和开关语义，指示器不单独占用触摸区域。 */
@Composable
private fun PreferenceSwitch(
    label: Int, checked: Boolean, tag: String, icon: Int, enabled: Boolean = true,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WaveStyle.settingRowHeight).testTag(tag)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
            .alpha(if (enabled) { 1f } else { 0.5f }).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SettingIcon(icon, Color.White.copy(alpha = 0.85f))
        Text(stringResource(label), Modifier.weight(1f), color = Color.White, fontSize = WaveStyle.body)
        SettingSwitchIndicator(checked)
    }
}

/** 进度同步与字幕联网分别授权。 */
@Composable
internal fun SyncPreference() {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    PreferenceSwitch(R.string.sync_automatic, settings.sync, "sync-auto", R.drawable.ic_cloud, change = settings::allowSync)
}

/** 我的页面只放二级入口和直接生效的连播开关。 */
@Composable
internal fun PlaybackSettings(gestures: () -> Unit, captions: () -> Unit, audio: () -> Unit, quality: () -> Unit) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    Column(Modifier.clip(WaveStyle.group).background(Panel)) {
        SettingsRow(R.drawable.ic_screen, R.string.playback_quality, null, click = quality)
        SettingRule()
        SettingsRow(R.drawable.ic_tune, R.string.playback_gestures, null, click = gestures)
        SettingRule()
        SettingsRow(R.drawable.ic_cc, R.string.caption_preference, stringResource(settings.language.label), click = captions)
        SettingRule()
        SettingsRow(R.drawable.ic_volume, R.string.preferred_audio, stringResource(settings.audioLanguage.label), click = audio)
        SettingRule()
        PreferenceSwitch(R.string.allow_next, settings.autoplay, "autoplay", R.drawable.ic_next, change = settings::allowNext)
    }
}

/** 二级页保留居中标题和返回入口，内容可在横屏或大字号下独立滚动。 */
@Composable
private fun PreferencePage(title: Int, back: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(Ink).statusBarsPadding().navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.align(Alignment.CenterStart)) {
                RoundIcon(R.drawable.ic_back, R.string.back, click = back)
            }
            Text(stringResource(title), Modifier.padding(horizontal = 48.dp), color = Color.White,
                fontSize = WaveStyle.section, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.07f))
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 20.dp)) {
            content()
        }
    }
}

/** 每组说明只出现一次，组内复用设置首页的分隔线和边距。 */
@Composable
private fun PreferenceGroup(title: Int, content: @Composable () -> Unit) {
    Text(stringResource(title), Modifier.padding(top = 16.dp, bottom = 8.dp), color = Muted, fontSize = 13.sp)
    Column(Modifier.fillMaxWidth().clip(WaveStyle.group).background(Panel)) { content() }
}

/** 选项按需展开，选择后立即回到原行；下滑或返回不修改原值。 */
@Composable
private fun <Choice> PreferenceChoice(
    icon: Int, label: Int, choices: List<Choice>, selected: Choice,
    display: @Composable (Choice) -> String, choose: (Choice) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsRow(icon, label, display(selected)) { open = true }
    if (!open) {
        return
    }
    WaveModalSheet(stringResource(label), dismiss = { open = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()
            .padding(horizontal = 18.dp, vertical = 8.dp)) {
            for ((index, choice) in choices.withIndex()) {
                if (index > 0) {
                    SheetDivider()
                }
                val active = choice == selected
                Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("preference-$label-$index")
                    .selectable(active, role = Role.RadioButton) {
                        choose(choice)
                        open = false
                    }.padding(horizontal = 6.dp), contentAlignment = Alignment.CenterStart) {
                    Text(display(choice), color = if (active) { Orange } else { Color.White }, fontSize = 15.sp)
                }
            }
        }
    }
}

/** 原片偏好只影响初次选片，显示设置独立于来源和解码方式。 */
@Composable
internal fun QualityPreferences(back: () -> Unit) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    PreferencePage(R.string.playback_quality, back) {
        for ((title, fields) in listOf(
            R.string.settings_playback to listOf(QualityField.SOURCE, QualityField.DECODER),
            R.string.video_info to listOf(QualityField.RENDER, QualityField.OUTPUT, QualityField.DOLBY),
            R.string.audio to listOf(QualityField.SOUND),
        )) {
            PreferenceGroup(title) {
                for ((index, field) in fields.withIndex()) {
                    if (index > 0) {
                        SettingRule()
                    }
                    PreferenceChoice(field.icon, field.label, field.choices, settings.quality[field],
                        { stringResource(it.label) }) { settings.changeQuality(field, it) }
                }
            }
        }
    }
}

/** 固定手势只作说明，不绘制可点箭头。 */
@Composable
private fun GestureFact(action: Int, result: Int) {
    Row(Modifier.fillMaxWidth().heightIn(min = WaveStyle.settingRowHeight).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(action), Modifier.weight(1f), color = Color.White, fontSize = WaveStyle.body)
        Text(stringResource(result), Modifier.weight(1f), color = Muted, fontSize = 13.sp, textAlign = TextAlign.End)
    }
}

/** 跳转和长按分开设置，保留恢复默认且不触碰其他播放偏好。 */
@Composable
internal fun GesturePreferences(back: () -> Unit) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    val options = settings.gestures
    PreferencePage(R.string.playback_gestures, back) {
        PreferenceGroup(R.string.gesture_skip) {
            PreferenceChoice(R.drawable.ic_replay10, R.string.rewind_step, GestureOptions.steps, options.rewind,
                { stringResource(R.string.step_seconds, it) }) { settings.changeGestures(options.copy(rewind = it)) }
            SettingRule()
            PreferenceChoice(R.drawable.ic_forward, R.string.forward_step, GestureOptions.steps, options.forward,
                { stringResource(R.string.step_seconds, it) }) { settings.changeGestures(options.copy(forward = it)) }
        }
        PreferenceGroup(R.string.gesture_hold) {
            PreferenceChoice(R.drawable.ic_hold_speed, R.string.hold_rate, GestureOptions.rates, options.holdRate,
                { rateLabel(it) }) { settings.changeGestures(options.copy(holdRate = it)) }
        }
        PreferenceGroup(R.string.gesture_screen) {
            GestureFact(R.string.gesture_double, R.string.gesture_pause)
            SheetDivider(inset = true)
            GestureFact(R.string.gesture_horizontal, R.string.gesture_seek)
            SheetDivider(inset = true)
            GestureFact(R.string.gesture_left, R.string.player_brightness)
            SheetDivider(inset = true)
            GestureFact(R.string.gesture_right, R.string.player_volume)
        }
        if (options != GestureOptions()) {
            TextButton(onClick = { settings.changeGestures(GestureOptions()) },
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Text(stringResource(R.string.gestures_reset), color = Orange)
            }
        }
    }
}

/** 海报在后台解码，字幕由 Compose 单独绘制，离线调整字号无需启动播放器。 */
@Composable
private fun CaptionPreview(size: CaptionSize, preset: CaptionPreset) {
    val resources = LocalContext.current.resources
    val art by produceState<ImageBitmap?>(null, resources) {
        value = withContext(Dispatchers.IO) {
            BitmapFactory.decodeResource(resources, R.drawable.caption_preview)?.asImageBitmap()
        }
    }
    val scale by animateFloatAsState(size.percent / 100f, label = "caption-preview")
    val color = when (preset) {
        CaptionPreset.STANDARD -> Color.White
        CaptionPreset.WARM -> Color(0xFFFFE2A6)
        CaptionPreset.SERIF -> Color.White
        CaptionPreset.CONTRAST -> Color.White
    }
    val style = when (preset) {
        CaptionPreset.STANDARD -> TextStyle(shadow = Shadow(Color.Black, blurRadius = 8f))
        CaptionPreset.WARM -> TextStyle(
            background = Color.Black.copy(alpha = 0.28f),
            shadow = Shadow(Color.Black.copy(alpha = 0.72f), blurRadius = 5f),
        )
        CaptionPreset.SERIF -> TextStyle(
            fontFamily = FontFamily.Serif,
            shadow = Shadow(Color.Black, blurRadius = 8f),
        )
        CaptionPreset.CONTRAST -> TextStyle(
            fontWeight = FontWeight.Bold,
            shadow = Shadow(Color.Black, blurRadius = 12f),
        )
    }
    Box(Modifier.fillMaxWidth().aspectRatio(2.14f).clip(WaveStyle.group).background(Panel),
        contentAlignment = Alignment.BottomCenter) {
        art?.let { bitmap ->
            Image(bitmap, null, Modifier.matchParentSize().testTag("caption-art"), contentScale = ContentScale.Crop)
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x9C080608)))))
        Text(stringResource(R.string.caption_sample), Modifier.padding(16.dp).testTag("caption-sample"),
            color = color, fontSize = (16f * scale).sp, lineHeight = (22f * scale).sp, textAlign = TextAlign.Center,
            style = style)
    }
}

/** 语言与字号各自即时保存；关闭字幕时暂停自动查找，保留原来的授权选择。 */
@Composable
internal fun CaptionPreferences(back: () -> Unit) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    val enabled = settings.language != CaptionLanguage.OFF
    PreferencePage(R.string.caption_preference, back) {
        CaptionPreview(settings.captionSize, settings.captionPreset)
        PreferenceGroup(R.string.subtitles) {
            PreferenceChoice(R.drawable.ic_cc, R.string.caption_language, CaptionLanguage.entries, settings.language,
                { stringResource(it.label) }, settings::prefer)
            SettingRule()
            PreferenceChoice(R.drawable.ic_tune, R.string.caption_text_size, CaptionSize.entries, settings.captionSize,
                { stringResource(it.label) }, settings::resizeCaptions)
            SettingRule()
            PreferenceChoice(R.drawable.ic_tune, R.string.caption_preset, CaptionPreset.entries, settings.captionPreset,
                { stringResource(it.label) }, settings::styleCaptions)
            SettingRule()
            PreferenceSwitch(R.string.caption_automatic, enabled && settings.online, "caption-auto", R.drawable.ic_search,
                enabled = enabled, change = settings::allowSearch)
        }
    }
}

@Composable
internal fun AudioPreferences(back: () -> Unit) {
    val settings = (LocalContext.current.applicationContext as WaveFlowApp).preferences
    PreferencePage(R.string.preferred_audio, back) {
        PreferenceGroup(R.string.audio) {
            PreferenceChoice(R.drawable.ic_volume, R.string.preferred_audio, AudioLanguage.entries,
                settings.audioLanguage, { stringResource(it.label) }, settings::preferAudio)
        }
    }
}
