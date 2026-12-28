package dev.waveflow.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 片名和搜索按钮始终在字幕页，点击片名编辑，点击搜索直接出结果。 */
@Composable
internal fun SubtitlePicker(session: SubtitleSession, tracks: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    var editing by remember { mutableStateOf(false) }
    val submit = {
        focus.clearFocus()
        session.search()
    }
    val term = stringResource(R.string.caption_term)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Ink).heightIn(min = 46.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_search), null, Modifier.padding(start = 12.dp).size(17.dp), Muted)
            BasicTextField(
                value = session.query, onValueChange = session::edit, singleLine = true,
                modifier = Modifier.weight(1f).focusRequester(requester).onFocusChanged { editing = it.isFocused }
                    .semantics { contentDescription = term }.testTag("subtitle-query").padding(horizontal = 9.dp, vertical = 13.dp),
                textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                cursorBrush = SolidColor(Orange),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                decorationBox = { field ->
                    Box {
                        if (session.query.isEmpty()) {
                            Text(term, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        field()
                    }
                },
            )
            if (editing && session.query.isNotEmpty()) {
                IconButton(onClick = {
                    session.edit("")
                    requester.requestFocus()
                    keyboard?.show()
                }) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear), Modifier.size(16.dp), Muted)
                }
            }
        }
        val action = when {
            session.pending != null -> R.string.cancel
            session.browsing -> R.string.back
            !session.results.isNullOrEmpty() -> R.string.caption_results
            else -> R.string.caption_search
        }
        TextButton(
            onClick = {
                if (session.browsing) {
                    focus.clearFocus()
                    session.leave()
                } else {
                    submit()
                }
            },
            enabled = session.browsing || session.query.isNotBlank(),
            modifier = Modifier.testTag("subtitle-action"),
        ) {
            Text(stringResource(action), color = if (session.query.isBlank()) { Muted } else { Orange },
                maxLines = 1, fontWeight = FontWeight.SemiBold)
        }
    }
    if (session.browsing) {
        SubtitleResults(session)
    } else {
        tracks()
    }
}

/** 请求和结果共用相同高度，加载、失败、空列表不会让弹层来回跳动。 */
@Composable
private fun SubtitleResults(session: SubtitleSession) {
    val app = LocalContext.current.applicationContext as WaveFlowApp
    val rows = session.results.orEmpty()
    val error = session.error
    val filters = remember(rows) { rows.mapNotNull { it.languageLabel() }.distinct() }
    val filter = session.filter
    val visible = remember(rows, filter) {
        if (filter == null) { rows } else { rows.filter { it.languageLabel() == filter } }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 378.dp).fillMaxHeight().testTag("subtitle-results")) {
        if (rows.isEmpty()) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                if (session.pending != null) {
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
                    }
                }
            }
            return@Column
        }
        if (filters.size > 1) {
            LazyRow(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(listOf(null) + filters) { label ->
                    val active = label == filter
                    Box(Modifier.clip(CircleShape).selectable(active, enabled = session.pending == null, role = Role.Tab) {
                        session.filterBy(label)
                    }.background(if (active) { Orange.copy(alpha = 0.14f) } else { Color.Transparent })
                        .heightIn(min = 40.dp).padding(horizontal = 13.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(label ?: R.string.caption_all), color = if (active) { Orange } else { Muted }, fontSize = 14.sp)
                    }
                }
            }
        }
        LazyColumn(state = session.scroll) {
            items(visible, key = { it.url.toString() }) { match ->
                val current = session.applying == match
                val language = match.languageLabel()?.let { stringResource(it) } ?: match.language
                val subtitle = listOf(language, match.format.uppercase(),
                    if (match.seconds > 0) { clock(match.seconds) } else { "" }).filter { it.isNotBlank() }.joinToString("   ·   ")
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = session.pending == null, role = Role.Button,
                            onClickLabel = stringResource(R.string.caption_use)) { session.select(match) }
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(subtitle, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(match.name.substringBeforeLast('.'), color = Muted, fontSize = 13.sp,
                            lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (current && error != null) {
                            Text(stringResource(error), color = Orange, fontSize = 13.sp)
                        }
                    }
                    when {
                        current && session.pending != null ->
                            CircularProgressIndicator(Modifier.size(18.dp), color = Orange, strokeWidth = 2.dp)
                        current && error != null -> Text(stringResource(R.string.retry), color = Orange, fontSize = 14.sp)
                        else -> Text(stringResource(R.string.caption_use), color = Orange, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}
