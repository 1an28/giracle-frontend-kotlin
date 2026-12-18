package com.giracle.android.data.net

import android.util.Log
import com.giracle.android.data.model.WsFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.random.Random

/**
 * Giracle の WebSocket (`/api/ws` か `/ws`、[Endpoint.wsUrls])。
 *
 * - 認証は Cookie (OkHttp の TokenInterceptor が付ける)。
 * - バックエンドは Origin ヘッダが無いと 403 を返すため、サーバー URL から作った Origin を付ける。
 * - 切断されたら指数バックオフ (最大 30 秒) + ジッターで再接続する。
 * - "ERROR" シグナル (トークン無効など) を受けたら再接続しない。
 * - つなぎ先の候補が 2 つある (#259、D-135)。覚えている方 (無ければ `/api/ws`) から試し、HTTP の応答が 101 でなければ
 *   (404・HTML の 200・401/403 など)、待たずにもう一方を試す。どちらも 101 にならなければ、401/403 があれば
 *   [State.AuthError]、無ければいつもの待ち時間を置いてつなぎ直す。つながった方を [urlMemory] に覚え、次から先に使う。
 *   つながったことの無い方が返事なしのまま固まった (見張りで捨てた) ときも、次はもう一方を試す。
 *   覚えている URL が無いサーバーへの最初の 1 回だけ、見張りを [firstProbeWatchdogMs] に縮める。
 */
class WsClient(
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
    /** この時間より長く「接続中」のままの試みは、回線が変わったとき ([nudge]) に捨ててやり直す (#101) */
    private val staleConnectMs: Long = 3_000L,
    /** この時間たっても「接続中」の試みは、回線の知らせを待たずに取り消して、いつものつなぎ直しに回す (#101) */
    private val connectWatchdogMs: Long = 20_000L,
    /**
     * 覚えている URL が無いサーバーへの最初の 1 回だけ、見張りをこの時間に縮める (#259、D-135)。
     * 古い構成の vite は `/api/ws` の申し込みに返事をしないので、[connectWatchdogMs] のままだと初めての接続が 20 秒遅れる。
     * 遅い回線 (片道 1 秒) で HTTPS の WebSocket が 101 になるまでの往復 3 回 (約 6 秒の見込み) より長くする
     */
    private val firstProbeWatchdogMs: Long = 8_000L,
    /** つながった WebSocket の URL を覚えておく先 (#259)。アプリでは端末に保存し、起動し直しても先に試す */
    private val urlMemory: UrlMemory = UrlMemory.InProcess(),
    private val endpointProvider: () -> Endpoint,
) {
    /** つながった WebSocket の URL を覚えておく先 */
    interface UrlMemory {
        fun load(): String?
        fun save(url: String)

        /** プロセスの間だけ覚える (テスト用・既定) */
        class InProcess : UrlMemory {
            @Volatile private var url: String? = null
            override fun load(): String? = url
            override fun save(url: String) { this.url = url }
        }
    }

    enum class State { Disconnected, Connecting, Connected, AuthError }

    private val _state = MutableStateFlow(State.Disconnected)
    val state: StateFlow<State> = _state

    private val _frames = MutableSharedFlow<WsFrame>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    val frames: SharedFlow<WsFrame> = _frames

    /** 再接続のたびに +1。購読側は「再接続したので取りこぼしを再取得する」判断に使う */
    private val _reconnects = MutableStateFlow(0)
    val reconnects: StateFlow<Int> = _reconnects

    @Volatile private var socket: WebSocket? = null
    @Volatile private var wanted = false
    /** 今の試みを始めた時刻 (経過時間の時計)。接続中のまま固まった試みを見分ける (#101) */
    @Volatile private var openedAt = 0L
    private var retryJob: Job? = null
    private var pingJob: Job? = null
    private var watchdogJob: Job? = null
    private var attempts = 0
    private var everConnected = false

    // つなぎ先の選び方 (#259)。どれも [lock] の中で読み書きする
    /** 今のサーバーの候補 ([Endpoint.wsUrls])。サーバーが替わったら選び直す */
    private var candidates: List<String> = emptyList()
    /** 次に (今) 試す候補の位置 */
    private var urlIndex = 0
    /** 覚えている (つながったことのある) URL */
    private var goodUrl: String? = null
    /** この回で続けて「101 でない応答」を受けた候補の数 */
    private var rejectedInRound = 0
    /** この回で 401/403 を返した候補の位置 (無ければ -1)。どの候補も 101 にならなかったとき、認証の失敗として扱う */
    private var authRejectedIndex = -1
    /** 今のサーバーで、縮めた見張り ([firstProbeWatchdogMs]) を使ったか。使うのは 1 回だけ (遅い回線で替え続けないため) */
    private var firstProbeUsed = false
    /**
     * 接続の状態 (socket・state・つなぎ直し) を変える処理をまとめて守る (#107)。
     * 呼ぶのはメインスレッド (start・stop・nudge)・アプリの scope (つなぎ直し・見張り)・OkHttp のスレッド (通知) で、
     * 以前は待ち時間の後のつなぎ直しと nudge が重なると、試みが 2 つ走り、古い方が閉じられずに残りえた
     */
    private val lock = Any()

    /**
     * WebSocket だけの Dispatcher を持つ (接続の置き場・Cookie・記録などは [client] と同じ)。
     * OkHttp の WebSocket は、つながっている間ずっと Dispatcher の 1 件として残り、同じサーバーへの同時の上限
     * ([MAX_REQUESTS_PER_HOST]) の枠を 1 つ持ち続ける。共有すると、起動時に問い合わせが 16 件出たとき、
     * 16 件目が前の 1 件が終わるまで 1 往復ぶん待った (D-099)
     */
    private val wsClient: OkHttpClient = client.newBuilder().dispatcher(okhttp3.Dispatcher()).build()

    fun start(): Unit = synchronized(lock) {
        wanted = true
        if (socket == null && _state.value != State.Connecting) {
            retryJob?.cancel()
            attempts = 0
            open()
        }
    }

    fun stop(): Unit = synchronized(lock) {
        wanted = false
        retryJob?.cancel()
        pingJob?.cancel()
        watchdogJob?.cancel()
        socket?.close(1000, null)
        socket = null
        _state.value = State.Disconnected
    }

    /**
     * 回線がつながったときなど、すぐに再接続を試す。
     * 接続中のまま [staleConnectMs] より経った試みも捨ててやり直す。圏外の間に始めた試みが固まり、
     * 電波が戻っても「接続中」のまま再接続されず、送信待ちが送られないことがあった (#101、e2e の記録で確かめた)
     */
    fun nudge(): Unit = synchronized(lock) {
        if (!wanted) return
        val stale = _state.value == State.Connecting && System.nanoTime() / 1_000_000 - openedAt > staleConnectMs
        if (_state.value == State.Disconnected || stale) {
            if (stale) {
                Log.i(TAG, "drop stale attempt")
                socket?.cancel()
                socket = null
            }
            retryJob?.cancel()
            attempts = 0
            open()
        }
    }

    /** [lock] の中で呼ぶ */
    private fun open() {
        // 前の試みが残っていたら閉じる (2 つ走らせない、#107)。外した後の通知は socket !== で無視される
        socket?.let { old -> socket = null; old.cancel() }
        val ep = endpointProvider()
        if (ep.wsUrls != candidates) {
            candidates = ep.wsUrls
            goodUrl = urlMemory.load()?.takeIf { it in candidates }
            urlIndex = goodUrl?.let { candidates.indexOf(it) } ?: 0
            firstProbeUsed = false
            newRound()
        }
        val watchdogMs = if (candidates.size > 1 && goodUrl == null && !firstProbeUsed) {
            firstProbeUsed = true
            minOf(firstProbeWatchdogMs, connectWatchdogMs)
        } else connectWatchdogMs
        val url = candidates[urlIndex]
        Log.i(TAG, "opening (attempt $attempts, ${url.substringAfter("://").substringAfter('/')})")
        openedAt = System.nanoTime() / 1_000_000
        _state.value = State.Connecting
        val req = Request.Builder()
            .url(url)
            .header("Origin", ep.originHeader)
            .build()
        val s = wsClient.newWebSocket(req, Listener(url))
        socket = s
        // 固まった試みの見張り。取り消すと onFailure が呼ばれ、onEnd から待ち時間を置いてつなぎ直す
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            delay(watchdogMs)
            synchronized(lock) {
            if (socket === s && _state.value == State.Connecting) {
                // 先に外してから取り消す。取り消しの通知 (onFailure) を待たない:
                // 名前解決の途中などでは、取り消しても通知がすぐには来ないため (外した後の通知は socket !== s で無視される)
                Log.i(TAG, "connect watchdog: drop stuck attempt")
                socket = null
                s.cancel()
                _state.value = State.Disconnected
                // つながったことのない候補が応答なしで固まったなら、次はもう一方を試す (古い構成の vite は、
                // 転送しない WebSocket を返事なしで放っておく。#259)。覚えている候補なら回線の詰まりとみて替えない
                if (candidates.size > 1 && candidates[urlIndex] != goodUrl) urlIndex = (urlIndex + 1) % candidates.size
                newRound()
                scheduleRetry()
            }
            }
        }
    }

    /** [lock] の中で呼ぶ */
    private fun newRound() {
        rejectedInRound = 0
        authRejectedIndex = -1
    }

    /**
     * [lock] の中で呼ぶ。つながる前に、HTTP の応答 ([code]、101 でない) で断られた。
     * まだ試していない候補があれば、待たずにそちらを試す
     */
    private fun onRejected(code: Int) {
        socket = null
        pingJob?.cancel()
        if ((code == 401 || code == 403) && authRejectedIndex < 0) authRejectedIndex = urlIndex
        rejectedInRound++
        if (rejectedInRound < candidates.size) {
            urlIndex = (urlIndex + 1) % candidates.size
            Log.i(TAG, "rejected with $code, trying the other path")
            open()
            return
        }
        // どの候補も 101 にならなかった
        val auth = authRejectedIndex
        newRound()
        if (auth >= 0) {
            // Origin 不一致やトークン無効。再接続しても直らない。次に始めるときは、認証で断った (バックエンドに届いた) 方から試す
            urlIndex = auth
            _state.value = State.AuthError
            return
        }
        urlIndex = (urlIndex + 1) % candidates.size
        _state.value = State.Disconnected
        scheduleRetry()
    }

    /** 待ち時間 (1 秒から倍々、最長 30 秒) を置いてつなぎ直す */
    private fun scheduleRetry() {
        if (!wanted) return
        val backoff = (1000L shl attempts.coerceAtMost(5)).coerceAtMost(30_000L)
        attempts++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(backoff + Random.nextLong(500))
            synchronized(lock) { if (wanted && socket == null) open() }
        }
    }

    private inner class Listener(private val url: String) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response): Unit = synchronized(lock) {
            if (webSocket !== socket) return
            attempts = 0
            newRound()
            if (goodUrl != url) {
                goodUrl = url
                urlMemory.save(url)
            }
            Log.i(TAG, "connected") // 送信待ちの送り直しのきっかけ (#101)
            _state.value = State.Connected
            if (everConnected) _reconnects.value += 1
            everConnected = true
            pingJob?.cancel()
            pingJob = scope.launch {
                // Web 版と同じ 20 秒間隔のアプリ層 ping
                while (isActive) {
                    delay(20_000)
                    webSocket.send("""{"signal":"ping","data":"ping"}""")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            val frame = runCatching { AppJson.decodeFromString(WsFrame.serializer(), text) }.getOrNull() ?: return
            if (frame.signal == "pong") return
            if (frame.signal == "ERROR") {
                Log.w(TAG, "server error: ${frame.data}")
                _state.value = State.AuthError
                wanted = false
                webSocket.close(1000, null)
                return
            }
            // 受け取った順に渡す。以前は 1 件ごとに launch しており、複数のスレッドで動くため
            // 「送信」より先に「編集」が届くなど、順番が入れ替わることがあった。
            // 普段は空きがあるので tryEmit で済む。詰まったときだけ受信スレッドを待たせる (取りこぼさない)
            if (!_frames.tryEmit(frame)) runBlocking { _frames.emit(frame) }
        }

        /**
         * サーバーが閉じる合図 (close フレーム) を送ってきた。OkHttp は自動では閉じ返さず、読み取りも止めるので、
         * ここで閉じ返さないと [onClosed] が来ない。サーバーの pong も読まれなくなり、OkHttp の ping が 2 回続けて失敗する
         * (25 秒 × 2、約 50 秒) まで切れたと気づけず、その間は新着が届かなかった (#264、D-137)。
         * 閉じ返せば、サーバーから受けた合図でも [onClosed] がすぐ呼ばれ、つなぎ直しに入る。
         * 合図の番号は返さない (1005 など、送れない番号を受けても例外にしないため)
         */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onEnd(webSocket)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "ws failure: ${t.message} (${response?.code})")
            val code = response?.code
            // つながる前に HTTP で断られた (つながった後の失敗では response は null)。
            // 101 なのに失敗した (Upgrade の見出しが無いなど) ときは、つなぎ先ではなく途中の問題とみて、いつものつなぎ直しに回す
            if (code != null && code != 101) {
                synchronized(lock) { if (webSocket === socket) onRejected(code) }
                return
            }
            onEnd(webSocket)
        }

        private fun onEnd(webSocket: WebSocket): Unit = synchronized(lock) {
            if (webSocket !== socket) return
            socket = null
            newRound()
            pingJob?.cancel()
            if (_state.value == State.AuthError) return
            _state.value = State.Disconnected
            scheduleRetry()
        }
    }

    companion object {
        private const val TAG = "GiracleWs"
    }
}
