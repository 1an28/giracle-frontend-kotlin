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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 打つのを止めてから検索を走らせるまでの待ち (D-098)。打つたびにサーバーへ問い合わせない */
internal const val SEARCH_DEBOUNCE_MS = 300L

/**
 * 条件から自動で検索してよいか (D-098)。[words] は空白で分けた語。語も送信者・チャンネル・添付・URL の指定も無い検索は、全件を新しい順に取るだけなので自動では走らせない。
 * 変換中 (IME の下線が付いた未確定の文字) がある間も走らせない (打ちかけの読みで検索しないため)
 */
internal fun shouldAutoSearch(q: SearchQuery, composing: Boolean): Boolean =
    !composing && (q.words.isNotEmpty() || q.channelId != null || q.userId != null || q.filtersHere)

/** メッセージ検索 (Web 版 routes/search.tsx)。本文・チャンネル・送信者・URL 有無・添付有無・並び順 */
@Composable
fun SearchScreen(initialChannel: String?, initialUser: String?) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val channels by store.channels.collectAsStateWithLifecycle()
    // 結果を開いて戻ったときに、語と結果を残す (D-179)。プロセスが終わって戻ったときは、条件だけを保存から戻して検索し直す
    val s = rememberSaveable(saver = SearchState.saver(nav::keepForCurrent)) { nav.keepForCurrent { SearchState("", SearchQuery(emptyList(), initialChannel, initialUser, false, false, false)) } }
    var chMenu by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    fun run(reset: Boolean) = with(s) {
        // 続きの読み込みは、走っている検索があれば重ねない。検索し直しは、走っているものを止めて新しい条件で始める
        if (!reset && busy) return@with
        // 続きは、出ている結果の条件で取る (その後に変えた条件を混ぜない)
        val q = if (reset) query() else doneQuery ?: return@with
        job?.cancel()
        busy = true; error = null
        if (reset) lastQuery = q
        // 自分を job に入れてから始める (LAZY)。止めた前の検索が、通信の取り消しで CancellationException ではなく
        // IOException で終わることがあるので、結果・error・busy を書くのは、今の job のときだけにする (PinsSheet と同じ形)
        val self = scope.launch(start = CoroutineStart.LAZY) {
            val current = { job === coroutineContext[Job] }
            var first = reset
            try {
                var found = 0
                // アプリで絞るときは、合うものが少し集まるか上限まで、続けて取る (D-217)。届いた分から出す
                for (i in 1..if (q.filtersHere) SEARCH_SCAN_PAGES else 1) {
                    val p = if (first) 1 else page + 1
                    val r = q.fetch(graph.api, p, scan = i > 1)
                    if (!current()) return@launch
                    if (first) { results.clear(); doneQuery = q; scannedTo = null; first = false }
                    // サーバーのページは先頭から数えるので、間に発言が増えると前のページの終わりがもう一度届く。
                    // 重なったまま足すと、一覧の行のキー (ID) が重なって落ちる (D-177)
                    val shown = results.mapTo(HashSet()) { it.id }
                    val new = r.filter { it.id !in shown && (!q.filtersHere || q.matches(it)) }
                    results.addAll(new)
                    page = p
                    end = r.isEmpty()
                    r.lastOrNull()?.let { scannedTo = it.createdAt }
                    new.forEach { store.ensureUser(it.userId) }
                    found += new.size
                    if (end || found >= SEARCH_SCAN_ENOUGH) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 画面を離れて止まったときは、失敗として残さない
                if (current() && isActive) {
                    error = e.userMessage()
                    errorAtEnd = !first
                    // 違う条件の前の結果を、今の条件の結果のように残さない (D-217)。同じ条件のやり直しと、続きの失敗では残す
                    if (first && q != doneQuery) { results.clear(); doneQuery = null; end = true }
                }
            } finally {
                if (current()) busy = false
            }
        }
        job = self
        self.start()
    }
    // チャンネル・送信者を指定して開いたとき。戻ってきたときは、離れて途中で止まった検索か、保存から戻した条件だけを検索し直す (D-179)
    LaunchedEffect(Unit) {
        // 離れる前の未確定の印が残っていると、語を変えるまで検索が走らない
        s.input = s.input.copy(composition = null)
        // 始めた直後 (本体が動き出す前) に離れると、finally が走らず「読み込み中」のまま残る
        if (s.job?.isActive != true) s.busy = false
        val q = s.query()
        if (q != s.doneQuery && shouldAutoSearch(q, composing = false)) run(true)
    }
    // 語・条件が変わったら、打つのを止めて SEARCH_DEBOUNCE_MS たってから検索し直す (D-098)。最初の値 (開いたとき) では走らせない
    LaunchedEffect(Unit) {
        snapshotFlow { s.query() to (s.input.composition != null) }
            .drop(1)
            .collectLatest { (q, composing) ->
                if (!shouldAutoSearch(q, composing)) return@collectLatest
                delay(SEARCH_DEBOUNCE_MS)
                // 検索キー・検索ボタンで既にこの条件を検索していれば、もう一度は送らない
                if (q != s.lastQuery) run(true)
            }
    }

    with(s) { SubScreen("検索") { pad ->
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
                    if (!errorAtEnd) error?.let { ErrorText(it) }
                }
            }
            items(results, key = { it.id }) { m ->
                ResultRow(m, channels.firstOrNull { it.id == m.channelId }?.name, doneQuery?.words.orEmpty()) { nav.openChannel(m.channelId, m.id) }
                HorizontalDivider()
            }
            item {
                val done = doneQuery
                // 今の条件で検索し終えたか (検索の前・失敗・打ちかけの語では、0 件とも言わない)
                val isCurrent = done != null && done == query()
                val scanned = scannedTo?.takeIf { done?.filtersHere == true }?.let { friendlyTime(it) }
                Column(Modifier.fillMaxWidth()) {
                    if (busy) Row(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                        CircularProgressIndicator()
                        // 1 ページごとに変わるので、読み上げには知らせない (止まったときの文で知らせる)
                        if (scanned != null && lastQuery == done) Text("$scanned の発言まで探しました", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        if (errorAtEnd) error?.let { ErrorText(it, Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
                        if (end) {
                            if (results.isEmpty() && error == null && isCurrent) StatusText("見つかりませんでした")
                        } else if (results.isNotEmpty() || isCurrent) {
                            // 上限で止めただけなので、「無い」とは言わない (D-217)
                            if (scanned != null) StatusText(if (results.isEmpty()) "$scanned の発言まで探しましたが、まだ見つかっていません" else "$scanned の発言まで探しました")
                            TextButton(onClick = { run(false) }, modifier = Modifier.fillMaxWidth()) { Text(if (scanned != null) "続きを探す" else "さらに読み込む") }
                        }
                    }
                }
            }
        }
    } }
}

/** 検索が止まったところで出す文。出たとき・変わったときに読み上げる */
@Composable
private fun StatusText(text: String) = Text(text, Modifier.fillMaxWidth().padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

@Composable
private fun ErrorText(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)

/** 検索の画面の状態。上に別の画面を重ねている間も残す (D-179) */
@Stable
private class SearchState(text: String, q: SearchQuery) {
    var input by mutableStateOf(TextFieldValue(text, TextRange(text.length)))
    var channelId by mutableStateOf(q.channelId)
    var userId by mutableStateOf(q.userId)
    var hasUrl by mutableStateOf(q.hasUrl)
    var hasFile by mutableStateOf(q.hasFile)
    var asc by mutableStateOf(q.asc)
    val results = mutableStateListOf<Message>()
    var page by mutableIntStateOf(1)
    var end by mutableStateOf(true)
    var busy by mutableStateOf(false)
    /** 直前の検索の失敗。[errorAtEnd] なら続きの読み込みの失敗なので、結果の下に出す */
    var error by mutableStateOf<String?>(null)
    var errorAtEnd by mutableStateOf(false)
    /** 絞る前の結果で、最後に届いた発言の時刻。どこまで探したかを出すため */
    var scannedTo by mutableStateOf<String?>(null)
    /** 走っている検索。新しい条件で検索し直すときは、古いものを止めて結果が混ざらないようにする (D-098) */
    var job by mutableStateOf<Job?>(null)
    /** 最後に (1 ページ目から) 検索した条件。同じ条件で検索し直さないため (空白だけの違いは同じ条件) */
    var lastQuery by mutableStateOf<SearchQuery?>(null)
    /** 結果が出ている条件。[lastQuery] と違えば、検索が途中で止まったか失敗した */
    var doneQuery by mutableStateOf<SearchQuery?>(null)
    /**
     * ホームから開いたときは、すぐ打てるように入力欄にフォーカスを置く (キーボードが出る)。
     * チャンネル・送信者を指定して開いたときと、戻ってきたときは、結果を先に見せたいので、キーボードで隠さない (D-098)
     */
    var wantsFocus by mutableStateOf(text.isEmpty() && q.channelId == null && q.userId == null)

    fun query() = SearchQuery(searchWords(input.text), channelId, userId, hasUrl, hasFile, asc)

    companion object {
        /** 保存するのは条件だけ。語は打ったままの文で (空白で終わる打ちかけも残す) (結果は大きいので [keep] でメモリに持つ) */
        fun saver(keep: (() -> SearchState) -> SearchState) = Saver<SearchState, ArrayList<Any?>>(
            save = { with(it.query()) { arrayListOf(it.input.text, channelId, userId, hasUrl, hasFile, asc) } },
            restore = { v -> keep { SearchState(v[0] as String, SearchQuery(emptyList(), v[1] as String?, v[2] as String?, v[3] as Boolean, v[4] as Boolean, v[5] as Boolean)) } },
        )
    }
}

/** [words] は、この結果を出した検索の語 */
@Composable
private fun ResultRow(m: Message, channelName: String?, words: List<String>, onClick: () -> Unit) {
    val store = LocalStore.current
    val u = rememberUser(m.userId)
    Row(Modifier.fillMaxWidth().testTag(TestTags.searchResult(m.id)).clickable(onClick = onClick).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Avatar(m.userId, 32.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(u?.name ?: "…", fontWeight = FontWeight.Bold)
                Text("#${channelName ?: "?"} ・ ${friendlyTime(m.createdAt)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m.content.isNotBlank()) {
                val text = store.plainText(m.content)
                val fontScale = LocalDensity.current.fontScale
                // 色だけに頼らず、太字でも示す。1 つの Text のままなので、読み上げは途切れない
                val mark = SpanStyle(MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold, background = MaterialTheme.colorScheme.primaryContainer)
                val shown = remember(text, words, fontScale, mark) {
                    val s = searchSnippet(text, words, fontScale)
                    AnnotatedString(s.text, s.hits.map { AnnotatedString.Range(mark, it.first, it.last + 1) })
                }
                Text(shown, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            if (m.files.isNotEmpty()) Text("添付 ${m.files.size} 件", style = MaterialTheme.typography.labelSmall)
        }
    }
}
