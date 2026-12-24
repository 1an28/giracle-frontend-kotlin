package com.giracle.android.ui.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.giracle.android.data.model.Message
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.common.Avatar
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.SubScreen
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.common.friendlyTime
import com.giracle.android.ui.common.rememberUser
import com.giracle.android.ui.common.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** 打つのを止めてから検索を走らせるまでの待ち (D-098)。打つたびにサーバーへ問い合わせない */
internal const val SEARCH_DEBOUNCE_MS = 300L

/**
 * 条件から自動で検索してよいか (D-098)。語も送信者・チャンネルの指定も無い検索は、全件を新しい順に取るだけなので自動では走らせない。
 * 変換中 (IME の下線が付いた未確定の文字) がある間も走らせない (打ちかけの読みで検索しないため)
 */
internal fun shouldAutoSearch(text: String, composing: Boolean, channelId: String?, userId: String?): Boolean =
    !composing && (text.isNotBlank() || channelId != null || userId != null)

/** メッセージ検索 (Web 版 routes/search.tsx)。本文・チャンネル・送信者・URL 有無・添付有無・並び順 */
@Composable
fun SearchScreen(initialChannel: String?, initialUser: String?) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val channels by store.channels.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf(TextFieldValue("")) }
    var channelId by remember { mutableStateOf(initialChannel) }
    var userId by remember { mutableStateOf(initialUser) }
    var hasUrl by remember { mutableStateOf(false) }
    var hasFile by remember { mutableStateOf(false) }
    var asc by remember { mutableStateOf(false) }
    val results = remember { mutableStateListOf<Message>() }
    var page by remember { mutableStateOf(1) }
    var end by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var chMenu by remember { mutableStateOf(false) }
    /** 走っている検索。新しい条件で検索し直すときは、古いものを止めて結果が混ざらないようにする (D-098) */
    var job by remember { mutableStateOf<Job?>(null) }
    /** 最後に (1 ページ目から) 検索した条件。同じ条件で検索し直さないため */
    var lastQuery by remember { mutableStateOf<SearchQuery?>(null) }
    val focus = remember { FocusRequester() }

    fun query() = SearchQuery(input.text, channelId, userId, hasUrl, hasFile, asc)

    fun run(reset: Boolean) {
        // 続きの読み込みは、走っている検索があれば重ねない。検索し直しは、走っているものを止めて新しい条件で始める
        if (!reset && busy) return
        job?.cancel()
        busy = true; error = null
        val p = if (reset) 1 else page + 1
        // 続きは、最初のページを取った条件で取る (その後に変えた条件を混ぜない)
        val q = if (reset) query() else lastQuery ?: query()
        if (reset) lastQuery = q
        // 自分を job に入れてから始める (LAZY)。止めた前の検索が、通信の取り消しで CancellationException ではなく
        // IOException で終わることがあるので、結果・error・busy を書くのは、今の job のときだけにする (PinsSheet と同じ形)
        val self = scope.launch(start = CoroutineStart.LAZY) {
            val current = { job === coroutineContext[Job] }
            try {
                val r = graph.api.search(q.content, q.channelId, q.userId, q.hasUrl.takeIf { it }, q.hasFile.takeIf { it }, p, if (q.asc) "asc" else "desc")
                if (!current()) return@launch
                if (reset) results.clear()
                // サーバーのページは先頭から数えるので、間に発言が増えると前のページの終わりがもう一度届く。
                // 重なったまま足すと、一覧の行のキー (ID) が重なって落ちる (D-177)
                val shown = results.mapTo(HashSet()) { it.id }
                results.addAll(r.filter { it.id !in shown })
                page = p
                end = r.isEmpty()
                r.forEach { store.ensureUser(it.userId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) error = e.userMessage()
            } finally {
                if (current()) busy = false
            }
        }
        job = self
        self.start()
    }
    // ホームから開いたときは、すぐ打てるように入力欄にフォーカスを置く (キーボードが出る)。
    // チャンネル・送信者を指定して開いたときは、結果を先に見せたいので、キーボードで隠さない (D-098)
    var wantsFocus by remember { mutableStateOf(initialChannel == null && initialUser == null) }
    LaunchedEffect(Unit) { if (initialChannel != null || initialUser != null) run(true) }
    // 語・条件が変わったら、打つのを止めて SEARCH_DEBOUNCE_MS たってから検索し直す (D-098)。最初の値 (開いたとき) では走らせない
    LaunchedEffect(Unit) {
        snapshotFlow { query() to (input.composition != null) }
            .drop(1)
            .collectLatest { (q, composing) ->
                if (!shouldAutoSearch(q.content, composing, q.channelId, q.userId)) return@collectLatest
                delay(SEARCH_DEBOUNCE_MS)
                // 検索キー・検索ボタンで既にこの条件を検索していれば、もう一度は送らない
                if (q != lastQuery) run(true)
            }
    }

    SubScreen("検索") { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            item {
                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(input, { input = it }, placeholder = { Text("キーワード") }, singleLine = true, modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag(TestTags.SEARCH_INPUT),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { run(true) }))
                    // 入力欄と同じ組み立ての中で求める (LazyColumn の行は画面の効果より後に組み立てられ、先に求めると入力欄がまだ無い)。
                    // 行が画面外から戻って組み立て直されても、もう一度は求めない
                    if (wantsFocus) LaunchedEffect(Unit) { focus.requestFocus(); wantsFocus = false }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Column {
                            FilterChip(selected = channelId != null, onClick = { chMenu = true }, label = { Text(channelId?.let { id -> "#" + (channels.firstOrNull { it.id == id }?.name ?: "?") } ?: "全チャンネル") })
                            DropdownMenu(chMenu, { chMenu = false }) {
                                DropdownMenuItem(text = { Text("全チャンネル") }, onClick = { channelId = null; chMenu = false })
                                channels.forEach { c -> DropdownMenuItem(text = { Text("#" + c.name) }, onClick = { channelId = c.id; chMenu = false }) }
                            }
                        }
                        if (userId != null) {
                            val u = rememberUser(userId!!)
                            FilterChip(selected = true, onClick = { userId = null }, label = { Text("送信者: ${u?.name ?: "…"} ✕") })
                        }
                        FilterChip(selected = hasUrl, onClick = { hasUrl = !hasUrl }, label = { Text("URL あり") })
                        FilterChip(selected = hasFile, onClick = { hasFile = !hasFile }, label = { Text("添付あり") })
                        FilterChip(selected = asc, onClick = { asc = !asc }, label = { Text(if (asc) "古い順" else "新しい順") })
                    }
                    Button(onClick = { run(true) }, modifier = Modifier.fillMaxWidth().testTag(TestTags.SEARCH_SUBMIT)) { Text("検索") }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            items(results, key = { it.id }) { m ->
                ResultRow(m, channels.firstOrNull { it.id == m.channelId }?.name) { nav.openChannel(m.channelId, m.id) }
                HorizontalDivider()
            }
            item {
                if (busy) CircularProgressIndicator(Modifier.padding(16.dp))
                else if (results.isNotEmpty() && !end) TextButton(onClick = { run(false) }, modifier = Modifier.fillMaxWidth()) { Text("さらに読み込む") }
                else if (results.isEmpty() && page >= 1 && !end) Unit
            }
        }
    }
}

/** 検索の条件 (同じ条件か比べるため) */
private data class SearchQuery(val content: String, val channelId: String?, val userId: String?, val hasUrl: Boolean, val hasFile: Boolean, val asc: Boolean)

@Composable
private fun ResultRow(m: Message, channelName: String?, onClick: () -> Unit) {
    val store = LocalStore.current
    val u = rememberUser(m.userId)
    Row(Modifier.fillMaxWidth().testTag(TestTags.searchResult(m.id)).clickable(onClick = onClick).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Avatar(m.userId, 32.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(u?.name ?: "…", fontWeight = FontWeight.Bold)
                Text("#${channelName ?: "?"} ・ ${friendlyTime(m.createdAt)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m.content.isNotBlank()) Text(store.plainText(m.content), maxLines = 4, overflow = TextOverflow.Ellipsis)
            if (m.files.isNotEmpty()) Text("添付 ${m.files.size} 件", style = MaterialTheme.typography.labelSmall)
        }
    }
}
