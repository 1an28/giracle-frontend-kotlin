package com.giracle.android.ui.channel

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.giracle.android.ui.PendingShare
import com.giracle.android.ui.common.TestTags
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.net.UploadFile
import com.giracle.android.ui.common.AppIcons
import com.giracle.android.ui.common.Avatar
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.fileSizeOf
import com.giracle.android.ui.common.humanSize
import com.giracle.android.ui.common.rememberUser
import com.giracle.android.ui.common.toast
import com.giracle.android.ui.common.uploadFileFrom
import com.giracle.android.data.ImageShrinker
import com.giracle.android.data.Outbox
import com.giracle.android.data.SendLog
import kotlinx.coroutines.Dispatchers
import com.giracle.android.data.Emojis
import com.giracle.android.data.RawMentionEscape
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.giracle.android.ui.common.userMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/** 添付ファイル 1 つのアップロード状況 */
@Stable
class Attachment(val uri: Uri, val name: String, val size: Long) {
    var progress by mutableStateOf(0f)
    var fileId by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    /** 電波が無くて失敗した (つながったら自動でやり直す。#36) */
    var waitingNetwork by mutableStateOf(false)
    /** 済んだ順の番号 (小さいほど先)。サーバーはこの順に並べる */
    var uploadedNo = 0L
    /** 送る用意はできて、先に選んだ添付が済むのを待っている (D-174) */
    var queued by mutableStateOf(false)
    var job: Job? = null
    /** まだ済んでいない (電波待ちを含む) */
    val uploading: Boolean get() = (fileId == null && error == null) || waitingNetwork
}

/**
 * 今アップロードが済んだ [a] を、先に済んでいるものの後ろへ動かす (D-174)。サーバーは届いた順に並べるので、
 * 失敗してやり直した添付は、選んだ位置ではなく後ろに並ぶ。入力欄の並びを、送った後の並びに合わせておく
 */
internal fun moveAfterUploaded(list: MutableList<Attachment>, a: Attachment) {
    val from = list.indexOf(a)
    val last = list.indexOfLast { it !== a && it.fileId != null }
    if (from < 0 || last < from) return
    list.removeAt(from)
    list.add(last, a)
}

/** 別々にアップロードしていたものを 1 つの並びにした後、済んでいるものどうしを済んだ順に並べ直す (D-173) */
internal fun sortUploaded(list: MutableList<Attachment>) {
    val done = list.filter { it.fileId != null }.sortedBy { it.uploadedNo }.iterator()
    for (i in list.indices) if (list[i].fileId != null) list[i] = done.next()
}

/**
 * チャンネルごとの下書き。打っている間はメモリに持ち、少し間を置いて端末に保存する
 * (アプリのプロセスが終わっても残る。ログアウトで消す)。
 */
object Drafts {
    private val mem = java.util.concurrent.ConcurrentHashMap<String, String>()
    // 手元に持たない。Android が Context ごとに覚えている (持つと、テストで作り直した Application の前のものを使い続ける)
    private fun prefs(ctx: android.content.Context) =
        ctx.applicationContext.getSharedPreferences("drafts", android.content.Context.MODE_PRIVATE)

    fun get(ctx: android.content.Context, channelId: String): String = mem[channelId] ?: prefs(ctx).getString(channelId, null).orEmpty()

    fun set(channelId: String, text: String) { mem[channelId] = text }

    private val _marks = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    /**
     * ホームの行に出す下書き (チャンネル → 打ったままの本文。本文が空で添付だけなら [filesOnly])。D-211。
     * 打つたびには変えない ([set] では触らない)。手が止まって保存したとき・入力欄を離れたとき・送信の始めと終わりに [mark] で合わせる
     */
    val marks: kotlinx.coroutines.flow.StateFlow<Map<String, String>> = _marks

    /** 端末に残っている下書きを [marks] に入れる。初めてのときは端末のファイルを読むので、メインスレッドの外で呼ぶ */
    fun loadMarks(ctx: android.content.Context) = synchronized(_marks) { prefs(ctx).all.keys.forEach { mark(ctx, it) } }

    /** [channelId] の [marks] を、今の下書きに合わせる。いつも元の記録から作り直すので、[loadMarks] や [clear] と重なっても古いものが残らない */
    internal fun mark(ctx: android.content.Context, channelId: String) = synchronized(_marks) {
        val files = synchronized(attachmentLists) { attachmentLists[channelId]?.size ?: 0 }
        val t = get(ctx, channelId).ifBlank { if (files > 0) filesOnly(files) else null }
        _marks.value = if (t == null) _marks.value - channelId else _marks.value + (channelId to t)
    }

    /** メモリの内容を端末に書く。返信先も一緒に書く (片方だけ新しくなると、次に打った文に前の返信先が付く。D-187) */
    fun persist(ctx: android.content.Context, channelId: String) {
        val t = mem[channelId] ?: return
        prefs(ctx).edit().apply { if (t.isBlank()) remove(channelId) else putString(channelId, t) }.apply()
        replyOf(ctx, channelId).persist()
        mark(ctx, channelId)
    }

    /**
     * 入力欄を離れた。手が止まる前に離れた分も端末に書く (書かないと、アプリが終わったときに消える。D-211)。
     * 空のときは書かない: 送信中の本文は、送れたと分かるまで端末のほうに残してある ([startSend])。ログアウト ([clear]) の後は何も無いので、書き戻さない
     */
    internal fun leave(ctx: android.content.Context, channelId: String) =
        if (mem[channelId].isNullOrBlank()) mark(ctx, channelId) else persist(ctx, channelId)

    /**
     * 打った分を全部書く (ログインが切れて残すとき、D-186)。空のものは触らない:
     * 送信中の本文は、送れたと分かるまで端末のほうに残してある ([startSend])
     */
    fun persistAll(ctx: android.content.Context) = mem.forEach { (id, t) -> if (t.isNotBlank()) persist(ctx, id) }

    /**
     * 送信を始めた。入力欄を空にしたのに合わせて、送る本文を下書きから外す。
     * 送信中に打った文は、この後の [set] で入る。
     */
    fun startSend(channelId: String) {
        mem[channelId] = ""
        synchronized(_marks) { _marks.value -= channelId }
        synchronized(replies) { replies[channelId] }?.startSend()
    }

    /**
     * 送れた (または送信待ちに入れた)。送った本文は下書きに戻さず、送信中に打った文だけを残す (#79)。
     * 入力欄 (画面) ではなく下書きの記録を見るので、送信中にチャンネルを離れていても打った文が残る。
     */
    fun finishSend(ctx: android.content.Context, channelId: String) {
        val t = mem[channelId]
        if (t.isNullOrBlank()) { remove(ctx, channelId); replyOf(ctx, channelId).persist() } else persist(ctx, channelId)
    }

    /** 送れなかった本文を、見えている入力欄に戻すための知らせ */
    class Restored(val channelId: String, val text: String)

    private val _restored = kotlinx.coroutines.flow.MutableSharedFlow<Restored>(extraBufferCapacity = 8)
    /** [failSend] の知らせ。開いている入力欄が受け取る (開いていなければ、次に開いたとき下書きから出る) */
    val restored: kotlinx.coroutines.flow.SharedFlow<Restored> = _restored

    private val attachmentLists = HashMap<String, androidx.compose.runtime.snapshots.SnapshotStateList<Attachment>>()
    /**
     * [channelId] の入力欄の添付 (送る前のもの。チャンネルごと)。入力欄 (画面) より長く生きるので、
     * チャンネルを離れて戻っても残る (#253、D-130)。送れなかった添付もここへ戻す (D-129)。
     * メモリだけに持つ (アプリが終わると消える)。ログアウト ([clear]) で捨てる
     */
    fun attachmentsOf(channelId: String): androidx.compose.runtime.snapshots.SnapshotStateList<Attachment> =
        synchronized(attachmentLists) { attachmentLists.getOrPut(channelId) { mutableStateListOf() } }

    private val edits = HashMap<String, ChannelEdits>()
    /** [channelId] の、送信済みメッセージの編集の途中 (D-153)。下書きとは別に持ち、互いに上書きしない。ログアウト ([clear]) で捨てる */
    fun editsOf(ctx: android.content.Context, channelId: String): ChannelEdits =
        synchronized(edits) { edits.getOrPut(channelId) { ChannelEdits(ctx.applicationContext, channelId) } }

    /** [e] が今の [channelId] のものか (ログアウトで捨てたものなら false) */
    internal fun isCurrent(channelId: String, e: ChannelEdits): Boolean = synchronized(edits) { edits[channelId] === e }

    /** 編集の途中をメモリから外す (次に開くと端末から読む)。テストで、アプリが終わった後と同じにするため */
    @androidx.annotation.VisibleForTesting
    internal fun forgetEditsInMemory() = synchronized(edits) { edits.clear() }

    private val replies = HashMap<String, ReplyDraft>()
    /** [channelId] の下書きの返信先 (D-187)。ログアウト ([clear]) で捨てる */
    fun replyOf(ctx: android.content.Context, channelId: String): ReplyDraft =
        synchronized(replies) { replies.getOrPut(channelId) { ReplyDraft(ctx.applicationContext, channelId) } }

    internal fun isCurrent(channelId: String, r: ReplyDraft): Boolean = synchronized(replies) { replies[channelId] === r }

    /** 本文と返信先をメモリから外す ([forgetEditsInMemory] と同じ) */
    @androidx.annotation.VisibleForTesting
    internal fun forgetDraftsInMemory() { mem.clear(); _marks.value = emptyMap(); synchronized(replies) { replies.clear() } }

    /**
     * 送れなかった (電波以外の失敗)。送った本文を下書きの前に戻し、送信中に打った文は後ろに残す。
     * 入力欄 (画面) ではなく下書きの記録に戻すので、送信中に編集に入っていても (#97)、
     * チャンネルを開き直して入力欄が作り直されていても (#89)、戻す先を間違えない。
     * 添付も入力欄ではなく [attachmentsOf] に戻すので、送信中にチャンネルを離れたままでも、戻ったときに出る (D-129、D-130)。
     * 返信先 [reply] も戻す。送信中に別の返信先を選んでいたら、そちらを残す (D-187)
     */
    fun failSend(ctx: android.content.Context, channelId: String, text: String, attachments: List<Attachment>, reply: Message? = null) {
        set(channelId, joinRestored(text, get(ctx, channelId)))
        persist(ctx, channelId)
        if (attachments.isNotEmpty()) attachmentsOf(channelId).addAll(0, attachments) // 本文と同じく前に戻す。先にアップロードしたものなので、順もこれで合う (D-174)
        val r = replyOf(ctx, channelId)
        if (reply != null && r.target == null) r.set(reply)
        mark(ctx, channelId) // 添付だけのとき
        _restored.tryEmit(Restored(channelId, text))
    }

    /** 送れなかった本文 [kept] を、今の下書き [cur] の前に置く */
    fun joinRestored(kept: String, cur: String): String = if (cur.isBlank()) kept else "$kept\n$cur"

    fun remove(ctx: android.content.Context, channelId: String) {
        mem.remove(channelId)
        prefs(ctx).edit().remove(channelId).apply()
        mark(ctx, channelId)
    }

    fun clear(ctx: android.content.Context) {
        mem.clear()
        // 前のアカウントの添付を、次のアカウントの入力欄に出さない。続いているアップロードも止める
        synchronized(attachmentLists) {
            attachmentLists.values.forEach { l -> l.forEach { it.job?.cancel() }; l.clear() }
            attachmentLists.clear()
        }
        synchronized(replies) { replies.clear() }
        ReplyDraft.prefs(ctx.applicationContext).edit().clear().apply()
        synchronized(edits) { edits.clear() }
        ChannelEdits.prefs(ctx.applicationContext).edit().clear().apply()
        prefs(ctx).edit().clear().apply()
        synchronized(_marks) { _marks.value = emptyMap() }
    }
}

/** 本文が無く添付だけのものを、1 行で言うとき */
internal fun filesOnly(count: Int) = "(添付ファイル $count 件)"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Composer(
    channelId: String,
    /**
     * 増えるたびに入力欄へフォーカスを移し、キーボードを出す (返信・編集を選んだとき。D-119)。
     * 最初に渡された値は「まだ頼まれていない」ものとして扱う (Composer を作り直したときに、前の頼みで開かないため)
     */
    focusSignal: Int = 0,
    /** 送れた (サーバーが受け取った) メッセージの ID を知らせる。画面がそこまで送る (#58) */
    onSent: (String) -> Unit = {},
) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val ctx = LocalContext.current
    /** 画面より長く生きる処理 (送信) で使う。Activity を抱え込まないため */
    val appCtx = ctx.applicationContext
    val server by store.serverConfig.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    // 送信済みメッセージの編集の途中。入力欄より長く生きる所に置く (離れて戻っても続きから。D-153)
    val edits = remember(channelId) { Drafts.editsOf(ctx, channelId) }
    val editing = edits.active
    // 返信先も入力欄より長く生きる所に置く (D-187)
    val replyDraft = remember(channelId) { Drafts.replyOf(ctx, channelId) }
    KeepReplyFresh(channelId, replyDraft)
    // 入力欄の状態。キーボードからの画像の挿入 (contentReceiver) を受けるため、TextFieldState を使う (D-020)
    val state = remember(channelId) { TextFieldState(edits.active?.text ?: Drafts.get(ctx, channelId)) }
    // 添付は入力欄より長く生きる所に置く (チャンネルを離れて戻っても残る。D-130)
    val attachments = remember(channelId) { Drafts.attachmentsOf(channelId) }
    var sending by remember { mutableStateOf(false) }
    // 送信はアプリの scope で続くので、終わったときに最新の知らせ先を呼ぶ
    val latestOnSent by rememberUpdatedState(onSent)

    // 編集の間、入力欄は編集している本文になる。抜けたら (保存・取り消し・返信への切り替え) 下書きに戻す (#92)。
    // 戻すのと記録を同じ効果にまとめ、編集の本文で下書きを、下書きで編集の本文を上書きしないようにする
    /** 入力欄に今出ている編集 (null なら下書きが出ている)。[editing] が変わってから入力欄が変わるまでの間は、前のもの */
    val shownEdit = remember(state) { arrayOf(edits.active) }
    /** 打った直後の文は、まだ編集の記録に入っていないことがある (記録は入力欄の変化を後から受け取る) ので、入力欄から写す */
    fun syncShownEdit() { shownEdit[0]?.text = state.text.toString() }
    LaunchedEffect(state, editing) {
        if (shownEdit[0] !== editing) {
            syncShownEdit()
            edits.persist()
            shownEdit[0] = editing
            state.setTextAndPlaceCursorAtEnd(editing?.text ?: Drafts.get(ctx, channelId))
        }
        if (editing != null) {
            snapshotFlow { state.text.toString() }.collectLatest {
                editing.text = it
                delay(500)
                edits.persist()
            }
            return@LaunchedEffect
        }
        snapshotFlow { state.text.toString() }.collectLatest {
            Drafts.set(channelId, it)
            delay(500) // 打つたびに書かないよう、手が止まってから保存する
            Drafts.persist(ctx, channelId)
        }
    }

    DisposableEffect(state) {
        onDispose {
            syncShownEdit()
            shownEdit[0] = null // 続いている保存の後始末が、閉じた入力欄の古い本文を写さないように
            edits.leave()
            Drafts.leave(appCtx, channelId)
        }
    }

    // 送れなかった本文を戻す (Drafts.failSend)。下書きの記録は戻してあるので、ここでは見えている入力欄に出すだけ。
    // 編集中は入力欄を触らない (編集を抜けたときに、戻した下書きが出る。#97)
    LaunchedEffect(state) {
        Drafts.restored.collect { r ->
            if (r.channelId != channelId) return@collect
            if (edits.active != null || shownEdit[0] != null) return@collect
            // 打った直後の文は、まだ下書きの記録に入っていないことがある (記録は入力欄の変化を後から受け取る) ので、入力欄から作る
            val restored = Drafts.joinRestored(r.text, state.text.toString())
            state.setTextAndPlaceCursorAtEnd(restored)
            Drafts.set(channelId, restored)
            Drafts.persist(appCtx, channelId)
        }
    }

    // ---- 候補 (`@` 利用者・`#` チャンネル・`:` カスタム絵文字。D-088) ----
    // 同じ語のあいだは作り直さない (打つたびに候補の一覧を組み直さないよう、等しければ知らせない)
    val suggest by remember(state) { derivedStateOf(structuralEqualityPolicy()) { suggestQueryAt(state.text, state.selection) } }
    var candidates by remember { mutableStateOf<List<User>>(emptyList()) }
    LaunchedEffect(suggest) {
        val s = suggest
        if (s?.kind != SuggestKind.USER) { candidates = emptyList(); return@LaunchedEffect }
        delay(200) // 入力ごとの API 呼び出しを避ける (Web 版と同じ 200ms)
        // `@` だけのときは名前で絞らず、チャンネルの参加者を出す (Web 版と同じ)
        candidates = runCatching { graph.api.userList(length = 20, username = s.query.ifEmpty { null }, joinedChannel = channelId) }.getOrDefault(emptyList())
        candidates.forEach(store::putUser)
    }
    // チャンネルと絵文字は手元の一覧から絞る (起動時に全部読み込んである)。一覧は候補の計算の中でだけ読み、
    // 一覧が変わっても候補が変わらなければ Composer を作り直さない
    val channelsState = store.channels.collectAsStateWithLifecycle()
    val emojiState = store.customEmoji.collectAsStateWithLifecycle()
    val channelCandidates by remember(channelsState) {
        derivedStateOf(structuralEqualityPolicy()) { suggest?.takeIf { it.kind == SuggestKind.CHANNEL }?.let { filterChannels(channelsState.value, it.query) }.orEmpty() }
    }
    // 絵文字はカスタム絵文字と標準絵文字 (D-095)。標準絵文字は約 1900 件を見るので、打つたびに主スレッドで回さないよう別のスレッドで絞る
    val emojiTableState = Emojis.loaded.collectAsStateWithLifecycle()
    var emojiCandidates by remember { mutableStateOf<List<EmojiCandidate>>(emptyList()) }
    val emojiQuery = suggest?.takeIf { it.kind == SuggestKind.EMOJI }?.query
    LaunchedEffect(emojiQuery, emojiState.value, emojiTableState.value) {
        val q = emojiQuery
        if (q == null) { emojiCandidates = emptyList(); return@LaunchedEffect }
        val customs = emojiState.value
        emojiCandidates = withContext(Dispatchers.Default) { findEmojiCandidates(customs, q, Emojis::suggest) }
    }

    // 入力欄では `@<id>` を `@名前` で見せる (#143、D-081)。状態は `@<id>` のまま (送る本文・下書き・編集と同じ)。
    // 利用者の表は変換の中でだけ読み、Composer 自体は利用者の情報が増えても作り直さない
    val usersState = store.users.collectAsStateWithLifecycle()
    // 見た目は履歴のメンション (MessageItem、自分以外宛て) と同じ
    val scheme = MaterialTheme.colorScheme
    val nameOf = remember(usersState) { { id: String -> usersState.value[id]?.name } }
    // `#<id>` も `#名前` で見せる (D-088)。チャンネルの表も変換の中でだけ読む
    val channelNameOf = remember(channelsState) { { id: String -> channelsState.value.firstOrNull { it.id == id }?.name } }
    // 絵文字 `:<code>` は `:code:` と見せる (D-095)。知らないコードは `:<code>` のまま (受け取ったメッセージの描画と同じ)。
    // 一覧と表は変換の中でだけ読む
    val customIndex = remember(emojiState) { derivedStateOf { Emojis.customIndex(emojiState.value.map { it.code }) } }
    val emojiLabelOf = remember(customIndex, emojiTableState) {
        { code: String ->
            emojiTableState.value // 表が読み込まれたら作り直すため
            if (Emojis.resolve(code, customIndex.value) != null) "$code:" else null
        }
    }
    val mentionTransform = remember(nameOf, channelNameOf, emojiLabelOf, scheme.surfaceVariant, scheme.onSurface) {
        val style = androidx.compose.ui.text.SpanStyle(background = scheme.surfaceVariant, color = scheme.onSurface, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
        MentionTransformations(nameOf, style, channelNameOf, emojiLabelOf)
    }
    // 閉じの `:` を打った `:code:` を、その場で絵文字にする (#231、D-118)
    val isKnownEmoji = remember(emojiLabelOf) { { code: String -> emojiLabelOf(code) != null } }
    ConvertTypedShortcodes(state, isKnownEmoji)
    // 名前が後から届いて表示が変わったら、入力中の IME に読み直させる (IME が古い表示の位置で編集しないように)
    val view = androidx.compose.ui.platform.LocalView.current
    val inputFocused = remember { booleanArrayOf(false) }
    val inputFocusRequester = remember { FocusRequester() }
    FocusOnSignal(focusSignal, inputFocusRequester)
    OnMentionNamesChanged(state, nameOf, channelNameOf, emojiLabelOf) {
        if (inputFocused[0]) view.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.restartInput(view)
    }
    // 下書き・編集の本文にある人の名前を取りに行く (名前が届くまでは `@<id>` のまま見える)
    LaunchedEffect(state) {
        snapshotFlow { mentionIds(state.text) }.collect { ids -> ids.forEach(store::ensureUser) }
    }

    /** 打ちかけの語 (トリガー文字から カーソルまで) を、選んだ候補に置き換える。押した時点の本文から語を探し直す */
    fun insertSuggestion(kind: SuggestKind, value: String) {
        val s = suggestQueryAt(state.text, state.selection)?.takeIf { it.kind == kind } ?: return
        val end = state.selection.start
        val token = suggestToken(kind, value)
        state.edit {
            replace(s.start, end, token)
            selection = TextRange(s.start + token.length)
        }
        candidates = emptyList()
    }

    // ---- 添付 ----
    // アップロードはアプリの scope で行い、途中でチャンネルを離れても続ける (済んだら、戻ったときに済んだ添付として出る。D-130)。
    // 外したとき (a.job の取り消し) とログアウト (Drafts.clear) で止める
    fun upload(a: Attachment) = startUpload(graph, channelId, attachments, a)
    // 電波が無くて失敗した添付は、つながったら (WebSocket の接続) やり直す (#36)
    LaunchedEffect(attachments) {
        graph.ws.state.collect { st ->
            if (st == com.giracle.android.data.net.WsClient.State.Connected) {
                attachments.filter { it.waitingNetwork }.forEach { a -> upload(a) }
            }
        }
    }

    fun addUris(uris: List<Uri>) {
        for (u in uris) {
            val size = ctx.fileSizeOf(u)
            val f = ctx.uploadFileFrom(u)
            val a = Attachment(u, f.name, size)
            // 縮める写真は、縮めた後の大きさで上限を確かめる (upload の中)
            val willShrink = settings.shrinkImages && ImageShrinker.isTarget(f.mime)
            if (!willShrink && size >= 0 && size >= server.messageMaxFileSize) a.error = "ファイルが大きすぎます (上限 ${humanSize(server.messageMaxFileSize)})"
            else if (!com.giracle.android.ui.common.isUploadable(f.mime)) a.error = "この形式 (${f.mime}) はサーバーが受け付けません"
            attachments += a
            if (a.error == null) upload(a)
        }
    }
    // 他のアプリの「共有」から来たもの (送り先にこのチャンネルが選ばれた)。D-020
    val share = PendingShare.content
    val shareTarget = PendingShare.target
    LaunchedEffect(share, shareTarget, editing) {
        if (share == null || shareTarget != channelId) return@LaunchedEffect
        // 編集の途中なら、止めて (本文は残る) 下書きに入れる。編集は離れても続くので (D-153)、待つと共有したものが出ないままになる
        if (editing != null) { edits.pause(); return@LaunchedEffect }
        PendingShare.content = null
        PendingShare.target = null
        if (share.uris.isNotEmpty()) addUris(share.uris)
        share.text?.takeIf { it.isNotBlank() }?.let { t ->
            val cur = state.text.toString()
            state.setTextAndPlaceCursorAtEnd(if (cur.isBlank()) t else "$cur\n$t")
        }
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { addUris(it) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { addUris(it) }
    var attachMenu by remember { mutableStateOf(false) }

    // アップロードが済んでいない (電波待ちを含む) 添付があるか。あるときに送信を押すと、済むのを待って送る (D-173)
    val uploading = attachments.any { it.uploading }
    // 直らない失敗の添付があるときは待たせない (待っても送れない。外せば押せる)
    val cannotWait = uploading && (editing != null || attachments.any { it.error != null && !it.waitingNetwork })
    val text = state.text.toString()
    // 送るのは前後の空行・末尾の空白を削った本文 (D-125)。上限との比べも、削った後の本文で行う
    val trimmed = com.giracle.android.data.trimSendBody(text)
    // 素の `@<`・`#<` を偽のメンションにしない (D-123)。直すと 1 つにつき 1 文字長くなる
    val escaped = RawMentionEscape.escape(trimmed, keepComplete = true)
    // 送るときの長さ (`:code:` を `:<code>` にすると長くなる、D-118) で上限と比べる
    val length = com.giracle.android.data.sendLength(trimmed, server.messageMaxLength, isKnownEmoji) + (escaped.length - trimmed.length)
    val tooLong = length > server.messageMaxLength
    // 添付だけで送れるのは新しい発言だけ。空の本文での編集は、サーバーが断る (#296)
    val canSend = !sending && editing?.saving != true && !cannotWait && !tooLong && (trimmed.isNotEmpty() || (editing == null && attachments.any { it.fileId != null || it.uploading }))

    fun submit() {
        if (!canSend) {
            // 押したのに送らなかった理由 (#94)。中身は記録しない
            SendLog.log(0, "ignored", "sending=$sending saving=${editing?.saving == true} cannotWait=$cannotWait tooLong=$tooLong blank=${trimmed.isEmpty()} editing=${editing != null}")
            return
        }
        // 編集に入った・抜けた直後で、入力欄がまだ前の本文のままなら送らない (編集の本文を、別のメッセージや新しい発言にしない)
        if (shownEdit[0] !== editing) return
        // 打った・貼った `:code:` のうち、入力欄で変わっていないもの (後から閉じた・途中を直したなど) を送る前に `:<code>` にする (#231、D-118)
        // `:<code>` への変換は `@<`・`#<` に触れないので、直す順は問わない (D-123)
        val body = RawMentionEscape.escape(com.giracle.android.data.convertShortcodes(trimmed, isKnownEmoji), keepComplete = true)
        if (editing != null) {
            // 打ち直した本文は、保存できるまで編集の記録に残す。応答の前に離れても、失敗しても、アプリが終わっても消えない (D-153)
            syncShownEdit()
            val sentText = editing.text
            editing.sentBody = body
            editing.saving = true
            edits.persist()
            val sessionStore = graph.store
            // 送信と同じく、画面を離れても取り消さない (下の submit の説明)
            graph.scope.launch(Dispatchers.Main.immediate) {
                try {
                    graph.api.edit(editing.messageId, body)
                    syncShownEdit()
                    edits.saved(editing, sentText, body) // 入力欄は、編集を抜けたときに下書きへ戻る (上の LaunchedEffect)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (graph.store === sessionStore) appCtx.toast("編集を保存できませんでした: ${e.userMessage()}")
                } finally { editing.saving = false }
            }
            return
        }
        if (uploading) {
            // 添付のアップロードが済むのを待って送る。画面より長く生きる所に渡し、入力欄は空けて次を打てるようにする (D-173)
            val waiting = attachments.toList()
            val replyTo = replyDraft.target
            state.clearText()
            Drafts.startSend(channelId)
            attachments.clear()
            graph.waitingSends.submit(channelId, body, draft = text, waiting, replyTo)
            return
        }
        com.giracle.android.data.SendTrace.mark("tap")
        val trace = SendLog.next()
        com.giracle.android.data.SendTrace.profileAfterTap()
        val ids = attachments.mapNotNull { it.fileId }
        val replyTo = replyDraft.target
        val reply = replyTo?.id
        // 送信前に入力欄を空にして、すぐ次を打てるようにする (失敗したら戻す)
        // 失敗したときに入力欄へ戻すのは、直す前の本文 (打ったままの文字。ゼロ幅空白を入力欄に持ち込まない、D-123)
        val keep = text
        val keepAttach = attachments.toList()
        state.clearText()
        Drafts.startSend(channelId)
        attachments.clear()
        sending = true
        // 送信はアプリの scope で行い、送った直後に画面を離れても取り消さない。
        // 以前は画面の scope で送っており、送ってすぐ「戻る」と送信が取り消され、入力欄も空にした後なので本文が消えていた
        // 送信中にログアウトしたら、後始末 (送信待ち・下書き・ショートカットへの書き込み) をしない。
        // 前のアカウントの本文が残り、次のアカウントで送られるのを防ぐ (ログアウトでストアが作り直される)
        val sessionStore = graph.store
        // 送信待ちに入れるときのユーザー。押した時点で読む (失敗の後だと、ログアウトで消えていることがある、#74)
        val sessionUser = sessionStore.me.value?.id ?: graph.prefs.userId
        // 応答を待たずに、送ったものを一覧に出す (送信中の印つき、D-071)。添付があるときは出さない (応答の後に今までどおり出る)
        val localId = if (ids.isEmpty()) store.addPending(channelId, body, reply) else null
        SendLog.log(trace, "tap", "len=${body.length} files=${ids.size} reply=${reply != null} shown=${localId != null}")
        if (localId != null) {
            com.giracle.android.data.SendTrace.mark("local_shown", "id=$localId")
            latestOnSent(localId)
        }
        graph.scope.launch(Dispatchers.Main.immediate) {
            try {
                val sent = store.send(channelId, body, ids, reply, localId, trace)
                com.giracle.android.data.SendTrace.mark("http_done", "id=${sent.id}")
                if (graph.store !== sessionStore) {
                    SendLog.log(trace, "done", "after=session_changed")
                    if (graph.mayWriteFor(sessionStore, sessionUser)) Drafts.finishSend(appCtx, channelId)
                    return@launch
                }
                // 仮のものを出したときは、押した時点で送ったものへ動かしてある
                if (localId == null) latestOnSent(sent.id)
                // 送信中に次の文を打ち始めていたら、それは下書きとして残す (#79)
                Drafts.finishSend(appCtx, channelId)
                // 共有シート・ランチャーに、このチャンネルを直接の送り先として出す (#25)。
                // 登録は Binder の呼び出しで、メインスレッドで行うと、送ったものを一覧に出す描画がその分遅れる (#136、D-078)。
                // ShortcutManagerCompat はメインスレッドを求めていない (AndroidX のソースで確かめた) ので、IO で行う
                val channelName = store.channels.value.firstOrNull { it.id == channelId }?.name
                graph.scope.launch(Dispatchers.IO) {
                    // 間にログアウトしていたら、前のアカウントのチャンネルを登録しない
                    if (graph.store === sessionStore) com.giracle.android.ui.ChannelShortcuts.reportSent(appCtx, channelId, channelName)
                }
                SendLog.log(trace, "done")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!graph.mayWriteFor(sessionStore, sessionUser)) {
                    // ログアウトした後なので、送信待ちにも下書きにも入れない (上の説明)
                    SendLog.log(trace, "dropped", "reason=session_changed")
                    return@launch
                }
                if (Outbox.isNetworkFailure(e)) {
                    // 電波が無いなど。送信待ちに入れ、つながったら送る (#30)
                    SendLog.log(trace, "to_outbox")
                    graph.outbox.add(channelId, body, ids, reply, userId = sessionUser)
                    Drafts.finishSend(appCtx, channelId)
                    if (graph.store === sessionStore) appCtx.toast("送信待ちにしました。つながったら送ります")
                } else {
                    // 下書きに戻す。送信中に次の文を打ち始めていたら、消さずに後ろへ残す。開いている入力欄にも出る
                    SendLog.log(trace, "to_draft")
                    Drafts.failSend(appCtx, channelId, keep, keepAttach, replyTo)
                    if (graph.store === sessionStore) appCtx.toast("送信できませんでした: ${e.userMessage()}")
                }
            } finally { sending = false }
        }
    }

    Surface(tonalElevation = 2.dp, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            // 候補が 0 件なら何も出さない (送信は妨げない)
            if (candidates.isNotEmpty() || channelCandidates.isNotEmpty() || emojiCandidates.isNotEmpty()) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                    items(candidates, key = { "u:" + it.id }) { u ->
                        SuggestRow(TestTags.composerMention(u.id), { insertSuggestion(SuggestKind.USER, u.id) }) {
                            Avatar(u.id, 28.dp)
                            Text(u.displayName)
                        }
                    }
                    items(channelCandidates, key = { "c:" + it.id }) { c ->
                        SuggestRow(TestTags.composerChannel(c.id), { insertSuggestion(SuggestKind.CHANNEL, c.id) }) {
                            Text("#", Modifier.widthIn(min = 28.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    items(emojiCandidates, key = { "e:" + it.code }) { e ->
                        SuggestRow(TestTags.composerEmoji(e.code), { insertSuggestion(SuggestKind.EMOJI, e.code) }) {
                            if (e.unicode != null) {
                                Text(e.unicode, Modifier.widthIn(min = 28.dp), fontSize = 22.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            } else {
                                coil3.compose.AsyncImage(model = graph.api.customEmojiUrl(e.code), contentDescription = null, modifier = Modifier.size(28.dp))
                            }
                            Text(":${e.code}:", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider()
            }
            OutboxBar(channelId)
            if (editing != null) EditBanner(channelId, editing) { edits.discard(editing.messageId) }
            // 編集の間は入力欄が下書きではないので、帯を隠す。編集を抜けると、下書きと一緒に戻る
            replyDraft.target?.takeIf { editing == null }?.let { r ->
                val u = rememberUser(r.userId)
                Banner(AppIcons.Reply, "${u?.name ?: ""} へ返信: ${store.summaryOf(r).replace('\n', ' ')}", { replyDraft.set(null) }, Modifier.testTag(TestTags.COMPOSER_REPLY))
            }
            if (attachments.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (a in attachments) AttachmentChip(a) {
                        a.job?.cancel()
                        attachments.remove(a)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.Bottom) {
                if (editing == null) {
                    Column {
                        IconButton(onClick = { attachMenu = !attachMenu }) { Icon(AppIcons.AttachFile, "ファイルを添付") }
                        androidx.compose.material3.DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                            androidx.compose.material3.DropdownMenuItem(text = { Text("写真・動画") }, leadingIcon = { Icon(AppIcons.Image, null) }, onClick = {
                                attachMenu = false
                                pickMedia.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            })
                            androidx.compose.material3.DropdownMenuItem(text = { Text("ファイル") }, leadingIcon = { Icon(AppIcons.File, null) }, onClick = {
                                attachMenu = false
                                pickFile.launch(arrayOf("*/*"))
                            })
                        }
                    }
                }
                TextField(
                    state = state,
                    inputTransformation = mentionTransform.input,
                    outputTransformation = mentionTransform.output,
                    modifier = Modifier.weight(1f).heightIn(max = 180.dp).testTag(TestTags.COMPOSER_INPUT).focusRequester(inputFocusRequester).onFocusChanged { inputFocused[0] = it.isFocused }.onPreviewKeyEvent { e ->
                        // ハードウェアキーボード: Enter で送信 (設定 ON 時)、Shift+Enter で改行
                        if (settings.sendWithEnter && e.type == KeyEventType.KeyDown && e.key == Key.Enter && !e.isShiftPressed) { submit(); true } else false
                    }.then(
                        // キーボード (Gboard など) の画像・GIF・ステッカーの挿入と、長押しメニューの「貼り付け」の画像を添付として受ける。
                        // 編集中は添付できないので受けない (文字の貼り付けはそのまま入力欄に入る)
                        if (editing == null) Modifier.contentReceiver { content -> receiveMedia(content) { addUris(it) } } else Modifier
                    ),
                    placeholder = { Text("メッセージを入力") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                    supportingText = if (tooLong) ({ Text("$length / ${server.messageMaxLength} 文字", color = MaterialTheme.colorScheme.error) }) else null,
                )
                IconButton(onClick = ::submit, enabled = canSend, modifier = Modifier.testTag(TestTags.COMPOSER_SEND)) {
                    if (sending || editing?.saving == true || cannotWait) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(if (editing != null) Icons.Default.Edit else Icons.AutoMirrored.Filled.Send, if (editing != null) "保存" else "送信")
                }
            }
        }
    }
}

/**
 * [signal] が増えたら [requester] の入力欄にフォーカスを移し、キーボードを出す。
 * 操作の画面 (ModalBottomSheet) から返信・編集を選んだときは、画面が閉じて元のウィンドウにフォーカスが戻るまで待つ
 * (戻る前に頼むと、キーボードが出ないことがある。推測。手元では確かめられない)。
 */
@Composable
private fun FocusOnSignal(signal: Int, requester: FocusRequester) {
    val initial = remember { signal }
    val windowInfo = LocalWindowInfo.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(signal) {
        if (signal == initial) return@LaunchedEffect
        snapshotFlow { windowInfo.isWindowFocused }.first { it }
        // 入力欄がまだ組まれていない (FocusRequester が付いていない) ときは、何もしない
        try { requester.requestFocus() } catch (_: IllegalStateException) { return@LaunchedEffect }
        keyboard?.show()
    }
}

/** 候補の 1 行。押せる高さを 48dp 以上にする (D-045 の P-4) */
@Composable
private fun SuggestRow(tag: String, onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** 編集しているメッセージの今の様子 */
private data class EditTarget(val deleted: Boolean, val content: String?)

/**
 * 編集中の帯。編集の途中は離れても残る (D-153) ので、その間に元のメッセージが消された・ほかの端末で変わったことがある。
 * 打ち直した本文には触らず、帯で知らせる (写すか、捨てるか、上書きするかは利用者が決める)
 */
@Composable
private fun EditBanner(channelId: String, edit: EditDraft, onClose: () -> Unit) {
    val store = LocalStore.current
    val target by remember(store, channelId, edit) {
        store.history(channelId).map { h ->
            // 前回の内容 (キャッシュ) は古いことがあるので、比べない
            EditTarget(store.isDeleted(edit.messageId), if (h.fromCache) null else h.messages.firstOrNull { it.id == edit.messageId }?.content)
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(EditTarget(false, null))
    val now = target.content
    val text = when {
        target.deleted -> "編集中のメッセージは削除されました"
        now != null && now != edit.original && now != edit.sentBody -> "編集中 (元の本文は、ほかで変更されています)"
        else -> "メッセージを編集中"
    }
    Banner(Icons.Default.Edit, text, onClose)
}

@Composable
private fun Banner(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(16.dp))
        Text(text, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "取り消す") }
    }
}

@Composable
private fun AttachmentChip(a: Attachment, onRemove: () -> Unit) {
    Row(
        Modifier.widthIn(max = 220.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            a.error != null -> Icon(Icons.Default.Close, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
            a.fileId == null -> CircularProgressIndicator(progress = { a.progress }, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            else -> Icon(AppIcons.File, null, Modifier.size(16.dp))
        }
        Column(Modifier.weight(1f, fill = false).padding(horizontal = 6.dp, vertical = 4.dp)) {
            Text(a.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
            Text(a.error ?: if (a.queued) "順番待ち" else if (a.size >= 0) humanSize(a.size) else "", style = MaterialTheme.typography.labelSmall, color = if (a.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
        IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "外す", Modifier.size(16.dp)) }
    }
}

/**
 * 入力欄に届いた内容 (キーボードの画像挿入・貼り付け) のうち、URI を持つもの (画像など) を取り出して [onUris] に渡す。
 * 文字だけのものは残して返し、入力欄にそのまま入れさせる。
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun receiveMedia(content: TransferableContent, onUris: (List<Uri>) -> Unit): TransferableContent? {
    val uris = ArrayList<Uri>()
    val rest = content.consume { item -> item.uri?.let { uris += it; true } ?: false }
    if (uris.isNotEmpty()) onUris(uris)
    return rest
}

/** アップロードの進み具合を数える RequestBody */
internal class ProgressBody(private val inner: okhttp3.RequestBody, private val onProgress: (Float) -> Unit) : okhttp3.RequestBody() {
    override fun contentType() = inner.contentType()
    override fun contentLength() = inner.contentLength()
    override fun writeTo(sink: BufferedSink) {
        val total = contentLength().toFloat()
        var written = 0L
        val fs = object : ForwardingSink(sink) {
            override fun write(source: okio.Buffer, byteCount: Long) {
                super.write(source, byteCount)
                written += byteCount
                if (total > 0) onProgress((written / total).coerceAtMost(0.99f))
            }
        }.buffer()
        inner.writeTo(fs)
        fs.flush()
    }
}

/** このチャンネルの送信待ち (#30)。電波が戻ったら自動で送る。断られたものは理由を出す */
@Composable
private fun OutboxBar(channelId: String) {
    val graph = LocalGraph.current
    val all by graph.outbox.items.collectAsStateWithLifecycle()
    val me by LocalStore.current.me.collectAsStateWithLifecycle()
    // 前のアカウントで入れたものは出さない (送るときにも捨てる、#74)
    val items = remember(all, channelId, me) { all.filter { it.channelId == channelId && it.isOf(me?.id) } }
    if (items.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag(TestTags.COMPOSER_OUTBOX)) {
        for (item in items) {
            val held = graph.waitingSends.held[item.localId]
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            item.error != null -> "${item.stoppedLabel}: ${item.error}"
                            held == null -> "送信待ち"
                            held.attachments.any { it.waitingNetwork } -> "送信待ち (つながったら添付を送ります)"
                            else -> "添付を送信中 ${held.percent}%"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        maxLines = if (item.error == null) 1 else 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        item.text.replace('\n', ' ').ifBlank { filesOnly(item.fileIds.size + item.uploading) },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                if (item.uploading > 0 || (held != null && item.error != null)) {
                    // 本文も添付も返信先も失わずに取りやめる (D-173)
                    TextButton(onClick = { graph.waitingSends.restore(item) }) { Text("入力欄に戻す") }
                } else if (held == null) {
                    TextButton(onClick = { graph.flushOutbox(item.localId) }) { Text("今すぐ送る") }
                    // 画面を離れても取り消しは保存し終える (アプリの scope)
                    TextButton(onClick = { graph.scope.launch { graph.outbox.remove(item.localId) } }) { Text("取り消す") }
                }
            }
        }
        HorizontalDivider()
    }
}
