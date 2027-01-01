package dev.waveflow.android

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 搜索、改词和导入只占一行；进入结果页再显示片名和筛选条件。 */
@Composable
internal fun SubtitlePicker(session: SubtitleSession, player: LocalPlayer? = null, tracks: @Composable () -> Unit) {
    session.preview?.let { match ->
        PreviewSubtitle(session, match)
        return
    }
    if (session.searching) {
        SubtitleSearchBar(session)
        if (!session.editing) {
            SheetDivider()
            SubtitleResults(session)
        }
        return
    }
    val label = if (session.results.isNullOrEmpty()) { R.string.caption_search } else { R.string.caption_results }
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).fillMaxHeight().testTag("subtitle-action")
                .clickable(role = Role.Button) { session.search() }.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(painterResource(R.drawable.ic_search), null, Modifier.size(18.dp), Orange)
            Text(stringResource(label), color = Color.White, fontSize = 13.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (session.query.isNotBlank()) {
            IconButton(onClick = session::beginEdit, modifier = Modifier.testTag("subtitle-edit")) {
                Icon(painterResource(R.drawable.ic_edit_title), stringResource(R.string.caption_edit), Modifier.size(18.dp), Muted)
            }
        }
        if (player != null) { CaptionFile(player) }
    }
    if (player != null) {
        SheetDivider()
    }
    tracks()
}

/** 服务器字幕按需加载；收起面板或改选其他轨道时取消，失败保留重试入口。 */
@Composable
internal fun ServerCaptionChoices(player: LocalPlayer) {
    val context = LocalContext.current
    var pending by remember(player, player.subtitles) { mutableStateOf<ServerCaption?>(null) }
    val selected = pending
    if (selected != null) {
        LaunchedEffect(player, selected) {
            try {
                player.selectServerCaption(selected)
            } catch (failure: IOException) {
                val message = (failure as? DownloadError)?.label ?: R.string.caption_error
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            } finally {
                pending = null
            }
        }
    }
    for ((index, track) in player.serverCaptions.withIndex()) {
        if (index > 0 || player.subtitles.isNotEmpty()) {
            SheetDivider(inset = true)
        }
        Row(
            Modifier.fillMaxWidth().testTag("server-caption-${track.index}")
                .clickable(role = Role.Button) { pending = if (selected == track) { null } else { track } }
                .heightIn(min = 48.dp).padding(start = 21.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val label = track.name.ifBlank { stringResource(R.string.track_number, track.index + 1) }
            Text(label, Modifier.weight(1f), color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (selected == track) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Orange, strokeWidth = 2.dp)
            } else {
                Icon(painterResource(R.drawable.ic_download), stringResource(R.string.fetch_subtitles), Modifier.size(20.dp), Muted)
            }
        }
    }
}

/** 结果顶部保留当前关键词，点片名再修改；取消编辑恢复原结果和滚动位置。 */
@Composable
private fun SubtitleSearchBar(session: SubtitleSession) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (session.editing) {
            CaptionEditor(session)
            return@Row
        }
        IconButton(onClick = session::back) {
            val action = if (session.pending == null) { R.string.caption_hide } else { R.string.cancel }
            Icon(painterResource(R.drawable.ic_back), stringResource(action), Modifier.size(22.dp), Color.White)
        }
        Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(Ink)
            .clickable(enabled = session.pending == null, role = Role.Button, onClickLabel = stringResource(R.string.caption_edit)) {
                session.beginEdit()
            }.heightIn(min = 40.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(session.query, Modifier.weight(1f), color = Color.White, fontSize = 13.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (session.pending == null) {
                Icon(painterResource(R.drawable.ic_edit_title), null, Modifier.size(18.dp), Muted)
            }
        }
        if (session.pending == null && !session.results.isNullOrEmpty()) {
            IconButton(onClick = { session.search(refresh = true) }, modifier = Modifier.testTag("subtitle-refresh")) {
                Icon(painterResource(R.drawable.ic_search), stringResource(R.string.caption_search), Modifier.size(19.dp), Orange)
            }
        }
    }
}

/** 编辑时直接选中旧词，清空不收键盘，键盘与按钮共用同一个明确的提交动作。 */
@Composable
private fun RowScope.CaptionEditor(session: SubtitleSession) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    var draft by rememberSaveable(session.query, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(session.query, TextRange(0, session.query.length)))
    }
    val submit = {
        if (draft.text.isNotBlank()) {
            keyboard?.hide()
            focus.clearFocus()
            session.submit(draft.text)
        }
    }
    LaunchedEffect(requester) {
        requester.requestFocus()
        keyboard?.show()
    }
    IconButton(onClick = {
        keyboard?.hide()
        focus.clearFocus()
        session.back()
    }) {
        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.cancel), Modifier.size(22.dp), Color.White)
    }
    val term = stringResource(R.string.caption_term)
    Row(Modifier.weight(1f).testTag("subtitle-editor").clip(RoundedCornerShape(8.dp)).background(Ink).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = draft,
            onValueChange = { if (it.text.length <= 160) { draft = it } },
            singleLine = true,
            modifier = Modifier.weight(1f).focusRequester(requester).semantics { contentDescription = term }
                .testTag("subtitle-query").padding(start = 12.dp, top = 13.dp, bottom = 13.dp),
            textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
            cursorBrush = SolidColor(Orange),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            decorationBox = { field ->
                Box {
                    if (draft.text.isEmpty()) {
                        Text(term, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    field()
                }
            },
        )
        if (draft.text.isNotEmpty()) {
            IconButton(onClick = {
                draft = TextFieldValue()
                requester.requestFocus()
                keyboard?.show()
            }) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear), Modifier.size(16.dp), Muted)
            }
        }
    }
    TextButton(onClick = submit, enabled = draft.text.isNotBlank()) {
        Text(stringResource(R.string.search), color = if (draft.text.isBlank()) { Muted } else { Orange })
    }
}

/** 格式和语种共用一行，点选中的条件只取消该项，全部则同时清除。 */
@Composable
private fun SubtitleFilters(session: SubtitleSession) {
    val formats = session.formats
    val languages = session.languages
    if (formats.isEmpty() && languages.isEmpty()) {
        return
    }
    val enabled = session.pending == null
    LazyRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            SubtitleFilter(stringResource(R.string.caption_all), session.format == null && session.filter == null, enabled) {
                session.filterBy(null, null)
            }
        }
        items(formats) { format ->
            val active = session.format == format
            SubtitleFilter(format.uppercase(), active, enabled) {
                session.filterBy(session.filter, if (active) { null } else { format })
            }
        }
        if (formats.isNotEmpty() && languages.isNotEmpty()) {
            item { VerticalDivider(Modifier.height(16.dp).padding(horizontal = 4.dp), color = Color.White.copy(alpha = 0.18f)) }
        }
        items(languages) { language ->
            val active = session.filter == language
            SubtitleFilter(stringResource(language), active, enabled) {
                session.filterBy(if (active) { null } else { language })
            }
        }
    }
}

/** 外层保留完整触控区域，选中底色只包住短标签。 */
@Composable
private fun SubtitleFilter(label: String, active: Boolean, enabled: Boolean, select: () -> Unit) {
    Box(
        Modifier.selectable(active, enabled = enabled, role = Role.Button, onClick = select).height(44.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, Modifier.background(if (active) { Orange.copy(alpha = 0.12f) } else { Color.Transparent }, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp), color = if (active) { Orange } else { Muted },
            fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** 请求和结果共用相同高度，加载、失败、空列表不会让弹层来回跳动。 */
@Composable
private fun SubtitleResults(session: SubtitleSession) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val rows = session.results.orEmpty()
    val error = session.error
    val visible = session.visibleResults
    Column(Modifier.fillMaxWidth().heightIn(max = 378.dp).fillMaxHeight().testTag("subtitle-results")) {
        if (rows.isEmpty()) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                if (session.pending != null || session.checking) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                    Text(stringResource(R.string.caption_searching), Modifier.padding(top = 12.dp), Muted)
                } else {
                    val message = when {
                        error == null -> R.string.caption_no_match
                        app.offline -> R.string.update_no_network
                        else -> error
                    }
                    Text(stringResource(message), color = Muted)
                    if (error != null) {
                        TextButton(onClick = { session.search(refresh = true) }) { Text(stringResource(R.string.retry)) }
                    } else {
                        TextButton(onClick = session::beginEdit) { Text(stringResource(R.string.caption_edit)) }
                    }
                }
            }
            return@Column
        }
        SubtitleFilters(session)
        if (visible.isEmpty()) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.caption_no_match), color = Muted)
                TextButton(onClick = { session.filterBy(null, null) }) { Text(stringResource(R.string.caption_reset)) }
            }
            return@Column
        }
        LazyColumn(state = session.scroll) {
            items(visible, key = { it.url.toString() }) { match ->
                if (match != visible.first()) {
                    SheetDivider(inset = true)
                }
                val current = session.applying == match
                val language = match.languageLabel()?.let { stringResource(it) } ?: match.language
                val subtitle = listOf(language, match.format.uppercase(), if (match.seconds > 0) { clock(match.seconds) } else { "" }).filter { it.isNotBlank() }.joinToString("  ·  ")
                Row(
                    Modifier.fillMaxWidth().testTag("subtitle-match")
                        .clickable(enabled = session.pending == null, role = Role.Button,
                            onClickLabel = stringResource(R.string.caption_use)) { session.select(match) }
                        .heightIn(min = 60.dp).padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(subtitle, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 13.sp,
                            lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(match.name.substringBeforeLast('.'), color = Muted, fontSize = 12.sp,
                            lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (current && error != null) {
                            Text(stringResource(error), color = Orange, fontSize = 12.sp)
                        }
                    }
                    when {
                        current && session.pending != null ->
                            CircularProgressIndicator(Modifier.padding(15.dp).size(18.dp), color = Orange, strokeWidth = 2.dp)
                        current && error != null ->
                            Text(stringResource(R.string.retry), Modifier.padding(horizontal = 10.dp), color = Orange, fontSize = 12.sp)
                        else -> Box(
                            Modifier.clickable(enabled = session.pending == null, role = Role.Button) { session.openPreview(match) }
                                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(R.string.preview_lines), color = Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

/** 预览按需取前几句，返回不写字幕文件、不切换音轨。 */
@Composable
private fun PreviewSubtitle(session: SubtitleSession, match: SubtitleMatch) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    var attempt by remember(match) { mutableIntStateOf(0) }
    val sample by key(match, attempt) {
        produceState<Result<List<CaptionLine>>?>(null) {
            value = try {
                val bytes = session.previewBytes(match)
                Result.success(withContext(Dispatchers.Default) { captionLines(bytes.decodeToString(), 10) })
            } catch (failure: IOException) {
                Result.failure(failure)
            } catch (failure: SecurityException) {
                Result.failure(failure)
            }
        }
    }
    val outcome = sample
    val rows = outcome?.getOrNull().orEmpty()
    val applying = session.applying == match && session.pending != null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = session::back) {
            val label = if (applying) { R.string.cancel } else { R.string.back }
            Icon(painterResource(R.drawable.ic_back), stringResource(label), Modifier.size(20.dp), Color.White)
        }
        Text(match.name, Modifier.weight(1f), color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            applying -> CircularProgressIndicator(Modifier.padding(14.dp).size(20.dp), color = Orange, strokeWidth = 2.dp)
            outcome?.isSuccess == true -> TextButton(onClick = { session.select(match) }) {
                Text(stringResource(if (session.error == null) { R.string.use_sub } else { R.string.retry }))
            }
        }
    }
    SheetDivider()
    Box(Modifier.fillMaxWidth().heightIn(max = 378.dp).fillMaxHeight().testTag("subtitle-preview"),
        contentAlignment = Alignment.Center) {
        when {
            outcome == null -> CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
            outcome.isFailure -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val reason = (outcome.exceptionOrNull() as? DownloadError)?.label
                val message = if (app.offline) { R.string.update_no_network } else { reason ?: R.string.caption_preview_failed }
                Text(stringResource(message), color = Muted)
                TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
            }
            rows.isEmpty() -> Text(stringResource(R.string.no_lines), color = Muted)
            else -> Column(Modifier.fillMaxSize()) {
                session.error?.let { message ->
                    Text(stringResource(message), Modifier.padding(horizontal = 12.dp), color = Orange)
                }
                LazyColumn {
                    items(rows) { line ->
                        Row(Modifier.padding(12.dp)) {
                            Text(clock(line.time.toInt()), color = Muted, fontSize = 11.sp)
                            Text(line.text, Modifier.padding(start = 10.dp), color = Color.White, fontSize = 13.sp, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
}
