package com.giracle.android.data

import android.util.Log
import androidx.compose.runtime.Immutable
import com.giracle.android.data.model.*
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.MaybeDeliveredException
import com.giracle.android.data.net.WsClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 1 チャンネル分の履歴。messages は新しい順 (index 0 が最新) */
@Immutable
data class HistoryState(
    val messages: List<Message> = emptyList(),
    val atTop: Boolean = false,
    val atEnd: Boolean = false,
    val loadingOlder: Boolean = false,
    val loadingNewer: Boolean = false,
    /** 初回読み込みが終わったか */
    val loaded: Boolean = false,
    /** 変更の世代。スクロール位置の調整などに使う */
    val version: Int = 0,
    /** 端末に保存していた前回の内容 (表示はするが、開いたらサーバーから取り直す) */
    val fromCache: Boolean = false,
    /** 読んでいる所の前後で取り直した世代 ([version])。画面は、これが変わったら読んでいた行に合わせ直す (D-196)。取り直していなければ 0 */
    val keptPlaceAt: Int = 0,
)

/** 画面に見えている範囲の時刻 (D-196)。[newest] は一番下、[oldest] は一番上、[middle] はその間の発言 */
class ReadingSpan(val newest: String, val middle: String, val oldest: String)

/** ピン留めの変化 ([ChatStore.pinEvents]) */
data class PinEvent(val channelId: String, val messageId: String, val pinned: Boolean)

/** 発言が後から変わった ([ChatStore.revisions])。[text] は直した本文 (短く見せる文)。消されたら null */
data class Revision(val channelId: String, val messageId: String, val text: String?)

/** 起動を速くするため端末に保存する状態のスナップショット */
@kotlinx.serialization.Serializable
data class Snapshot(
    val userId: String,
    val me: User? = null,
    val server: ServerConfig = ServerConfig(),
    val channels: List<Channel> = emptyList(),
    val users: List<User> = emptyList(),
    val roles: List<Role> = emptyList(),
    val customEmoji: List<CustomEmoji> = emptyList(),
    val readTimes: Map<String, String> = emptyMap(),
    val hasNew: Map<String, Boolean> = emptyMap(),
    val inbox: List<InboxItem> = emptyList(),
    val histories: Map<String, List<Message>> = emptyMap(),
    val imageSizes: Map<String, ImageSize> = emptyMap(),
    val muted: List<String> = emptyList(),
    /** チャンネルごとの最後の発言 (ホームの行に出す。履歴を持たないチャンネルの分も残す。D-105) */
    val lastMessages: Map<String, Message> = emptyMap(),
    /** サーバーにまだ届いていない既読 (チャンネル → 時刻)。次の起動で送る (D-197) */
    val pendingReads: Map<String, String> = emptyMap(),
)

/**
 * ホームのチャンネルの行の 2 段目 (D-105)。[sender] は送信者の名前 (自分なら「あなた」、システムメッセージ・まだ分からない人は null)、
 * [text] は 1 行にした本文、[createdAt] は発言の時刻 (サーバーの時刻)
 */
@Immutable
data class LastPreview(val sender: String?, val text: String, val createdAt: String)

/** アプリ内通知 (画面上部のバナーや Android 通知に使う) */
data class InAppNotice(
    val title: String,
    val body: String,
    val channelId: String?,
    val messageId: String?,
    /** 送信者の表示名 (通知を会話の形にするのに使う。分からなければ null) */
    val sender: String? = null,
    /** 送信者の ID (通知に送信者のアイコンを出すのに使う。#26) */
    val senderId: String? = null,
    /** チャンネル名 (分かっていれば。無ければ通知を出すときにストアから探す) */
    val channelName: String? = null,
    /** メッセージの時刻 (サーバーの時刻。分かれば)。別の端末で既読にしたら通知を消すのに使う (#49) */
    val createdAt: String? = null,
    /** 自分へのメンション・返信か。続けて届いたときの鳴らし方を分けるのに使う (D-161) */
    val forMe: Boolean = false,
    /** 添付の写真 (Android 通知に出す。D-189) */
    val photo: NoticePhoto? = null,
)

/** 通知に出す写真。[alone] は、発言がこの写真 1 枚だけのとき (文の「[画像]」は写真に置き換わるので、並べて出さない) */
data class NoticePhoto(val file: FileAttached, val alone: Boolean)

/**
 * ログイン後の状態をすべて持つストア。
 * Web 版の stores/ 以下と WS/ 以下 をまとめたもの。
 *
 * 性能上の工夫:
 * - チャンネルごとに別の StateFlow を持ち、表示中のチャンネルだけが再描画される
 * - ユーザー情報は必要になったときに 1 回だけ取りに行く (同時要求はまとめる)
 * - JSON 解析と状態計算は呼び出し側のディスパッチャ (Default) で行う
 */
class ChatStore(
    private val api: GiracleApi,
    private val ws: WsClient,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
    /** 読み込みの後に WebSocket をつなぐか。プッシュで裏から起きたプロセスではつながない (AppGraph が決める) */
    private val shouldConnect: () -> Boolean = { true },
) {
    val me = MutableStateFlow<User?>(null)
    /** 前回の内容 (スナップショット) を戻したか。読み込みに失敗したとき、画面全体の失敗にせず前回の内容を出す判断に使う (#82) */
    val restoredFromSnapshot = MutableStateFlow(false)
    val serverConfig = MutableStateFlow(ServerConfig())
    val channels = MutableStateFlow<List<Channel>>(emptyList())
    val users = MutableStateFlow<Map<String, User>>(emptyMap())
    val roles = MutableStateFlow<Map<String, Role>>(emptyMap())
    val customEmoji = MutableStateFlow<List<CustomEmoji>>(emptyList())
    val online = MutableStateFlow<Set<String>>(emptySet())
    val hasNew = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val inbox = MutableStateFlow<List<InboxItem>>(emptyList())
    val readTimes = MutableStateFlow<Map<String, String>>(emptyMap())

    /** 「新着」線の位置に使う、チャンネルを開いた時点の既読時刻 */
    val readTimesBefore = MutableStateFlow<Map<String, String>>(emptyMap())
    val imageSizes = MutableStateFlow<Map<String, ImageSize>>(emptyMap())
    val notificationConfig = MutableStateFlow(NotificationConfig())
    val mutedChannels = MutableStateFlow<Set<String>>(emptySet())

    /**
     * サーバーがピン留め (backend #183) に対応しているか。null は未確認。
     * 履歴の応答のメッセージに isPinned が付いていれば対応、付いていなければ非対応と見る (問い合わせを増やさない。D-091)
     */
    val pinSupported = MutableStateFlow<Boolean?>(null)

    /**
     * チャンネルごとの、ピン留めが 1 件以上あるか。チャンネルを開いたときに [refreshHasPins] で調べ、ピン留めの変化で合わせる。
     * 上のバーのピン留め一覧のアイコンを、ピンのあるチャンネルでだけ出すのに使う (D-091)
     */
    val hasPins = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /**
     * 前回の内容 (キャッシュ) を出したまま、サーバーの最新を取り直しているチャンネル。チャンネルの題名の下に「更新中…」を出すため (D-094)。
     * 取り直しが終われば (失敗しても) 外す
     */
    private val _refreshing = MutableStateFlow<Set<String>>(emptySet())
    val refreshing: StateFlow<Set<String>> = _refreshing
    /** チャンネルごとの、ピン留めの変化の回数。[refreshHasPins] が、問い合わせの間に変化があったかを見分けるのに使う */
    private val pinGen = ConcurrentHashMap<String, Int>()

    /** ピン留めの変化 (WebSocket・自分の操作)。開いているピン留め一覧が取り直しに使う */
    private val _pinEvents = MutableSharedFlow<PinEvent>(extraBufferCapacity = 16)
    val pinEvents: SharedFlow<PinEvent> = _pinEvents

    /** 発言が直された・消された (WebSocket・自分の操作)。出してある通知の文を直すのに使う (D-205) */
    private val _revisions = MutableSharedFlow<Revision>(extraBufferCapacity = 64)
    val revisions: SharedFlow<Revision> = _revisions

    /**
     * 引用・リンクの埋め込みのために 1 件ずつ取った発言 (手元の履歴に無かったもの。最近の 200 件)。
     * 直した・消した知らせを受けると、ここも変わる (D-205)
     */
    private val quoted = MutableStateFlow<Map<String, Message>>(emptyMap())

    /** 今分かっている発言 [messageId]。履歴に無ければ [quoted] から。どちらにも無ければ null */
    fun knownMessage(channelId: String, messageId: String): Message? =
        history(channelId).value.messages.firstOrNull { it.id == messageId } ?: quoted.value[messageId]

    /** [knownMessage] の変化。直すと新しい文が、消すと null が届く */
    fun observeMessage(channelId: String, messageId: String): Flow<Message?> =
        combine(history(channelId), quoted) { h, q -> h.messages.firstOrNull { it.id == messageId } ?: q[messageId] }.distinctUntilChanged()

    /** 履歴に無い発言を取り、[observeMessage] に流す。取れなければ何もしない */
    suspend fun fetchQuoted(messageId: String) {
        val m = try { api.message(messageId) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
        // 消した知らせは deletedIds に入れてから quoted を変えるので、取っている間に消されても戻らない ([withoutDeleted] と同じ)
        quoted.update { q -> if (isDeleted(m.id)) q else (q - m.id + (m.id to m)).let { if (it.size > 200) it - it.keys.first() else it } }
    }

    /** 現在開いているチャンネル (通知・既読の判定用) */
    @Volatile var currentChannelId: String? = null
    @Volatile var appInForeground: Boolean = true

    private val _notices = MutableSharedFlow<InAppNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<InAppNotice> = _notices

    /** セッションが無効になった (ログアウトさせる) */
    val sessionExpired = MutableStateFlow(false)
    /** そのときのサーバーの返事 (理由の見分けに使う、D-186) */
    @Volatile var sessionEndBody = ""
        private set
    /** ログインが切れて、書きかけのものを残して終えた (D-186)。送っている途中だったものも、消さずに残してよい */
    @Volatile var endedKeeping = false

    private val histories = ConcurrentHashMap<String, MutableStateFlow<HistoryState>>()
    /**
     * チャンネルごとの最後の発言 (ホームの行に出す。D-105)。サーバーにこれを返す API は無いので、アプリの中で知ったもの
     * (起動時のスナップショット・WebSocket の新着・取った履歴・自分の送信) から作る。手元に何も無ければ null。
     * 行ごとに購読できるよう、チャンネルごとに別の StateFlow にする (新着 1 件で、その行だけが組み直される)
     */
    private val lastMessages = ConcurrentHashMap<String, MutableStateFlow<Message?>>()
    private val historyLocks = ConcurrentHashMap<String, Mutex>()
    private val userRequests = ConcurrentHashMap<String, Job>()
    /** WebSocket 関係の購読をまとめた親。stop() でまとめて止める (ログアウト後に古いストアが動き続けないように) */
    private var wsJob: Job? = null

    fun history(channelId: String): StateFlow<HistoryState> =
        histories.getOrPut(channelId) { MutableStateFlow(HistoryState()) }

    private fun hist(channelId: String) = histories.getOrPut(channelId) { MutableStateFlow(HistoryState()) }
    private fun last(channelId: String) = lastMessages.getOrPut(channelId) { MutableStateFlow(null) }

    /** 消されたと分かった発言か (アプリが動いている間の知らせと [deleteMessage] の成功だけ)。分かると [history] の version が進む */
    fun isDeleted(messageId: String): Boolean = messageId in deletedIds

    /** チャンネルの最後の発言 (分からなければ null)。D-105 */
    fun lastMessage(channelId: String): StateFlow<Message?> = last(channelId)

    /**
     * ホームの行の 2 段目 ([LastPreview])。送信者の名前・本文のメンションなどは、人やチャンネルの情報が届いたら引き直す。
     * 引き直した結果が同じなら流さない (行を組み直さない)
     */
    fun lastPreview(channelId: String): Flow<LastPreview?> =
        combine(last(channelId), users, channels, customEmoji, emojiReady) { m, u, c, e, _ -> m?.let { previewOf(it, me.value?.id, u, c, e) } }
            .distinctUntilChanged()
            // 人の情報が届くたびに、見えている行の数だけ文を作り直すので、メインスレッドの外で作る (レビューの指摘)。
            // 初めの 1 こまは [lastPreviewNow] で出すので、空にならない
            .flowOn(kotlinx.coroutines.Dispatchers.Default)

    /** 標準絵文字の表 (起動時に裏で読む) が読み終わったら、もう一度流す。読む前に作った文の `:<code>` を、読んだ後に絵文字にするため */
    private val emojiReady: Flow<Unit> = kotlinx.coroutines.flow.flow {
        emit(Unit)
        if (Emojis.now() == null) { Emojis.await(); emit(Unit) }
    }

    /**
     * チャンネル [channelId] の、受信箱 ([inbox]) にある自分宛て (メンション・返信) の数。ホームの行のバッジ用 (D-107)。
     * 受信箱の変化のたびに数え直すが、数が同じなら流さない (数の変わった行だけが組み直される)。
     * 問い合わせは足さない。ミュート・未読とは関係なく数える (受信箱の「通知」の行の合計と一致させるため)
     */
    fun mentionCount(channelId: String): Flow<Int> =
        inbox.map { l -> countInbox(l, channelId) }.distinctUntilChanged()

    /** [mentionCount] の今の値 (画面に初めて出すときに、空の 1 こまを挟まないため) */
    fun mentionCountNow(channelId: String): Int = countInbox(inbox.value, channelId)

    private fun countInbox(l: List<InboxItem>, channelId: String): Int {
        var n = 0
        for (i in l) if (i.message.channelId == channelId) n++
        return n
    }

    /** [lastPreview] の今の値 (画面に初めて出すときに、空の 1 こまを挟まないため) */
    fun lastPreviewNow(channelId: String): LastPreview? =
        lastMessages[channelId]?.value?.let { previewOf(it, me.value?.id, users.value, channels.value, customEmoji.value) }

    /**
     * 新しく知った発言 [m] で、最後の発言を進める (WebSocket の新着・自分の送信)。今のものより古ければ変えない。
     * 送信中の仮のもの (D-071) は使わない (失敗すると消えるため。応答か WebSocket で本物が届いたら進む)
     */
    private fun noteLatest(m: Message) {
        if (m.pending || m.id in deletedIds) return
        last(m.channelId).update { cur -> if (cur == null || cur.id == m.id || !isAfter(cur.createdAt, m.createdAt)) m else cur }
        ensureMentioned(m)
    }

    /**
     * 履歴の一覧から、最後の発言を合わせる。最新側まで揃った一覧だけを見る。
     * - 一覧の先頭が今のものより新しい (か同じ) なら、それにする
     * - サーバーから取った一覧 (キャッシュでない) は、今のものより古くても置き換える。ただし今のものが、取りに行く前から持っていたもの
     *   ([before]、同じ実体) のときだけ。離れている間に消されていた場合を直すため。取っている間に届いた新着 (応答には入っていない) で進んでいたら、
     *   応答で戻さない (レビューの指摘。`loadNewer`・`jumpToMessage` は取り直しの控えを使わない)
     * - キャッシュの一覧は、今のものより新しいときだけ使う
     * - 消された発言 ([deletedIds]) は使わない (取っている間に消されたものが、消される前の応答に入っている)
     * 一覧は更新の中で読む (読んでから書くまでに新着が来ても、やり直しで新着の入った一覧を読む)
     */
    private fun syncLast(channelId: String, before: Message?) {
        val flow = histories[channelId] ?: return
        last(channelId).update { cur ->
            val s = flow.value
            val settled = s.loaded && s.atEnd
            val top = if (settled) s.messages.firstOrNull { !it.pending && it.id !in deletedIds } else null
            val fetchedAndUnchanged = settled && !s.fromCache && cur != null && cur === before
            when {
                top == null -> if (fetchedAndUnchanged && s.messages.none { !it.pending }) null else cur
                cur == null -> top
                !isAfter(cur.createdAt, top.createdAt) -> top
                fetchedAndUnchanged -> top
                else -> cur
            }
        }
        lastMessages[channelId]?.value?.let(::ensureMentioned)
    }

    /**
     * 消された発言の id (最近の 500 件だけ、チャンネルをまたいで 1 つ)。取っている間に消された発言が、消される前の応答から
     * 最後の発言 (D-105) にも履歴の一覧 (D-120) にも戻らないようにする。
     * 応答に入りうるのは、取りに行って応答が返るまでの間 (数百ミリ秒) に消されたものだけなので、古いものは忘れてよい。
     * 消された発言は二度と応答に入らないので、覚えすぎても取り違えは起きない (覚える数の上限は、メモリのためだけ)
     */
    private val deletedIds: MutableSet<String> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 500
        }),
    )

    /** 最後の発言の送信者・本文でメンションされた人を取りに行く (ホームの行で名前を出すため) */
    private fun ensureMentioned(m: Message) {
        ensureUser(m.userId)
        if (m.content.contains("@<")) MENTION.findAll(m.content).forEach { ensureUser(it.groupValues[1]) }
    }
    /**
     * 取った応答 [this] から、消された発言 ([deletedIds]) を除く (D-120)。削除の知らせは、一覧から消す前に [deletedIds] に入れるので、
     * 一覧を作る `update` の中で呼べば、知らせが応答の前でも後でも消えたものが戻らない (後なら、知らせの `update` が一覧から消す)
     */
    private fun List<Message>.withoutDeleted(): List<Message> = if (deletedIds.isEmpty()) this else filter { it.id !in deletedIds }

    private fun lock(channelId: String) = historyLocks.getOrPut(channelId) { Mutex() }

    /**
     * 履歴を取り直している間に届いた新着 (送信の応答・WebSocket)。取り直しの結果は、取りに行った時点の内容なので、
     * その後に届いたものを含まない。以前は結果で一覧を置き換え、間に届いたものが消えていた。
     * 再同期の取り直しの間は「キャッシュから」の印で [addMessage] が足さないので、なおさら見えなくなった (#84)
     */
    private val arrivedWhileFetching = java.util.concurrent.ConcurrentHashMap<String, MutableList<Message>>()

    /** 取り直しの間に届いた新着を控え始める */
    private fun beginFetch(channelId: String) { arrivedWhileFetching[channelId] = java.util.Collections.synchronizedList(mutableListOf()) }

    /**
     * 取り直しの結果を一覧に入れ、控えを終える。最新側まで取れた結果なら、間に届いた新着のうち一覧に無いものを先頭 (新しい側) に足す。
     * 先に結果を入れてから控えを外す。逆の順だと、外してから入れるまでの間に届いた新着が、古い一覧に足されて結果で上書きされる (#84 のレビュー)
     */
    private fun applyFetched(channelId: String, flow: MutableStateFlow<HistoryState>, state: HistoryState, before: Message?) {
        // 送信中の仮のもの (D-071) は、最新側まで取れた結果なら先頭に残す。応答が来たら本物に置き換わる
        // ただし、結果に本物がもう入っていたら (つなぎ直しの取り直しで、応答より先にサーバーの保存が見えた) 外す。
        // 外さないと、応答が返るまで二重に見える (#118 のレビュー)。突き合わせるのは前の一覧に無かったものだけ
        // (前からある昔の同じ本文、例えば「ok」と取り違えないため)
        flow.update { old ->
            val fetched = state.copy(messages = state.messages.withoutDeleted())
            val pend = if (fetched.atEnd) old.messages.filter { it.pending } else emptyList()
            val oldIds = if (pend.isEmpty()) emptySet() else old.messages.mapTo(HashSet()) { it.id }
            val left = withoutConfirmed(pend, fetched.messages.filter { it.id !in oldIds })
            withInFlight(channelId, pend, if (left.isEmpty()) fetched else fetched.copy(messages = left + fetched.messages))
        }
        dropFinished(channelId, flow)
        if (state.atEnd) {
            flow.update { s ->
                // 控えは更新の中で読む (間に削除の知らせが来たら、やり直しで最新の控えを読む)
                val arrived = arrivedWhileFetching[channelId]?.let { synchronized(it) { it.toList() } }.orEmpty()
                val ids = s.messages.mapTo(HashSet()) { it.id }
                val extra = arrived.filter { it.id !in ids }.distinctBy { it.id }
                if (extra.isEmpty()) s else {
                    // 間に一覧へ直接入った新着もあるので、先頭に付けるだけでなく作成時刻で並べる (同じ時刻は今の順を保つ)。
                    // 仮のものは端末の時計の時刻なので並べる対象にせず、先頭に置いたままにする
                    val (pend, rest) = s.messages.partition { it.pending }
                    val sorted = (extra + rest).sortedByDescending { it.createdAt }
                    // 控えに入った本物が、先頭に残した仮のものと同じ送信なら、仮のものを外す
                    s.copy(messages = withoutConfirmed(pend, extra) + sorted, version = s.version + 1)
                }
            }
        }
        arrivedWhileFetching.remove(channelId)
        syncLast(channelId, before)
    }

    // ------------------------------------------------------------------
    // 初期読み込み
    // ------------------------------------------------------------------

    /** ログイン直後・起動時に呼ぶ。Web 版 InitLoad と同じものを並列に取る */
    suspend fun initialLoad(userId: String) = coroutineScope {
        Log.i(SYNC_TAG, "initialLoad: start t=${android.os.SystemClock.uptimeMillis()}")
        // 受信の購読を読み込みより前に始め、読み込みの間に届いた知らせは、結果を当て終えてから当てる (#244、D-127)
        startReceiving()
        holdingFrames {
        val since = readSeq.get()
        val reads = async { flushReads() }
        val tasks = listOf(
            async { me.value = api.userInfo(userId).also { putUser(it) } },
            async { serverConfig.value = api.serverConfig() },
            async { channels.value = api.channelList() },
            async { roles.value = api.roles().associateBy { it.id } },
            async {
                val flushed = reads.await()
                val rt = api.readTimes().associate { it.channelId to it.readTime }
                applyReadTimes(rt, since, flushed)
                readTimesBefore.value = rt + flushed.left.filter { (ch, t) -> isNewer(t, rt[ch]) }
            },
            async { val flushed = reads.await(); applyHasNew(api.hasNew(), since, flushed) },
            async { applyInbox(api.inbox()) },
            async { customEmoji.value = api.customEmoji() },
            async { runCatching { notificationConfig.value = api.notificationConfig() } },
            async { runCatching { fetchMuted() } },
        )
        tasks.awaitAll()
        }
        refreshUsers()
        Log.i(SYNC_TAG, "initialLoad: end t=${android.os.SystemClock.uptimeMillis()}")
        startWs()
    }

    /**
     * 読み込み ([initialLoad]・[resync] の問い合わせ) の最中の数。0 でない間は、届いた知らせを当てずに止めておく (#244、D-127)。
     * 読み込みの結果は、サーバーが読んだ時点の内容で丸ごと置き換えるので、最中に当てた知らせは結果に上書きされて消えうる。
     * 止めた知らせは、結果を当て終えてから届いた順に当てる (結果に入っていた分を重ねて当てても、受信箱・履歴は ID で重ならない)
     */
    private val loadsInFlight = MutableStateFlow(0)

    private suspend inline fun <T> holdingFrames(block: () -> T): T {
        loadsInFlight.update { it + 1 }
        try {
            return block()
        } finally {
            // 失敗しても開ける。止めたままにすると知らせが溜まり、受信 (WsClient の受け取り) が詰まる
            loadsInFlight.update { it - 1 }
        }
    }

    /**
     * 受信の購読を始める (1 回だけ。[stop] で止める)。[initialLoad] の始めに呼ぶ。
     * 以前は読み込みの成功の後 ([startWs]) に始めており、保存済みのセッションでの起動 (WebSocket は前面に来たときに
     * 読み込みと並べて始まる) では、つながってから読み込みが終わるまでに届いた知らせが捨てられ、未読の印・受信箱に出なかった (#244)
     */
    @Synchronized
    private fun startReceiving() {
        if (wsJob != null) return
        val job = SupervisorJob(scope.coroutineContext[Job])
        wsJob = job
        val s = CoroutineScope(scope.coroutineContext + job)
        // 受信の購読が始まったこと。これより前に届いた知らせは、誰にも渡らずに捨てられる ([refreshAfterFirstConnect])
        val framesReady = CompletableDeferred<Unit>()
        s.launch {
            ws.frames.onSubscription {
                // 手がかり: 購読を始めたときに既につながっていたら、その間の知らせは捨てられている (残る抜け、D-127)
                Log.i(SYNC_TAG, "frames: subscribed ws=${ws.state.value}")
                framesReady.complete(Unit)
            }.collect {
                loadsInFlight.first { n -> n == 0 }
                runCatching { handle(it) }.onFailure { e -> Log.w(TAG, "ws handle", e) }
            }
        }
        // 受信が効き始めたら (購読を始めていて、つながった)、それより前に取り終えていた履歴を扱う (D-124)。
        // 購読を読み込みより前に始めたので、読み込みの成功を待たずに見る (つながった後に取り終えた履歴は、知らせが止めてあるだけで抜けない)
        s.launch {
            framesReady.await()
            ws.state.first { it == WsClient.State.Connected }
            refreshAfterFirstConnect()
        }
    }

    /** [startWs] の購読を始めたか */
    private var wsWatching = false

    private fun startWs() {
        startReceiving()
        val s = synchronized(this) {
            if (wsWatching) null else { wsWatching = true; CoroutineScope(scope.coroutineContext + wsJob!!) }
        }
        if (s != null) {
            s.launch {
                var last = ws.reconnects.value
                ws.reconnects.collect { n -> if (n != last) { last = n; resync() } }
            }
            s.launch {
                ws.state.collect { s ->
                    if (s == WsClient.State.Connected) runCatching { online.value = api.onlineUsers().toSet() }
                    if (s == WsClient.State.AuthError) checkSession()
                }
            }
        }
        if (shouldConnect()) ws.start()
    }

    /** ログインが無効だと分かった。[body] はサーバーの返事 */
    internal fun expire(body: String = "") { sessionEndBody = body; sessionExpired.value = true }

    /** WS エラー時と、使っている途中の問い合わせが 401 のとき (D-190)、トークンが本当に無効か確かめる */
    internal suspend fun checkSession() {
        try {
            api.verifyToken()
        } catch (e: ApiException) {
            if (e.isUnauthorized) expire(e.body)
        } catch (_: Exception) {
        }
    }

    /** 再接続後の再同期 (Web 版 resyncAfterReconnect と同等) */
    internal suspend fun resync() {
        val uid = me.value?.id ?: return
        try {
            // 最中に届いた知らせは、結果を当ててから当てる (結果で上書きされて消えないように。D-127)
            holdingFrames { initialLoadNoWs(uid) }
            refreshUsers()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "resync: reload failed", e)
        }
        // 切れていた間の投稿が抜けているかもしれないので、どのチャンネルも「キャッシュから」の印を付け、開いたときに取り直す。
        // 開いていないチャンネルも、最新側の履歴は捨てずに残す。次に開いたとき、取り直しを待たずにすぐ出すため
        // (起動時のスナップショットの復元と同じ扱い。docs/UI_PRINCIPLES.md の C-2、P-1、D-047)。
        // 以前は捨てており、つなぎ直した後に開くと、中央の回転アイコンで取り直しを待たされた。
        // 最新側に揃っていない (古い側を読んでいた) 履歴は、続きを読む位置が分からなくなるので捨てる。
        // 開いているチャンネルは、取り直すまで今の表示を残す (fromCache にすると openChannel が取り直す)。
        // 離れた所を読んでいれば、読んでいる所の前後を取り直して、画面をそこに留める (D-196)。
        // 取り直しに失敗しても、表示はそのまま残り、次に開いたときに取り直す。
        // 以前は表示を空にしてから取り直しており、失敗すると例外が購読の外まで抜けてアプリが落ちていた
        val current = currentChannelId
        val others = histories.keys.count { it != current }
        for ((id, flow) in histories) {
            if (id != current) flow.update(::keepAsCache)
        }
        if (current != null) {
            histories[current]?.update { if (it.loaded) it.copy(fromCache = true) else it }
            try {
                openChannel(current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "resync: reopen failed", e)
            }
        }
        // 手がかり: つなぎ直した後に、どのチャンネルの履歴をどう扱ったか。e2e はこの行で再同期の終わりを待つ (D-046)
        Log.i(SYNC_TAG, "resync: current=$current others=$others kept=${histories.count { (id, f) -> id != current && f.value.loaded }}")
    }

    /**
     * 受信 (WebSocket) が最初に効き始めた (つながっていて、知らせの購読も始まった) ときに 1 回だけ呼ぶ (#242、D-124)。
     * それより前に取り終えていた履歴は、取った後から今までに届いた発言が抜けているかもしれない (WebSocket では届かない)。
     * 以前は、つなぎ直し ([resync]) でだけ取り直しており、最初の接続の前に開いたチャンネルは、開き直すまで新着が出なかった。
     *
     * 取り直しを増やさないよう、抜けがありうる履歴だけを扱う:
     * - 今取っている最中の履歴は扱わない。終わるのはこの後で、この後に届いた発言は取得中の控え ([arrivedWhileFetching]) に入る。
     *   ふだんの起動 (前回のチャンネルを、読み込みと並べて取り直す) はこの形で、問い合わせを足さない
     * - 開いているチャンネルは、最新側まで取り終えていれば取り直す。古い側を読んでいるなら、新しい側は後で続きを読むときに取るので扱わない
     * - 開いていないチャンネルは、その場では取らず「キャッシュから」の印を付ける ([keepAsCache])。開いたときに取り直す
     */
    private suspend fun refreshAfterFirstConnect() {
        val current = currentChannelId
        var marked = 0
        for ((id, flow) in histories) {
            if (id == current || arrivedWhileFetching.containsKey(id) || !flow.value.loaded || flow.value.fromCache) continue
            flow.update(::keepAsCache)
            marked++
        }
        var refetch = false
        if (current != null && !arrivedWhileFetching.containsKey(current)) {
            val h = histories[current]?.value
            if (h != null && h.loaded && (h.fromCache || h.atEnd)) {
                refetch = true
                histories[current]?.update { if (it.loaded) it.copy(fromCache = true) else it }
                try {
                    openChannel(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "first connect: reopen failed", e)
                }
            }
        }
        // 手がかり: ふだんの起動で取り直しが増えていないか (refetch=false が多いはず)。e2e のログで読む
        Log.i(SYNC_TAG, "firstConnect: current=$current refetch=$refetch marked=$marked")
    }

    /** 再接続の後、開いていないチャンネルの履歴を、件数を抑えて「キャッシュから」として残す ([resync]) */
    private fun keepAsCache(s: HistoryState): HistoryState =
        if (s.loaded && s.atEnd && s.messages.isNotEmpty()) {
            HistoryState(
                messages = s.messages.take(KEEP_WHEN_LEFT), atTop = s.atTop && s.messages.size <= KEEP_WHEN_LEFT, atEnd = true,
                loaded = true, version = s.version + 1, fromCache = true,
            )
        } else {
            HistoryState(version = s.version + 1)
        }

    private suspend fun initialLoadNoWs(userId: String) = coroutineScope {
        val since = readSeq.get()
        val reads = async { flushReads() }
        listOf(
            async { me.value = api.userInfo(userId).also { putUser(it) } },
            async { channels.value = api.channelList() },
            async { val flushed = reads.await(); applyReadTimes(api.readTimes().associate { it.channelId to it.readTime }, since, flushed) },
            async { val flushed = reads.await(); applyHasNew(api.hasNew(), since, flushed) },
            async { applyInbox(api.inbox()) },
        ).awaitAll()
    }

    /** 保存用のスナップショット。履歴は各チャンネルの最新 [perChannel] 件だけ */
    fun snapshot(perChannel: Int = 40): Snapshot? {
        val u = me.value ?: return null
        val hs = histories.mapNotNull { (id, f) ->
            val v = f.value
            // 送信中の仮のもの (D-071) は保存しない (次の起動でサーバーに無いものが残るため)
            val msgs = v.messages.filterNot { it.pending }
            if (v.loaded && v.atEnd && msgs.isNotEmpty()) id to msgs.take(perChannel) else null
        }.toMap()
        // 最後の発言は、行に出す分だけ残す (URL のプレビュー・リアクションは使わないので外す)
        val lasts = lastMessages.mapNotNull { (id, f) -> f.value?.let { id to it.copy(urlPreviews = emptyList(), reactionSummary = emptyList()) } }.toMap()
        val needUsers = HashSet<String>().apply {
            hs.values.forEach { l -> l.forEach { add(it.userId) } }
            inbox.value.forEach { add(it.message.userId) }
            lasts.values.forEach { m -> add(m.userId); MENTION.findAll(m.content).forEach { add(it.groupValues[1]) } }
        }
        val fileIds = hs.values.flatMap { l -> l.flatMap { m -> m.files.map { it.id } } }.toSet()
        return Snapshot(
            userId = u.id, me = u, server = serverConfig.value, channels = channels.value,
            // 名前の無い人 (いなかった人) は保存しない。次の起動で確かめ直す (D-198)
            users = users.value.values.filter { it.id in needUsers && it.name != null },
            roles = roles.value.values.toList(), customEmoji = customEmoji.value,
            readTimes = readTimes.value, hasNew = hasNew.value, inbox = inbox.value.take(50),
            histories = hs, imageSizes = imageSizes.value.filterKeys { it in fileIds },
            muted = mutedChannels.value.toList(), lastMessages = lasts, pendingReads = pendingReads.toMap(),
        )
    }

    /** 前回のスナップショットを反映する (サーバーからの読み込みが終わる前の仮表示) */
    fun restore(s: Snapshot) {
        if (me.value != null) return
        Log.i(SYNC_TAG, "restore: histories=${s.histories.size}")
        restoredFromSnapshot.value = true
        me.value = s.me
        serverConfig.value = s.server
        channels.value = s.channels
        // 前の版は、サーバーの一時的な失敗でも「不明なユーザー」として保存していた。戻さずに取り直す (D-198)
        val (known, unknown) = s.users.partition { it.name != null }
        users.value = known.associateBy { it.id }
        missingUsers += unknown.map { it.id }
        roles.value = s.roles.associateBy { it.id }
        customEmoji.value = s.customEmoji
        readTimes.value = s.readTimes
        readTimesBefore.value = s.readTimes
        s.pendingReads.forEach { (ch, t) -> pendingReads.putIfAbsent(ch, t) }
        hasNew.value = s.hasNew
        inbox.value = s.inbox
        imageSizes.value = s.imageSizes
        mutedChannels.value = s.muted.toSet()
        // 保存した履歴には WebSocket の新着 (isPinned が付かない) も混ざるので、付いたものが 1 件でもあれば対応と見る。
        // 付いたものが無くても非対応とは決めない (古い版のアプリが保存したものかもしれない)。開いて取り直せば決まる
        if (s.histories.values.any { l -> l.any { it.isPinned != null } }) pinSupported.value = true
        for ((id, m) in s.lastMessages) last(id).value = m
        for ((id, msgs) in s.histories) {
            hist(id).value = HistoryState(messages = msgs, atTop = false, atEnd = true, loaded = true, fromCache = true)
            syncLast(id, before = null)
        }
    }

    fun stop() {
        ws.stop()
        // 次にログインした人の既読として送らないように (D-197)
        readJob.cancel()
        userJob.cancel()
        synchronized(this) {
            wsJob?.cancel()
            wsJob = null
            wsWatching = false
        }
    }

    // ------------------------------------------------------------------
    // ユーザー
    // ------------------------------------------------------------------

    fun putUser(u: User) = users.update { it + (u.id to u) }

    /**
     * 未取得ならバックグラウンドで取りに行く。同じ ID の同時要求は 1 回にまとめる。
     * 「いない人」とするのはサーバーがそう答えたときだけ。ほかの失敗 (回線・5xx・429・401) は覚えておき、まとめて取り直す ([refreshUsers]、D-198)
     */
    fun ensureUser(userId: String) {
        if (userId == "SYSTEM" || users.value.containsKey(userId) || userRequests.containsKey(userId)) return
        if (userId in missingUsers) { retryMissingUsers(); return }
        userRequests[userId] = scope.launch {
            try {
                fetchUser(userId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                missingUsers += userId
                retryMissingUsers()
            } finally {
                userRequests.remove(userId)
            }
        }
    }

    /** 1 人分を取る。サーバーが「いない」と答えたら、名前の無い人として置く (また聞かないため)。ほかの失敗は投げる */
    private suspend fun fetchUser(userId: String) {
        try {
            putUser(api.userInfo(userId, bulk = true))
        } catch (e: ApiException) {
            // 中継の 404 と見分けるため、本文も見る
            if (e.code != 404 || "User not found" !in e.body) throw e
            putUser(User(id = userId, name = null, isDeleted = true))
        }
    }

    /** 名前などが古いかもしれない人 (端末から戻した人・つなぎ直す前に取った人)。[syncUsers] で新しくしたら外す (D-198) */
    private val staleUsers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 取れなかった人。取れるまで表には入れない (D-198) */
    private val missingUsers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val userJob = SupervisorJob(scope.coroutineContext[Job])
    private var userSync: Job? = null
    @Volatile private var lastUserSync: Long? = null
    /** 人の情報を取り直す間隔。テストで縮めるために書き換えられる */
    internal var userSyncTimes = UserSyncTimes()

    /** [minInterval] は取り直しどうしの間 (電波が不安定でつなぎ直しを繰り返しても問い合わせを増やさない)、[retries] は失敗したときの待ち、[page] は [FAST_USER_PAGES] より後のページの間 */
    internal class UserSyncTimes(val minInterval: Long = 60_000, val retries: List<Long> = listOf(5_000, 30_000, 120_000), val page: Long = 10_000)

    /** 切れていた間に変わったかもしれない人の情報を、裏でまとめて取り直す (起動・つなぎ直しの読み込みの後に呼ぶ。D-198) */
    private fun refreshUsers() {
        staleUsers += users.value.values.filter { !it.isDeleted && it.id != me.value?.id }.map { it.id }
        val wait = lastUserSync?.let { it + userSyncTimes.minInterval - android.os.SystemClock.elapsedRealtime() } ?: 0
        startUserSync(listOf(wait.coerceAtLeast(0)) + userSyncTimes.retries, restart = true)
    }

    private fun retryMissingUsers() = startUserSync(userSyncTimes.retries, restart = false)

    @Synchronized
    private fun startUserSync(waits: List<Long>, restart: Boolean) {
        if (!restart && userSync?.isActive == true) return
        userSync?.cancel()
        userSync = scope.launch(userJob) {
            for (wait in waits) {
                delay(wait)
                try {
                    syncUsers()
                    if (missingUsers.isEmpty()) return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "syncUsers", e)
                    // ログインが無効・回数制限。続けて聞いても通らない
                    if (e is ApiException && (e.isUnauthorized || e.code == 429)) return@launch
                }
            }
        }
    }

    /**
     * [staleUsers] と [missingUsers] を、`user/list` (1 回 50 人、登録順) で取り直す。全員そろったら途中でやめる。
     * 1 人ずつ聞かないのは、回数制限 (60 秒 200 回) を超えるとサーバーがログインを消すため
     */
    private suspend fun syncUsers() {
        var cursor: String? = null
        var page = 0
        while (staleUsers.isNotEmpty() || missingUsers.isNotEmpty()) {
            if (page++ >= FAST_USER_PAGES) delay(userSyncTimes.page)
            val before = users.value
            val got = api.userList(length = USER_PAGE, cursorUserId = cursor)
            users.update { cur ->
                // 聞いている間に知らせなどで変わった人は、そちらのほうが新しい。変わっていなければ書き換えない (画面を組み直さない)
                val changed = got.filter { cur[it.id] === before[it.id] && cur[it.id] != it }
                if (changed.isEmpty()) cur else cur + changed.associateBy { it.id }
            }
            got.forEach { staleUsers -= it.id; missingUsers -= it.id }
            if (got.size < USER_PAGE) break
            cursor = got.last().id
        }
        // 残りは、離れている間に削除された人 (一覧に出ない)。名前は今のまま残す
        staleUsers.clear()
        lastUserSync = android.os.SystemClock.elapsedRealtime()
        // 名前を知らない人だけは、1 人ずつ聞く
        for (id in missingUsers.toList()) {
            if (id !in users.value) fetchUser(id)
            missingUsers -= id
        }
    }

    fun roleOf(user: User?): List<Role> = user?.roleLink?.mapNotNull { roles.value[it.roleId] } ?: emptyList()

    /** 自分がその権限を持つか (manageServer は全権限を含む) */
    fun can(term: String): Boolean {
        val rs = roleOf(me.value)
        return rs.any { r ->
            r.manageServer || when (term) {
                "manageChannel" -> r.manageChannel
                "manageRole" -> r.manageRole
                "manageUser" -> r.manageUser
                "manageEmoji" -> r.manageEmoji
                else -> false
            }
        }
    }

    // ------------------------------------------------------------------
    // 履歴
    // ------------------------------------------------------------------

    /**
     * 開いている画面が、今どこを読んでいるかを答える (D-196)。最新を見ている・まだ位置を合わせていないときは null。
     * 取り直しは画面の外 (つなぎ直し) から始まり、待つ間にも動かせるので、値ではなく、その時々に聞く
     */
    private class PlaceReader(val channelId: String, val read: () -> ReadingSpan?)
    @Volatile private var placeReader: PlaceReader? = null

    /** 画面が読んでいる所を答え始める。返り値を呼ぶとやめる */
    fun observePlace(channelId: String, read: () -> ReadingSpan?): () -> Unit {
        val r = PlaceReader(channelId, read)
        placeReader = r
        return { if (placeReader === r) placeReader = null }
    }

    private fun placeIn(channelId: String): ReadingSpan? = placeReader?.takeIf { it.channelId == channelId }?.read?.invoke()

    /** [span] の見えている範囲が、取った一覧にすべて入っているか。消された発言でも分かるよう、時刻で比べる */
    private fun HistoryState.covers(span: ReadingSpan): Boolean {
        val top = messages.lastOrNull() ?: return true
        return (atTop || !isAfter(top.createdAt, span.oldest)) && (atEnd || !isAfter(span.newest, messages.first().createdAt))
    }

    /**
     * 前回の内容を出しているチャンネルを取り直す (D-196)。離れた所を読んでいれば、既読の時刻ではなく、読んでいる所の前後を取る。
     * 待つ間に別の所へ動いていたら、そこを取り直す (動かし続けていても終わるよう、回数を限る)
     */
    private suspend fun fetchForReader(channelId: String, version: () -> Int): HistoryState {
        var tries = 0
        while (true) {
            val from = placeIn(channelId)
            val state = fetchAround(channelId, from?.middle ?: readTimes.value[channelId]?.takeIf { it.isNotEmpty() }, version())
            val now = placeIn(channelId)
            val fits = if (now == null) from == null || state.atEnd else state.covers(now)
            if (fits || ++tries >= MAX_PLACE_TRIES) return if (now == null) state else state.copy(keptPlaceAt = state.version)
        }
    }

    /**
     * 最新側まで取らなかったとき、チャンネルの最後の発言だけを確かめる (D-196)。
     * 離れている間に届いた新着を「最新へ」のボタンとホームの行に出すため。失敗しても、読むことは続けられる
     */
    private suspend fun refreshLast(channelId: String, before: Message?) {
        val top = try {
            api.history(channelId, fetchLength = 1, direction = "older").history.firstOrNull() ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "refreshLast failed", e)
            return
        }
        // 待つ間に届いた新着で進んでいたら戻さない。進んでいなければ、消されて古くなった場合も置き換える ([syncLast] と同じ)
        last(channelId).update { cur -> if (top.id in deletedIds || (cur != null && cur !== before && isAfter(cur.createdAt, top.createdAt))) cur else top }
        ensureMentioned(top)
    }

    /**
     * チャンネルを開く。未読み込みなら既読位置の周りを取得する。
     * 既読位置より古い側と新しい側を並べて取る (1 往復、D-096)。
     */
    suspend fun openChannel(channelId: String) {
        currentChannelId = channelId
        readTimesBefore.update { it + (channelId to (readTimes.value[channelId] ?: "")) }
        val flow = hist(channelId)
        if (flow.value.loaded && !flow.value.fromCache) return
        // 続きを読む操作を待たせないよう、履歴の鍵を離してから確かめる
        var checkLast: (suspend () -> Unit)? = null
        lock(channelId).withLock {
            if (flow.value.loaded && !flow.value.fromCache) return
            beginFetch(channelId)
            val before = lastMessages[channelId]?.value
            // 手がかり: 開いてから最新が出るまでの往復 (D-094)。e2e の slowLoad のログで読む
            val t0 = android.os.SystemClock.uptimeMillis()
            val cached = flow.value.loaded && flow.value.fromCache
            Log.i(SYNC_TAG, "openChannel: fetch start t=$t0 cached=$cached")
            if (cached) _refreshing.update { it + channelId }
            try {
                val readTime = readTimes.value[channelId]?.takeIf { it.isNotEmpty() }
                val state = if (cached) fetchForReader(channelId) { flow.value.version + 1 } else fetchAround(channelId, readTime, flow.value.version + 1)
                applyFetched(channelId, flow, state, before)
                Log.i(SYNC_TAG, "openChannel: fetch end ms=${android.os.SystemClock.uptimeMillis() - t0} requests=${if (readTime == null) 1 else 2} parallel=true keptPlace=${state.keptPlaceAt != 0}")
                if (state.keptPlaceAt != 0 && !state.atEnd) checkLast = { refreshLast(channelId, before) }
                flow.value.messages.asSequence().map { it.userId }.distinct().forEach(::ensureUser)
            } finally {
                arrivedWhileFetching.remove(channelId)
                if (cached) _refreshing.update { it - channelId }
            }
        }
        checkLast?.invoke()
    }

    /**
     * 開いているチャンネルが前回の内容 (キャッシュ) のままなら取り直す。圏外で起動して取り直せなかったチャンネルを、
     * つながって読み込みが済んだ後に最新にする (#82)。失敗しても表示は残す
     */
    suspend fun refreshOpenChannel() {
        val current = currentChannelId ?: return
        if (histories[current]?.value?.fromCache != true) return
        try {
            openChannel(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "refreshOpenChannel failed", e)
        }
    }

    /**
     * [readTime] の前後を取って一覧の状態にする ([openChannel] と [jumpToUnreadStart])。
     * 既読の時刻から古い側と新しい側を並べて取り、1 往復にする (D-096)。サーバーは古い側を「時刻以前」、
     * 新しい側を「時刻以後」で取るので、既読の時刻ちょうどのものは両方に入る (id で重ねない)。
     * 既読の時刻が無ければ最新から古い側だけを取る (最新まで入るので新しい側は要らない)
     */
    private suspend fun fetchAround(channelId: String, readTime: String?, version: Int): HistoryState {
        val (r, newer) = coroutineScope {
            val older = async { api.history(channelId, messageTimeFrom = readTime, fetchLength = 30, direction = "older") }
            val newer = readTime?.let { async { api.history(channelId, messageTimeFrom = it, fetchLength = 30, direction = "newer") } }
            older.await() to newer?.await()
        }
        mergeSizes(r.imageDimensions)
        notePinSupport(r.history)
        var state = HistoryState(messages = r.history, atTop = r.atTop, atEnd = r.atEnd, loaded = true, version = version)
        // 最新まで届いたかは新しい側で決める (2 つの問い合わせの間に届いたものも新しい側に入る)。
        // 古い側が空 (既読の時刻より前に何も無い) でも、新しい側を出す (直す前は古い側が空だと新しい側を取らなかった)
        if (newer != null) {
            mergeSizes(newer.imageDimensions)
            notePinSupport(newer.history)
            state = state.copy(messages = mergeNewer(state.messages, newer.history), atEnd = newer.atEnd)
        }
        return state
    }

    /**
     * 未読の始まり (開いた時点の既読の時刻、[readTimesBefore]) の前後を読み込み直す (「未読の始まりへ」のボタン。
     * 未読の始まりが読み込んだ範囲の外にあるとき。D-150)。既読の時刻が無ければ何もしない
     */
    suspend fun jumpToUnreadStart(channelId: String) {
        val readTime = readTimesBefore.value[channelId]?.takeIf { it.isNotEmpty() } ?: return
        val flow = hist(channelId)
        lock(channelId).withLock {
            beginFetch(channelId)
            val before = lastMessages[channelId]?.value
            try {
                val state = fetchAround(channelId, readTime, flow.value.version + 1)
                applyFetched(channelId, flow, state, before)
                flow.value.messages.asSequence().map { it.userId }.distinct().forEach(::ensureUser)
            } finally {
                arrivedWhileFetching.remove(channelId)
            }
        }
    }

    /** 最新位置から読み込み直す (「最新へ移動」ボタン) */
    suspend fun jumpToLatest(channelId: String) {
        val flow = hist(channelId)
        lock(channelId).withLock {
            beginFetch(channelId)
            val before = lastMessages[channelId]?.value
            try {
                val r = api.history(channelId, fetchLength = 30, direction = "older")
                mergeSizes(r.imageDimensions)
                notePinSupport(r.history)
                applyFetched(channelId, flow, HistoryState(messages = r.history, atTop = r.atTop, atEnd = r.atEnd, loaded = true, version = flow.value.version + 1), before)
                flow.value.messages.asSequence().map { it.userId }.distinct().forEach(::ensureUser)
            } finally {
                arrivedWhileFetching.remove(channelId)
            }
        }
    }

    /** 指定メッセージの周辺を読み込む (メッセージリンク・通知から飛ぶとき)。見つかれば true */
    suspend fun jumpToMessage(channelId: String, messageId: String): Boolean {
        val flow = hist(channelId)
        if (flow.value.messages.any { it.id == messageId }) return true
        return lock(channelId).withLock {
            val before = lastMessages[channelId]?.value
            try {
                val older = api.history(channelId, messageIdFrom = messageId, fetchLength = 30, direction = "older")
                val newer = api.history(channelId, messageIdFrom = messageId, fetchLength = 30, direction = "newer")
                mergeSizes(older.imageDimensions); mergeSizes(newer.imageDimensions)
                notePinSupport(older.history + newer.history)
                flow.update { cur ->
                    withInFlight(
                        channelId, emptyList(),
                        HistoryState(
                            messages = mergeNewer(older.history, newer.history).withoutDeleted(),
                            atTop = older.atTop, atEnd = newer.atEnd, loaded = true, version = cur.version + 1,
                        ),
                    )
                }
                dropFinished(channelId, flow)
                syncLast(channelId, before)
                flow.value.messages.forEach { ensureUser(it.userId) }
                flow.value.messages.any { it.id == messageId }
            } catch (e: ApiException) {
                false
            }
            // 通信の失敗 (圏外など) は呼び出し側に投げる。「削除された」とは別の案内を出すため
        }
    }

    suspend fun loadOlder(channelId: String) {
        val flow = hist(channelId)
        val s = flow.value
        // キャッシュの続きは読まない (取り直しで別の範囲に差し替わり、つなぐと抜けができるため)
        if (!s.loaded || s.atTop || s.loadingOlder || s.fromCache) return
        val oldest = s.messages.lastOrNull() ?: return
        flow.update { it.copy(loadingOlder = true) }
        lock(channelId).withLock {
            // ロックを待つ間に取り直しで差し替わっていたら、続きを読まない
            if (flow.value.fromCache || flow.value.messages.lastOrNull()?.id != oldest.id) {
                flow.update { it.copy(loadingOlder = false) }
                return
            }
            try {
                val r = api.history(channelId, messageIdFrom = oldest.id, fetchLength = 30, direction = "older")
                mergeSizes(r.imageDimensions)
                notePinSupport(r.history)
                flow.update { cur ->
                    val merged = mergeOlder(cur.messages, r.history.withoutDeleted())
                    // メモリを抑えるため、極端に長くなったら新しい側を捨てる
                    if (merged.size > MAX_IN_MEMORY) cur.copy(messages = merged.takeLast(KEEP_AFTER_TRIM), atTop = r.atTop, atEnd = false, loadingOlder = false, version = cur.version + 1)
                    else cur.copy(messages = merged, atTop = r.atTop, loadingOlder = false, version = cur.version + 1)
                }
                r.history.forEach { ensureUser(it.userId) }
            } catch (e: Exception) {
                flow.update { it.copy(loadingOlder = false) }
                throw e
            }
        }
    }

    suspend fun loadNewer(channelId: String) {
        val flow = hist(channelId)
        val s = flow.value
        if (!s.loaded || s.atEnd || s.loadingNewer || s.fromCache) return
        // 送信中の仮のもの (D-071) の id はサーバーに無いので、続きの起点にしない
        val newest = s.messages.firstOrNull { !it.pending } ?: return
        flow.update { it.copy(loadingNewer = true) }
        lock(channelId).withLock {
            if (flow.value.fromCache || flow.value.messages.firstOrNull { !it.pending }?.id != newest.id) {
                flow.update { it.copy(loadingNewer = false) }
                return
            }
            val before = lastMessages[channelId]?.value
            try {
                val r = api.history(channelId, messageIdFrom = newest.id, fetchLength = 30, direction = "newer")
                mergeSizes(r.imageDimensions)
                notePinSupport(r.history)
                flow.update { cur ->
                    val merged = mergeNewer(cur.messages, r.history.withoutDeleted())
                    withInFlight(
                        channelId, cur.messages.filter { it.pending },
                        if (merged.size > MAX_IN_MEMORY) cur.copy(messages = merged.take(KEEP_AFTER_TRIM), atEnd = r.atEnd, atTop = false, loadingNewer = false, version = cur.version + 1)
                        else cur.copy(messages = merged, atEnd = r.atEnd, loadingNewer = false, version = cur.version + 1),
                    )
                }
                dropFinished(channelId, flow)
                syncLast(channelId, before)
                r.history.forEach { ensureUser(it.userId) }
            } catch (e: Exception) {
                flow.update { it.copy(loadingNewer = false) }
                throw e
            }
        }
    }

    /**
     * チャンネルから離れたとき。メモリ節約のため、最新側に揃っていれば末尾を詰める。
     * [keepAll] は、上に別の画面を重ねただけで戻ってくるとき。読んでいた位置が消えないよう詰めない (D-178)。履歴から外れたら [dropChannel] で詰める。
     * 参加していないチャンネル (プレビュー) は知らせが届かず、消された発言が残るので、「キャッシュから」の印を付けて次に開いたときに取り直す (D-155)
     */
    fun leaveChannel(channelId: String, keepAll: Boolean = false) {
        if (currentChannelId == channelId) currentChannelId = null
        val notJoined = me.value?.let { u -> u.channelJoin.none { it.channelId == channelId } } == true
        hist(channelId).update { s ->
            when {
                notJoined && s.loaded && s.atEnd -> keepAsCache(s)
                !keepAll && s.atEnd && s.messages.size > KEEP_WHEN_LEFT -> s.copy(messages = s.messages.take(KEEP_WHEN_LEFT), atTop = false, version = s.version + 1)
                else -> s
            }
        }
    }

    /** 画面の履歴から外れたとき。まだ表示されていれば、消えるときに [leaveChannel] が詰める */
    fun dropChannel(channelId: String) {
        if (currentChannelId != channelId) leaveChannel(channelId)
    }

    /** 履歴の応答から、サーバーがピン留めに対応しているかを読み取る ([pinSupported]) */
    private fun notePinSupport(list: List<Message>) {
        val m = list.firstOrNull { !it.pending } ?: return
        val v = m.isPinned != null
        if (pinSupported.value != v) pinSupported.value = v
    }

    private fun mergeSizes(m: Map<String, ImageSize>) {
        if (m.isNotEmpty()) imageSizes.update { it + m }
    }

    /** [current] (新しい順) の後ろに古いメッセージ [older] (新しい順) をつなぐ。重複は除く */
    private fun mergeOlder(current: List<Message>, older: List<Message>): List<Message> {
        if (current.isEmpty()) return older
        val ids = HashSet<String>(current.size * 2).apply { current.forEach { add(it.id) } }
        return current + older.filter { it.id !in ids }
    }

    /** [current] (新しい順) の前に新しいメッセージ [newer] (新しい順) をつなぐ。重複は除く */
    private fun mergeNewer(current: List<Message>, newer: List<Message>): List<Message> {
        if (current.isEmpty()) return newer
        val ids = HashSet<String>(current.size * 2).apply { current.forEach { add(it.id) } }
        return newer.filter { it.id !in ids } + current
    }

    // ------------------------------------------------------------------
    // 既読
    // ------------------------------------------------------------------

    private val readTimeJobs = ConcurrentHashMap<String, Job>()

    /** 手元で既読を進めた順番 ([seq]) と、そのとき最新まで読んだか ([toLatest]) */
    private class LocalRead(val seq: Int, val toLatest: Boolean)
    private val readSeq = AtomicInteger()
    private val localReads = ConcurrentHashMap<String, LocalRead>()

    /** 手元で既読にして、サーバーにまだ届いていない時刻 (チャンネル → 時刻)。届くか、サーバーに断られたら外す (D-197) */
    private val pendingReads = ConcurrentHashMap<String, String>()
    /** 既読を送る処理の親。[stop] で止める */
    private val readJob = SupervisorJob(scope.coroutineContext[Job])
    /** 未読の印を聞く前にサーバーへ届いていた既読 (チャンネル → 時刻)。後から返ってくるその知らせで、印を消さない (D-197) */
    private val countedReads = ConcurrentHashMap<String, String>()
    /** 既読が届いていないまま当てた未読の印。古い既読で数えた印なので、届いたら聞き直す (D-197) */
    private val unsureMarks: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 既読を送れなかったときの、やり直しまでの待ち時間。使い切ったら次につながったときに送る。テストで縮めるために書き換えられる */
    internal var readRetryDelaysMs = listOf(5_000L, 30_000L, 120_000L)

    /**
     * 手元の操作で既読の時刻を [time] まで進める。今より前には戻さない (D-162)。進めたら true。
     * [toLatest] は、チャンネルの最新まで読んだときだけ true (読み込みの応答の古い未読の印を当てない。[applyHasNew])
     */
    fun advanceReadTime(channelId: String, time: String, toLatest: Boolean = false): Boolean {
        val cur = readTimes.value[channelId]
        if (cur != null && !isAfter(time, cur)) return false
        // 時刻より先に覚える。逆の順だと、間に当たった読み込みの応答が、進めた時刻を戻す
        localReads[channelId] = LocalRead(readSeq.incrementAndGet(), toLatest)
        return forwardReadTime(channelId, time)
    }

    /** 既読の時刻を前にだけ進める。進めたら true */
    private fun forwardReadTime(channelId: String, time: String): Boolean {
        var advanced = false
        readTimes.update { m ->
            val cur = m[channelId]
            advanced = cur == null || isAfter(time, cur)
            if (advanced) m + (channelId to time) else m
        }
        return advanced
    }

    private fun isNewer(time: String, than: String?) = than.isNullOrEmpty() || isAfter(time, than)

    /**
     * 読み込みで取った既読の時刻 [fetched] を当てる。サーバーの値をそのまま使い、次のものだけは、応答のほうが古ければ戻さない。
     * - 読み込みの間 ([since] より後) に手元で進めたもの (応答は、進める前にサーバーが決めた値でありうる。D-162)
     * - まだサーバーに届いていないもの ([Flushed.left]。D-197)
     */
    private fun applyReadTimes(fetched: Map<String, String>, since: Int, flushed: Flushed) {
        // ほかの端末で、もっと先まで読んでいたら送らない
        pendingReads.forEach { (ch, t) -> if (!isNewer(t, fetched[ch])) pendingReads.remove(ch, t) }
        readTimes.update { cur ->
            fetched + flushed.left.filter { (ch, t) -> isNewer(t, fetched[ch]) } +
                cur.filter { (ch, t) -> ((localReads[ch]?.seq ?: 0) > since || ch in flushed.left) && isNewer(t, fetched[ch]) }
        }
    }

    /**
     * 読み込みで取った未読の印 [fetched] を当てる。読み込みの間に手元で最新まで読んだチャンネルには付けない ([applyReadTimes] と同じ理由)。
     * 既読が届いていないチャンネルの印は、読んだ分で付いたのか、切れていた間の新着で付いたのか分からない。見落とすより良いので付けておき、届いたら聞き直す
     */
    private fun applyHasNew(fetched: Map<String, Boolean>, since: Int, flushed: Flushed) {
        countedReads.putAll(flushed.sent)
        unsureMarks.clear()
        unsureMarks += flushed.left.keys
        hasNew.update { fetched.filterKeys { ch -> localReads[ch].let { it == null || !it.toLatest || it.seq <= since } } }
    }

    /**
     * 既読時刻を更新する (最新のメッセージを表示しているときに呼ぶ)。
     * 連続スクロールでの多重送信を避けるため 300ms まとめる。
     */
    fun markRead(channelId: String) {
        val s = hist(channelId).value
        // キャッシュ (切れていた間の投稿が抜けているかもしれない) の最新で既読にすると、見ていない投稿まで既読になる。取り直してから既読にする
        if (!s.atEnd || s.fromCache) return
        // 送信中の仮のもの (D-071) の時刻は端末の時計なので、既読の時刻にしない
        val newest = s.messages.firstOrNull { !it.pending }?.createdAt ?: return
        val advanced = advanceReadTime(channelId, newest, toLatest = true)
        hasNew.update { it - channelId }
        if (advanced) pushReadTime(channelId, newest)
    }

    /**
     * 未読のあるチャンネルをすべて既読にする (ホームの「すべて既読」)。サーバーにまとめて既読にする API は無いので、
     * チャンネルごとに最新のメッセージを 1 件取り、その時刻を既読にする。
     * @return 既読にできなかったチャンネルの数
     */
    suspend fun markAllRead(): Int = coroutineScope {
        val targets = hasNew.value.filterValues { it }.keys.toList()
        targets.map { ch ->
            async {
                try {
                    val before = lastMessages[ch]?.value
                    val latest = api.history(ch, fetchLength = 1, direction = "older").history.firstOrNull()
                    if (latest != null) {
                        val cur = readTimes.value[ch]
                        if (cur == null || isAfter(latest.createdAt, cur)) {
                            api.updateReadTime(ch, latest.createdAt)
                            advanceReadTime(ch, latest.createdAt, toLatest = true)
                        }
                    }
                    // 既読にしている間に新着が届いていたら、その未読表示は残す。取りに行く前から知っていたもの (before) が
                    // 応答より新しいのは、消されたものなので数えない
                    val now = lastMessages[ch]?.value
                    val arrived = latest != null && now != null && now.id != before?.id && isAfter(now.createdAt, latest.createdAt)
                    if (!arrived) hasNew.update { it - ch }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "markAllRead: $ch", e)
                    false
                }
            }
        }.awaitAll().count { !it }
    }

    /** 手元で進めた既読を送る。送れなければ覚えておき、時間をおいて・次につながったときに送り直す (D-197) */
    private fun pushReadTime(channelId: String, time: String) {
        pendingReads[channelId] = time
        sendReadLater(channelId, time, listOf(300L) + readRetryDelaysMs)
    }

    /**
     * [pushReadTime] と同じだが、1 回目の結果まで待つ (通知の「既読にする」。待たないと、送る前にプロセスが止まりうる)。
     * @return 回線の失敗などで、まだ届いていなければ false
     */
    suspend fun pushReadTimeNow(channelId: String, time: String): Boolean {
        pendingReads[channelId] = time
        val retry = sendRead(channelId, time) == ReadSend.Retry
        if (retry) sendReadLater(channelId, time, readRetryDelaysMs)
        return !retry
    }

    /** [waits] の間をおきながら、送れるまで送る。チャンネルごとに 1 本だけで、新しい既読が来たら置き換わる */
    private fun sendReadLater(channelId: String, time: String, waits: List<Long>) {
        readTimeJobs.put(channelId, scope.launch(readJob) {
            for (wait in waits) {
                delay(wait)
                if (pendingReads[channelId] != time) return@launch
                val result = sendRead(channelId, time)
                if (result == ReadSend.Sent && unsureMarks.remove(channelId)) recheckMark(channelId, time)
                if (result != ReadSend.Retry) return@launch
            }
        })?.cancel()
    }

    /** 既読の送信の結果。[Refused] はサーバーが受け取らないもの、[Retry] は時間をおけば届きうるもの、[Stop] はログインが無効など (次の読み込みまで送らない) */
    private enum class ReadSend { Sent, Refused, Retry, Stop }

    private suspend fun sendRead(channelId: String, time: String): ReadSend {
        val result = try {
            api.updateReadTime(channelId, time)
            ReadSend.Sent
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            when {
                // 400 は、サーバーの既読のほうが新しい (ほかの端末で先まで読んだ)。404 はチャンネルが無い
                e.code in listOf(400, 403, 404, 422) -> ReadSend.Refused
                e.code >= 500 -> ReadSend.Retry
                else -> ReadSend.Stop
            }
        } catch (e: Exception) {
            ReadSend.Retry
        }
        // 送っている間に進んだ新しい既読は残す
        if (result == ReadSend.Sent || result == ReadSend.Refused) pendingReads.remove(channelId, time)
        return result
    }

    /** 送り直しの結果。[sent] は届いたもの、[left] はまだ届いていないもの */
    private class Flushed(val sent: Map<String, String>, val left: Map<String, String>)

    /**
     * 届いていない既読を、読み込みの前に送る (D-197)。先に送れば、この後に聞く既読の時刻と未読の印は、読んだ分を数えた値になる。
     * 1 件でも届かなければ残りは送らない (回線かサーバーの不調なら、ほかも届かない)。読み込みを待たせすぎないよう 5 秒で切り上げる
     */
    private suspend fun flushReads(): Flushed {
        val sent = HashMap<String, String>()
        var stopped = false
        withTimeoutOrNull(5_000) {
            for ((ch, t) in pendingReads.toMap()) {
                readTimeJobs.remove(ch)?.cancel()
                when (sendRead(ch, t)) {
                    ReadSend.Sent -> sent[ch] = t
                    ReadSend.Refused -> {}
                    ReadSend.Retry -> break
                    ReadSend.Stop -> { stopped = true; break }
                }
            }
        }
        val left = pendingReads.toMap()
        // 届かなかったものは、読み込みの成否に関わらず、時間をおいてまた送る
        if (!stopped) left.forEach { (ch, t) -> sendReadLater(ch, t, readRetryDelaysMs) }
        return Flushed(sent, left)
    }

    /** 既読 [time] が後から届いたチャンネルの、未読の印を聞き直す ([unsureMarks]) */
    private suspend fun recheckMark(channelId: String, time: String) {
        val seq = localReads[channelId]?.seq
        try {
            holdingFrames {
                val unread = api.hasNew()[channelId] == true
                // 聞いている間に読んだら、手元のほうが新しい
                if (localReads[channelId]?.seq != seq) return
                countedReads[channelId] = time
                hasNew.update { if (unread) it + (channelId to true) else it - channelId }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "recheckMark: $channelId", e)
        }
    }

    // ------------------------------------------------------------------
    // 操作
    // ------------------------------------------------------------------

    /**
     * 送信を押した直後に、応答を待たずに仮のメッセージを一覧の先頭に出す (D-071)。出した仮のものの id を返す。
     * 最新側を出していない・キャッシュを出しているときは出さず null (応答の後に今までどおり足す。[addMessage] と同じ条件)。
     * 仮のものは、応答か WebSocket で本物が届いたら置き換わり、送信に失敗したら消える ([send])
     */
    fun addPending(channelId: String, text: String, replyTo: String?): String? {
        val myId = me.value?.id ?: return null
        val flow = histories[channelId] ?: return null
        val local = Message(
            id = "local-" + java.util.UUID.randomUUID(), channelId = channelId, userId = myId, content = text,
            replyingMessageId = replyTo, createdAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString(), pending = true,
        )
        var added = false
        flow.update { s ->
            added = s.loaded && s.atEnd && !s.fromCache
            // 一覧に出すより先に控える (出してから控えると、間の差し替えで失う)
            if (added) inFlight[local.id] = InFlight(local, s.messages.firstOrNull { !it.pending }?.createdAt)
            if (added) s.copy(messages = listOf(local) + s.messages, version = s.version + 1) else s
        }
        if (!added) inFlight.remove(local.id)
        return if (added) local.id else null
    }

    /**
     * 送ったメッセージを返す (画面が、送ったものを見える位置へ送るため。#58)。
     * [localId] は [addPending] で出した仮のもの。届いたら本物に置き換え、失敗 (取り消しを含む) したら消す。
     * [trace] は送信の記録 ([SendLog]) の番号。0 なら新しく振る (送信待ちからの送り直し)
     */
    suspend fun send(channelId: String, text: String, fileIds: List<String>, replyTo: String?, localId: String? = null, trace: Int = 0): Message {
        val n = if (trace != 0) trace else SendLog.next().also { SendLog.log(it, "start", "from=outbox") }
        val t0 = android.os.SystemClock.elapsedRealtime()
        SendLog.log(n, "request", "pending=${localId != null} files=${fileIds.size}")
        val before = histories[channelId]?.value?.messages.orEmpty().mapTo(HashSet()) { it.id }
        val startedAt = System.currentTimeMillis()
        val msg = try {
            try {
                api.send(channelId, text, fileIds, replyTo)
            } catch (e: MaybeDeliveredException) {
                SendLog.log(n, "maybe_delivered", "type=${e.cause?.javaClass?.name}")
                val delivered = findJustSent(OutboxItem("", channelId, text, fileIds, replyTo, startedAt), before, e)
                SendLog.log(n, if (delivered != null) "delivered" else "resend")
                delivered ?: api.send(channelId, text, fileIds, replyTo)
            }
        } catch (e: Throwable) {
            val ms = android.os.SystemClock.elapsedRealtime() - t0
            if (e is CancellationException) SendLog.log(n, "cancelled", "ms=$ms")
            else SendLog.log(n, "failure", "ms=$ms type=${e.javaClass.name} code=${(e as? ApiException)?.code} network=${Outbox.isNetworkFailure(e)}")
            if (localId != null) removePending(channelId, localId)
            throw e
        }
        SendLog.log(n, "response", "ms=${android.os.SystemClock.elapsedRealtime() - t0} ok=true")
        SendTrace.mark("main_resumed") // 応答の解析の後、呼んだ側 (画面ならメインスレッド) に戻った時点 (#70)
        synchronized(sentIds) { sentIds += msg.id }
        // WS より先に応答が来た場合でも即座に表示する (重複は除く)
        confirmSent(msg, localId)
        return msg
    }

    /** このストアで送り終えた発言の ID */
    private val sentIds = HashSet<String>()

    /**
     * 応答を受け取れなかった発言が届いていたかを確かめるための、最近の履歴。送り終えたと分かっている発言は除く
     * (前に送った同じ本文の発言を「届いていた」と取り違えて、発言を失わないため。#327)
     */
    suspend fun recentForResend(channelId: String): List<Message> {
        val recent = api.history(channelId, fetchLength = 30, forSend = true).history
        return synchronized(sentIds) { recent.filterNot { it.id in sentIds } }
    }

    /** 応答を受け取れなかった [item] が、サーバーに届いていたか (#327、D-176)。[before] は送る前から見えていたもの。確かめられなければ [cause] を投げる */
    private suspend fun findJustSent(item: OutboxItem, before: Set<String>, cause: MaybeDeliveredException): Message? {
        val recent = try {
            recentForResend(item.channelId)
        } catch (e: java.io.IOException) {
            throw cause.apply { addSuppressed(e) }
        }
        return Outbox.findDelivered(item, recent.filterNot { it.id in before }, me.value?.id ?: prefs.userId)
    }

    /** 本物に置き換わった仮のものの id → 本物の id。画面が、送ったものへ動かす前に置き換わったときに使う ([resolveSent]) */
    private val confirmedIds = ConcurrentHashMap<String, String>()

    /** 仮のものの id なら、置き換わった本物の id を返す (まだなら・仮のものでなければそのまま) */
    fun resolveSent(id: String): String = confirmedIds[id] ?: id

    private fun removePending(channelId: String, localId: String) {
        inFlight.remove(localId)
        histories[channelId]?.update { s ->
            if (s.messages.none { it.id == localId }) s
            else s.copy(messages = s.messages.filterNot { it.id == localId }, version = s.version + 1)
        }
    }

    /** 送信の応答で届いた本物を一覧に入れる。仮のもの [localId] が残っていれば置き換える */
    private fun confirmSent(m: Message, localId: String?) {
        if (localId != null) inFlight.remove(localId)
        arrivedWhileFetching[m.channelId]?.add(m)
        noteLatest(m)
        val flow = histories[m.channelId] ?: return
        flow.update { s ->
            val hasReal = s.messages.any { it.id == m.id }
            val i = if (localId == null) -1 else s.messages.indexOfFirst { it.id == localId }
            when {
                // WebSocket で先に届いて、別の仮のものと置き換わっていた (同じ本文の仮のものは、古い方から置き換わる)
                i >= 0 && hasReal -> s.copy(messages = s.messages.filterIndexed { j, _ -> j != i }, version = s.version + 1)
                    .also { confirmedIds[localId!!] = m.id }
                i >= 0 -> s.copy(messages = insertConfirmed(s.messages.filterIndexed { j, _ -> j != i }, m), version = s.version + 1)
                    .also { confirmedIds[localId!!] = m.id }
                hasReal -> s
                !s.loaded || !s.atEnd || s.fromCache -> s
                else -> s.copy(messages = insertConfirmed(s.messages, m), version = s.version + 1)
            }
        }
    }

    /**
     * 発言を削除する。成功したら WebSocket を待たずに手元から消す (#291、D-155)。削除の知らせはチャンネルの参加者にだけ届くので
     * (backend #192)、参加していないチャンネルでは画面に残っていた。知らせも届いて二度当たっても、結果は同じ。
     * サーバーが消した後に手元だけ残らないよう、呼んだ画面を離れても最後まで行う
     */
    suspend fun deleteMessage(m: Message) = withContext(NonCancellable) {
        api.delete(m.id)
        applyDeleted(m.channelId, m.id)
    }

    /** 消された発言を、履歴・受信箱・最後の発言から除く (削除の知らせと [deleteMessage]) */
    private fun applyDeleted(channelId: String, id: String) {
        arrivedWhileFetching[channelId]?.removeIf { it.id == id }
        deletedIds += id
        hist(channelId).update { s -> s.copy(messages = s.messages.filterNot { it.id == id }, version = s.version + 1) }
        inbox.update { l -> l.filterNot { it.message.id == id } }
        quoted.update { it - id }
        onLastDeleted(channelId, id)
        _revisions.tryEmit(Revision(channelId, id, null))
    }

    /**
     * 自分のリアクションを付ける / 外す。成功したら WebSocket を待たずに手元も変える。手元が古く、サーバーでは既にそうなっていたときも、
     * 押したとおりの見た目にするため (D-193)。知らせも届いて二度当たっても、結果は同じ
     */
    suspend fun toggleReaction(message: Message, emojiCode: String) {
        val mine = message.reactionSummary.firstOrNull { it.emojiCode == emojiCode }?.includingYou == true
        if (mine) api.unreact(message.id, message.channelId, emojiCode)
        else api.react(message.id, message.channelId, emojiCode)
        applyReaction(message.channelId, message.id, emojiCode, add = !mine, isMe = true)
    }

    /**
     * ピン留めする / 外す。成功したら WebSocket を待たずに手元の印を変える (WebSocket で届いても同じ値になるだけ)
     */
    suspend fun setPinned(m: Message, pin: Boolean) {
        if (pin) api.pin(m.id) else api.unpin(m.id)
        applyPinned(m.channelId, m.id, pin)
    }

    private fun applyReaction(channelId: String, messageId: String, emojiCode: String, add: Boolean, isMe: Boolean) =
        updateMessage(channelId, messageId) { m ->
            val list = m.reactionSummary.toMutableList()
            val i = list.indexOfFirst { it.emojiCode == emojiCode }
            // 1 人が付けられる同じリアクションは 1 つ。自分の分がもう手元に入っていれば、数えない
            if (isMe && (i >= 0 && list[i].includingYou) == add) return@updateMessage m
            if (add) {
                if (i >= 0) list[i] = list[i].copy(count = list[i].count + 1, includingYou = list[i].includingYou || isMe)
                else list += ReactionSummary(emojiCode, 1, isMe)
            } else if (i >= 0) {
                val c = list[i].count - 1
                if (c <= 0) list.removeAt(i) else list[i] = list[i].copy(count = c, includingYou = list[i].includingYou && !isMe)
            }
            m.copy(reactionSummary = list)
        }

    private fun applyPinned(channelId: String, messageId: String, pin: Boolean) {
        updateMessage(channelId, messageId) { if (it.isPinned == pin) it else it.copy(isPinned = pin) }
        _pinEvents.tryEmit(PinEvent(channelId, messageId, pin))
        // 付いたら「ある」。外れたときは残りがあるか分からないので、調べ直す (知っているチャンネルだけ)
        pinGen.merge(channelId, 1, Int::plus)
        if (pin) hasPins.update { it + (channelId to true) }
        else if (hasPins.value[channelId] == true) scope.launch { runCatching { refreshHasPins(channelId) } }
    }

    /**
     * チャンネルにピン留めが 1 件以上あるかを、一覧を 1 件だけ取って調べる ([hasPins])。
     * 取れたら、サーバーがピン留めに対応している印にもする。古いサーバー (404 など) では例外のまま返し、何も変えない
     */
    suspend fun refreshHasPins(channelId: String) {
        val gen = pinGen[channelId] ?: 0
        val any = api.pinned(channelId, fetchLength = 1).isNotEmpty()
        // 問い合わせの間にピン留めが変わっていたら、結果は古いので使わない (外した直後に別の人が付けた、など。変化の側が合わせる)
        if ((pinGen[channelId] ?: 0) == gen) hasPins.update { it + (channelId to any) }
        if (pinSupported.value != true) pinSupported.value = true
    }

    /** 既読にした受信箱の発言。サーバーは同じ発言を受信箱へ入れ直さないので、一度入れたら外さない */
    private val inboxReadIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 受信箱の発言を既読にする。サーバーへ送り終えるまで待つが、待つのをやめても (画面を離れた など) 送るのは続ける */
    suspend fun readInbox(messageId: String) {
        inboxReadIds += messageId
        inbox.update { l -> l.filterNot { it.message.id == messageId } }
        sendInboxRead(messageId).join()
    }

    private fun sendInboxRead(messageId: String) = scope.launch { runCatching { api.inboxRead(messageId) } }

    /** 読み込んだ受信箱を当てる。手元で既読にしたのに残っているもの (送れなかった・応答が既読より古い) は、出さずに送り直す (D-167) */
    private fun applyInbox(fetched: List<InboxItem>) {
        val (read, unread) = fetched.partition { it.message.id in inboxReadIds }
        inbox.value = unread
        read.forEach { sendInboxRead(it.message.id) }
    }

    suspend fun clearInbox() {
        inbox.value = emptyList()
        api.inboxClear()
    }

    /** ミュートの切り替えどうしを重ねない。取り直しでは持たない (遅い回線で、選んでも待たされるため) */
    private val muteLock = Mutex()
    /** ミュートの切り替えの始めと終わりに進める。取り直しの間に進んでいたら、その答えは古いかもしれない */
    private val muteChanges = java.util.concurrent.atomic.AtomicInteger()

    suspend fun setMuted(channelId: String, muted: Boolean): Unit = muteLock.withLock { sendMuted(channelId, muted) }

    private suspend fun sendMuted(channelId: String, muted: Boolean) {
        muteChanges.incrementAndGet()
        if (muted) api.muteChannel(channelId) else api.unmuteChannel(channelId)
        synchronized(muteChanges) {
            muteChanges.incrementAndGet()
            mutedChannels.update { if (muted) it + channelId else it - channelId }
        }
    }

    /** ミュートを取り直す。待つ間に切り替えたら、変えたばかりの印を戻さないよう、答えを捨てる */
    private suspend fun fetchMuted() {
        val before = muteChanges.get()
        val got = api.mutedChannels().map { it.channelId }.toSet()
        synchronized(muteChanges) { if (muteChanges.get() == before) mutedChannels.value = got }
    }

    /**
     * チャンネルの通知の範囲を選ぶ (D-218)。ミュートはサーバーの設定、「自分宛てだけ」はこの端末の設定。
     * 途中で失敗・中断しても、選んだものより多く鳴らないよう、絞る方を先に・広げる方を後にする。
     * ミュートしても「自分宛てだけ」は忘れない (解除したら戻る)
     */
    suspend fun setNotifyLevel(channelId: String, level: NotifyLevel): Unit = muteLock.withLock {
        val muted = channelId in mutedChannels.value
        when (level) {
            NotifyLevel.Muted -> if (!muted) sendMuted(channelId, true)
            NotifyLevel.ForMe -> {
                prefs.setForMeOnly(channelId, true)
                if (muted) sendMuted(channelId, false)
            }
            NotifyLevel.All -> {
                if (muted) sendMuted(channelId, false)
                prefs.setForMeOnly(channelId, false)
            }
        }
    }

    /** 全体の通知設定とミュートを取り直す。Web 版で変えても知らせは来ない (backend の原文) */
    suspend fun refreshNotificationSettings() {
        notificationConfig.value = api.notificationConfig()
        fetchMuted()
    }

    /**
     * 1 つのチャンネルの情報を取り直して、一覧に入れる (無ければ足し、あれば置き換える)。
     * 取ってくる前に読んだ一覧に足して書き戻すと、待つ間に届いた全件 (起動時の読み込み) を、
     * そのチャンネルだけの一覧で上書きしてしまう。ホームの参加チャンネルが 1 つしか出なくなっていた
     */
    suspend fun fetchChannelInfo(channelId: String): Channel {
        val info = api.channelInfo(channelId)
        channels.update { l -> if (l.any { it.id == info.id }) l.map { if (it.id == info.id) info else it } else l + info }
        return info
    }

    suspend fun refreshChannels() {
        channels.value = api.channelList()
        me.value?.id?.let { me.value = api.userInfo(it).also(::putUser) }
    }

    // ------------------------------------------------------------------
    // WebSocket イベント
    // ------------------------------------------------------------------

    private fun <T> decode(s: kotlinx.serialization.KSerializer<T>, e: JsonElement?): T? =
        e?.let { runCatching { AppJson.decodeFromJsonElement(s, it) }.getOrNull() }

    private fun str(e: JsonElement?, key: String): String? =
        (e as? kotlinx.serialization.json.JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull

    internal suspend fun handle(f: WsFrame) {
        val d = f.data
        when (f.signal) {
            "message::SendMessage" -> decode(Message.serializer(), d)?.let { onNewMessage(it) }
            "message::UpdateMessage" -> {
                val obj = d?.jsonObject ?: return
                val id = str(d, "id") ?: return
                val ch = str(d, "channelId") ?: return
                val patch = decode(Message.serializer(), d)
                updateMessage(ch, id) { old ->
                    // URL プレビュー更新時など、一部の項目しか来ないことがあるので、来たものだけ上書き
                    old.copy(
                        content = if ("content" in obj) patch?.content ?: old.content else old.content,
                        isEdited = if ("isEdited" in obj) patch?.isEdited ?: old.isEdited else old.isEdited,
                        urlPreviews = if ("MessageUrlPreview" in obj) patch?.urlPreviews ?: old.urlPreviews else old.urlPreviews,
                        files = if ("MessageFileAttached" in obj) patch?.files ?: old.files else old.files,
                        isPinned = if ("isPinned" in obj) patch?.isPinned ?: old.isPinned else old.isPinned,
                    )
                }
                // URL プレビューだけの更新でも本文は付いてくる。文が同じなら、受け取った側で何もしない
                patch?.content?.takeIf { it.isNotBlank() }?.let { _revisions.tryEmit(Revision(ch, id, plainText(it))) }
            }
            "message::MessageDeleted" -> {
                val id = str(d, "messageId") ?: return
                val ch = str(d, "channelId") ?: return
                applyDeleted(ch, id)
            }
            "message::Pinned", "message::Unpinned" -> {
                val id = str(d, "messageId") ?: return
                val ch = str(d, "channelId") ?: return
                // 知らせが届くのは対応したサーバーだけ
                pinSupported.value = true
                applyPinned(ch, id, f.signal == "message::Pinned")
            }
            "message::AddReaction", "message::DeleteReaction" -> {
                val r = decode(Reaction.serializer(), d) ?: return
                applyReaction(r.channelId, r.messageId, r.emojiCode, add = f.signal == "message::AddReaction", isMe = r.userId == me.value?.id)
            }
            "message::ReadTimeUpdated" -> {
                val rt = decode(ReadTime.serializer(), d) ?: return
                if (rt.userId.isNotEmpty() && rt.userId != me.value?.id) return
                // 自分が既読にした分も返ってくる。その間に新着や新しい既読があると、古い知らせになっている (#308、D-162)
                forwardReadTime(rt.channelId, rt.readTime)
                pendingReads[rt.channelId]?.let { if (!isAfter(it, rt.readTime)) pendingReads.remove(rt.channelId, it) }
                // 今の未読の印は、この既読を数えた後にサーバーが答えたもの。残っているのは、切れていた間の新着 (手元はまだ知らない) なので消さない
                if (countedReads[rt.channelId]?.let { !isAfter(rt.readTime, it) } == true) return
                // 別端末で既読にしたら未読表示も消す。知っている最後の発言より前までの既読なら、まだ未読があるので残す。
                // 最後の発言が分からなければ消す (残すと、別の端末で読んだのに消えないため)
                val latest = lastMessages[rt.channelId]?.value
                if (latest == null || !isAfter(latest.createdAt, rt.readTime)) hasNew.update { it - rt.channelId }
            }
            "inbox::Added" -> {
                val obj = d?.jsonObject ?: return
                val msg = decode(Message.serializer(), obj["message"]) ?: return
                val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "mention"
                inbox.update { l -> if (l.any { it.message.id == msg.id }) l else listOf(InboxItem(type = type, messageId = msg.id, message = msg, happendAt = msg.createdAt)) + l }
                ensureUser(msg.userId)
                if (prefs.settings.value.notifyInbox && msg.channelId !in mutedChannels.value && notificationConfig.value.let { it.enabled && it.mode != "off" }) {
                    notifyWithName(msg.userId) { known ->
                        val name = known ?: "誰か"
                        val title = if (type == "reply") "$name さんからの返信" else "$name さんからのメンション"
                        InAppNotice(title, summaryOf(msg), msg.channelId, msg.id, sender = name, senderId = msg.userId, createdAt = msg.createdAt, forMe = true, photo = photoOf(msg))
                    }
                }
            }
            "inbox::Deleted" -> {
                val id = str(d, "messageId") ?: return
                inbox.update { l -> l.filterNot { it.message.id == id } }
            }
            "inbox::Clear" -> inbox.value = emptyList()
            "channel::Join" -> {
                val id = str(d, "channelId") ?: return
                me.update { u -> u?.takeIf { x -> x.channelJoin.none { it.channelId == id } }?.copy(channelJoin = u.channelJoin + ChannelRef(id)) ?: u }
                // 通信は一覧の更新 (`update`) の外で行う。中でやると、待つ間に一覧が変わったときに更新がやり直され、
                // 通信し直して同じチャンネルを重ねて足す (#128)
                if (channels.value.none { it.id == id }) try { fetchChannelInfo(id) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
            "channel::Left" -> {
                val id = str(d, "channelId") ?: return
                me.update { u -> u?.copy(channelJoin = u.channelJoin.filterNot { it.channelId == id }) }
                histories.remove(id)
                lastMessages[id]?.value = null
                hasNew.update { it - id }
            }
            "channel::UpdateChannel" -> {
                val c = decode(Channel.serializer(), d) ?: return
                channels.update { l -> if (l.any { it.id == c.id }) l.map { if (it.id == c.id) c else it } else l + c }
            }
            "channel::Deleted" -> {
                val id = str(d, "channelId") ?: return
                channels.update { l -> l.filterNot { it.id == id } }
                me.update { u -> u?.copy(channelJoin = u.channelJoin.filterNot { it.channelId == id }) }
                histories.remove(id)
                lastMessages[id]?.value = null
            }
            "user::Connected" -> (d as? JsonPrimitive)?.contentOrNull?.let { id -> online.update { it + id } }
            "user::Disconnected" -> (d as? JsonPrimitive)?.contentOrNull?.let { id -> if (id != me.value?.id) online.update { it - id } }
            "user::ProfileUpdate" -> {
                val u = decode(User.serializer(), d) ?: return
                // 部分的な応答のときは既存値を残す
                val old = users.value[u.id]
                val merged = if (old != null) u.copy(
                    channelJoin = if (u.channelJoin.isEmpty()) old.channelJoin else u.channelJoin,
                    roleLink = if (u.roleLink.isEmpty()) old.roleLink else u.roleLink,
                ) else u
                putUser(merged)
                if (u.id == me.value?.id) me.update { cur -> cur?.copy(name = merged.name, selfIntroduction = merged.selfIntroduction, isBanned = merged.isBanned) }
            }
            "user::Deleted" -> str(d, "userId")?.let { id -> users.update { m -> m[id]?.let { m + (id to it.copy(isDeleted = true)) } ?: m } }
            "role::Created", "role::Updated" -> decode(Role.serializer(), d)?.let { r -> roles.update { it + (r.id to r) } }
            "role::Deleted" -> {
                val id = (d as? JsonPrimitive)?.contentOrNull ?: str(d, "roleId") ?: return
                roles.update { it - id }
            }
            "role::Linked", "role::Unlinked" -> {
                val uid = str(d, "userId") ?: return
                val rid = str(d, "roleId") ?: return
                val link = f.signal == "role::Linked"
                fun apply(u: User) = u.copy(roleLink = if (link) (u.roleLink.filterNot { it.roleId == rid } + RoleRef(rid)) else u.roleLink.filterNot { it.roleId == rid })
                users.update { m -> m[uid]?.let { m + (uid to apply(it)) } ?: m }
                if (uid == me.value?.id) me.update { it?.let(::apply) }
            }
            "server::ConfigUpdate" -> decode(ServerConfig.serializer(), d)?.let { c -> serverConfig.update { c.copy(isFirstUser = it.isFirstUser, defaultJoinChannel = c.defaultJoinChannel ?: it.defaultJoinChannel) } }
            "server::CustomEmojiUploaded" -> decode(CustomEmoji.serializer(), d)?.let { e -> customEmoji.update { l -> l.filterNot { it.code == e.code } + e } }
            "server::CustomEmojiDeleted" -> decode(CustomEmoji.serializer(), d)?.let { e -> customEmoji.update { l -> l.filterNot { it.code == e.code } } }
        }
    }

    private fun onNewMessage(m: Message) {
        val myId = me.value?.id
        val viewing = currentChannelId == m.channelId && appInForeground
        if (m.userId == myId) SendTrace.mark("ws_arrived", "id=${m.id}")
        addMessage(m)
        ensureUser(m.userId)
        if (m.userId == myId) {
            // 自分の送信は既読扱い (Web 版と同じくサーバーにも送る)
            // 読み込みの間止めてあった知らせは、その間に進んだ既読より古いことがある。戻さず、送る前の新しい既読も取り消さない (D-162)
            if (advanceReadTime(m.channelId, m.createdAt)) pushReadTime(m.channelId, m.createdAt)
            readTimesBefore.update { b ->
                val cur = b[m.channelId]
                if (cur.isNullOrEmpty() || isAfter(m.createdAt, cur)) b + (m.channelId to m.createdAt) else b
            }
            return
        }
        if (!viewing) {
            hasNew.update { it + (m.channelId to true) }
            val cfg = notificationConfig.value
            val wantsAll = cfg.mode == "all" || prefs.settings.value.notifyAll
            if (!m.isSystemMessage && cfg.enabled && cfg.mode != "off" && wantsAll && m.channelId !in mutedChannels.value && !prefs.silences(m.channelId, forMe = false)) {
                notifyWithName(m.userId) { known ->
                    val name = known ?: "新着メッセージ"
                    val ch = channels.value.firstOrNull { it.id == m.channelId }?.name
                    // 名前を待つ間に、そのチャンネルを開いていたら出さない
                    if (currentChannelId == m.channelId && appInForeground) null
                    else InAppNotice(if (ch != null) "$name (#$ch)" else name, summaryOf(m), m.channelId, m.id, sender = known, senderId = m.userId, channelName = ch, createdAt = m.createdAt, photo = photoOf(m))
                }
            }
        }
    }

    /**
     * 送信者の名前を入れた知らせを出す。知っている人ならその場で出し、初めて見る人なら名前が取れるのを [noticeNameWaitMs] まで待つ (D-203)。
     * 取れなければ、名前なし (null) で出す。先に [ensureUser] を呼んでおくこと
     */
    private fun notifyWithName(userId: String, make: (String?) -> InAppNotice?) {
        val known = users.value[userId]
        if (known != null) { make(known.displayName)?.let { _notices.tryEmit(it) }; return }
        scope.launch {
            val user = withTimeoutOrNull(noticeNameWaitMs) { users.first { userId in it }[userId] }
            make(user?.displayName)?.let { _notices.emit(it) }
        }
    }

    /** 知らせを、名前のために遅らせてよい時間。テストで縮めるために書き換えられる */
    internal var noticeNameWaitMs = 2_000L

    /** 新着を履歴に入れる。最新側を表示していないチャンネルには入れない (間が抜けるため) */
    fun addMessage(m: Message) {
        // 取り直しの最中なら控えておく。結果に入っていなければ、取り直しの終わりに足す (#84)
        arrivedWhileFetching[m.channelId]?.add(m)
        // 最後の発言は、履歴を持たない (開いたことのない) チャンネルの分も進める (D-105)
        noteLatest(m)
        val flow = histories[m.channelId] ?: return
        val myId = me.value?.id
        flow.update { s ->
            val hasReal = s.messages.any { it.id == m.id }
            // 自分の送信が WebSocket で応答より先に届いたら、手元に出している仮のもの (D-071) と置き換える。
            // サーバーに重複を防ぐ ID が無い (S-8) ので、同じ本文・同じ返信先で、いちばん古い仮のものと突き合わせる。
            // 本物がもう一覧にあっても (取り直しの結果で入った)、仮のものが残っていれば外す
            if (m.userId == myId) {
                val i = s.messages.indexOfLast { it.pending && sameSend(it, m) }
                if (i >= 0) {
                    confirmedIds[s.messages[i].id] = m.id
                    val rest = s.messages.filterIndexed { j, _ -> j != i }
                    return@update s.copy(messages = if (hasReal) rest else insertConfirmed(rest, m), version = s.version + 1)
                }
            }
            if (hasReal) return@update s
            // キャッシュには足さない (切れていた間の投稿が抜けたまま、新着だけが続いて見えるため。開いたときに取り直す)
            if (!s.loaded || !s.atEnd || s.fromCache) s
            else s.copy(messages = insertConfirmed(s.messages, m), version = s.version + 1)
        }
    }

    /** 仮のもの [pending] と、届いた本物 [real] が同じ送信か (本文と返信先で見る。S-8 が無いため) */
    private fun sameSend(pending: Message, real: Message) =
        pending.channelId == real.channelId && pending.content == real.content && pending.replyingMessageId == real.replyingMessageId

    /** 応答を待っている仮のもの [message] と、出したときの最新の発言の時刻 [after] (サーバーの時計) */
    private class InFlight(val message: Message, val after: String?)
    /**
     * 応答を待っている仮のもの (D-071)。仮のものは最新側まで揃った一覧にだけ出すので、離れた所の前後に差し替える (D-196・跳ぶ) と一覧から外れる。
     * 応答は最長 30 秒来ないことがあり、その間に最新へ戻っても出ないと、消えたように見える。最新側に戻ったときに、ここから出し直す
     */
    private val inFlight = ConcurrentHashMap<String, InFlight>()

    /**
     * 最新側まで揃った一覧 [s] に、外れていた仮のもの ([inFlight]) を出し直す。[had] は、差し替える前の一覧にあって、もう突き合わせたもの。
     * 本物がもう入っていれば出さない。昔の同じ本文と取り違えないよう、出したときの最新より後で、まだ誰の本物でもないものとだけ突き合わせる
     */
    private fun withInFlight(channelId: String, had: List<Message>, s: HistoryState): HistoryState {
        if (!s.atEnd || inFlight.isEmpty()) return s
        val lost = inFlight.values.filter { f -> f.message.channelId == channelId && !confirmedIds.containsKey(f.message.id) && had.none { it.id == f.message.id } }
            .sortedBy { it.message.createdAt }
        if (lost.isEmpty()) return s
        val myId = me.value?.id
        val left = lost.filter { f ->
            val real = s.messages.lastOrNull { r ->
                !r.pending && r.userId == myId && sameSend(f.message, r) && (f.after == null || isAfter(r.createdAt, f.after)) && !confirmedIds.containsValue(r.id)
            }
            if (real != null) confirmedIds[f.message.id] = real.id
            real == null
        }
        if (left.isEmpty()) return s
        // 新しい順。前からあった仮のものとも、送った順に並べる
        val (pend, rest) = s.messages.partition { it.pending }
        return s.copy(messages = (pend + left.map { it.message }).sortedByDescending { it.createdAt } + rest)
    }

    /** 出し直す間に応答が来て終わった仮のものを外す (応答の処理は、一覧に無かったので何もしていない) */
    private fun dropFinished(channelId: String, flow: MutableStateFlow<HistoryState>) {
        flow.value.messages.filter { it.pending && !inFlight.containsKey(it.id) }.forEach { removePending(channelId, it.id) }
    }

    /** [pend] (仮のもの) から、[confirmed] の本物と同じ送信のものを、本物 1 件につき古い方から 1 件ずつ外す */
    private fun withoutConfirmed(pend: List<Message>, confirmed: List<Message>): List<Message> {
        if (pend.isEmpty()) return pend
        val myId = me.value?.id
        val left = pend.toMutableList()
        for (r in confirmed) {
            if (r.userId != myId) continue
            val i = left.indexOfLast { sameSend(it, r) }
            if (i >= 0) confirmedIds[left.removeAt(i).id] = r.id
        }
        return left
    }

    /**
     * 新しい順の一覧 [list] に、届いたもの [m] を入れる。先頭の仮のもの (送信中) より後ろで、[m] より新しいものの後ろに置く。
     * ふつうは仮のものの直後 (仮のものが無ければ先頭) になる
     */
    private fun insertConfirmed(list: List<Message>, m: Message): List<Message> {
        var i = 0
        while (i < list.size && (list[i].pending || isAfter(list[i].createdAt, m.createdAt))) i++
        return ArrayList<Message>(list.size + 1).apply { addAll(list.subList(0, i)); add(m); addAll(list.subList(i, list.size)) }
    }

    private fun updateMessage(channelId: String, id: String, f: (Message) -> Message) {
        histories[channelId]?.update { s ->
            val i = s.messages.indexOfFirst { it.id == id }
            if (i < 0) s else s.copy(messages = s.messages.toMutableList().also { it[i] = f(it[i]) }, version = s.version + 1)
        }
        lastMessages[channelId]?.update { if (it?.id == id) f(it) else it }
        quoted.update { q -> q[id]?.let { q + (id to f(it)) } ?: q }
        inbox.update { l -> if (l.none { it.message.id == id }) l else l.map { if (it.message.id == id) it.copy(message = f(it.message)) else it } }
    }

    /**
     * 最後の発言 [id] が消されたとき (D-105)。手元の履歴 (最新側まで揃ったもの) に次の発言があれば、それを最後にする。
     * 無ければ空にする (行の 2 段目を空にする。消された発言の本文は出さない)
     */
    private fun onLastDeleted(channelId: String, id: String) {
        val flow = lastMessages[channelId] ?: return
        flow.update { cur ->
            if (cur?.id != id) cur
            else histories[channelId]?.value?.takeIf { it.loaded && it.atEnd }?.messages?.firstOrNull { !it.pending && it.id != id && it.id !in deletedIds }
        }
    }

    /** 通知用に、メンション・チャンネルリンクを名前に置き換えた文 */
    fun plainText(content: String): String = plainTextOf(content, users.value, channels.value, customEmoji.value)

    /**
     * 発言を短く見せるときの文 (通知・返信の引用・「通知」の一覧など。D-170)。本文があれば [plainText]、
     * 添付だけならホームの行と同じ「[画像]」など、どちらも無ければ [NO_BODY]
     */
    fun summaryOf(m: Message): String = if (m.content.isNotBlank()) plainText(m.content) else attachmentLabel(m.files) ?: NO_BODY

    /** 範囲を選んでコピーするときの、画面で見えている形の文 (D-163) */
    fun visibleText(content: String): String = VisibleText.of(content, users.value, channels.value, customEmoji.value)

    companion object {
        private const val TAG = "ChatStore"
        /** 再同期・復元の記録。配布版でも出す (e2e の手がかり。GiracleNav と同じ扱い) */
        private const val SYNC_TAG = "GiracleSync"
        private const val MAX_IN_MEMORY = 600
        private const val KEEP_AFTER_TRIM = 450
        private const val KEEP_WHEN_LEFT = 60
        /** `user/list` の 1 回の人数 (サーバーの上限) */
        private const val USER_PAGE = 50
        /** 続けて取る `user/list` の回数。これより後は間をあける (人数の多いサーバーで、回数制限に近づけない) */
        private const val FAST_USER_PAGES = 4
        /** 読んでいる所の前後を取る回数の上限 (待つ間に動かされたとき。D-196) */
        private const val MAX_PLACE_TRIES = 4
        private val MENTION = Regex("@<([a-zA-Z0-9-]+)>")
        private val CHANNEL = Regex("#<([a-zA-Z0-9-]+)>")

        fun isAfter(a: String, b: String): Boolean = runCatching { Instant.parse(a).isAfter(Instant.parse(b)) }.getOrDefault(a > b)

        /** [plainText] の中身。人・チャンネル・絵文字の一覧を引数で受ける ([previewOf] が、届いた一覧で引き直すため) */
        fun plainTextOf(content: String, users: Map<String, User>, channels: List<Channel>, customEmoji: List<CustomEmoji>): String {
            if (content.startsWith("{") && content.contains("messageTerm")) return "システムメッセージ"
            return MENTION.replace(content) { mr -> "@" + (users[mr.groupValues[1]]?.displayName ?: "不明なユーザー") }
                .let { CHANNEL.replace(it) { mr -> "#" + (channels.firstOrNull { c -> c.id == mr.groupValues[1] }?.name ?: "不明なチャンネル") } }
                .let { emojiPlain(it, customEmoji) }
        }

        /**
         * 本文の `:<code>` を素の文字にする (通知・返信元・コピーなど。D-095)。標準絵文字は Unicode の文字、
         * カスタム絵文字は `:code:`、解決できないものは `:<code>` のまま (本文の描画と同じ)
         */
        private fun emojiPlain(text: String, customEmoji: List<CustomEmoji>): String {
            if (!text.contains(":<")) return text
            val customs = Emojis.customIndex(customEmoji.map { it.code })
            return MessageParser.EMOJI.replace(text) { mr ->
                when (val e = Emojis.resolve(mr.groupValues[1], customs)) {
                    is InlineEmoji.Custom -> ":${e.code}:"
                    is InlineEmoji.Unicode -> e.char
                    null -> mr.value
                }
            }
        }

        /**
         * ホームの行の 2 段目を作る (D-105)。
         * - システムメッセージ: 送信者を付けず、チャンネルの画面と同じ文 (「○○さんがチャンネルへ参加しました！」)
         * - 添付だけの発言: 「[画像]」「[ファイル] 名前」「[画像 3 件]」「[ファイル 3 件]」
         * - 本文: メンション・チャンネル・絵文字を本文の表示と同じく名前にし、メッセージへのリンクは「[リンク]」にし、改行を空白にする
         * - 送信者: 自分なら「あなた」、まだ分からない人は付けない (届いたら付く)
         */
        fun previewOf(m: Message, myId: String?, users: Map<String, User>, channels: List<Channel>, customEmoji: List<CustomEmoji>): LastPreview {
            val system = if (m.isSystemMessage || (m.content.startsWith("{") && m.content.contains("messageTerm")))
                runCatching { AppJson.decodeFromString(SystemMessageBody.serializer(), m.content) }.getOrNull() else null
            if (system != null || m.isSystemMessage) {
                val name = system?.targetUserId?.let { users[it]?.name } ?: "誰か"
                return LastPreview(null, name + (system?.suffix ?: " (システムメッセージ)"), m.createdAt)
            }
            val text = when {
                m.content.isNotBlank() -> plainTextOf(MessageParser.MESSAGE_LINK.replace(m.content, "[リンク]"), users, channels, customEmoji)
                    .replace(WHITESPACE, " ").trim()
                else -> attachmentLabel(m.files).orEmpty()
            }
            val sender = if (m.userId == myId) "あなた" else users[m.userId]?.displayName
            return LastPreview(sender, text, m.createdAt)
        }

        /** 通知に出す写真 (最初の 1 枚)。無ければ null (D-189) */
        fun photoOf(m: Message): NoticePhoto? =
            m.files.firstOrNull { it.isImage }?.let { NoticePhoto(it, alone = m.content.isBlank() && m.files.size == 1) }

        /** 添付だけの発言を言葉にする: 「[画像]」「[ファイル] 名前」「[画像 3 件]」「[ファイル 3 件]」。添付が無ければ null */
        fun attachmentLabel(files: List<FileAttached>): String? = when {
            files.isEmpty() -> null
            files.size == 1 -> files[0].let { if (it.isImage) "[画像]" else "[ファイル] ${it.actualFileName}" }
            files.all { it.isImage } -> "[画像 ${files.size} 件]"
            else -> "[ファイル ${files.size} 件]"
        }

        /**
         * 本文が空で、添付も分からないときの文 (D-170)。添付の情報が間に合わなかったのか、添付が消されたのかは
         * 分からないので、「添付」とは言わない
         */
        const val NO_BODY = "(本文なし)"

        private val WHITESPACE = Regex("""\s+""")
    }
}
