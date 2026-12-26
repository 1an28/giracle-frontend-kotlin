package com.giracle.android

import android.content.Context
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.ServerConfig
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.SessionEnd
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.data.net.readable
import com.giracle.android.data.net.serverText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import java.io.File

/** 画面の大分類 */
sealed interface AppPhase {
    /** 保存済みセッションを確認中 */
    data object Starting : AppPhase
    /** サーバー URL とログインが必要 */
    data object SignedOut : AppPhase
    /** ログイン済み。初期データを読み込み中か完了 */
    data class SignedIn(val userId: String, val ready: Boolean, val error: String? = null) : AppPhase
}

/**
 * 依存関係の入れ物。DI ライブラリは使わず手で組み立てる (起動時間を短くするため)。
 * HTTP・WebSocket・画像読み込みで同じ OkHttpClient を共有する。
 */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext
    val prefs = Prefs(appContext)
    /**
     * アプリ全体の裏の処理。想定していない例外が 1 つの処理から漏れても、アプリごと落とさずに記録だけする
     * (Android では、処理器の無い launch の例外はアプリを落とす)。e2e は logcat に [UNCAUGHT_TAG] が出たら失敗にする
     */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e(UNCAUGHT_TAG, "uncaught in app scope", e) },
    )

    private val requestBudget = com.giracle.android.data.net.RequestBudget(prefs.requestMemory)
    val http: OkHttpClient = buildOkHttp(prefs, File(appContext.cacheDir, "http"), requestBudget)
    /** 画像用。回数制限の手前で待たせても、ほかの問い合わせを止めない (D-194) */
    val imageHttp: OkHttpClient = com.giracle.android.data.net.imageHttp(http)

    @Volatile var endpoint: Endpoint = Endpoint.parse(prefs.serverUrl ?: DEFAULT_SERVER, prefs.directBackend)
        ?: Endpoint.parse(DEFAULT_SERVER)!!
        private set

    val api = GiracleApi(http, endpoint)
    val ws = WsClient(
        http, scope,
        urlMemory = object : WsClient.UrlMemory {
            override fun load(): String? = prefs.wsUrl
            override fun save(url: String) { prefs.wsUrl = url }
        },
    ) { endpoint }

    /** プッシュ通知の登録が一時的に失敗したときのやり直し (#93、D-077) */
    val pushRetry = com.giracle.android.notify.PushRegistrationRetry(scope) { vapid ->
        withContext(Dispatchers.IO) { org.unifiedpush.android.connector.UnifiedPush.register(appContext, vapid = vapid) }
    }

    /**
     * アプリの画面が前面にあるか (GiracleApp が切り替える)。プッシュで裏から起きたプロセスでは false のまま。
     * 以前は ChatStore の既定値 (true) のままになり、プッシュ通知を「画面内で知らせる」扱いで捨てていた (D-019 の e2e で発見)。
     */
    @Volatile var inForeground = false
        private set

    fun setForeground(fg: Boolean) {
        inForeground = fg
        if (!fg) openedFrom = null
        else unchecked401?.let { t -> unchecked401 = null; scope.launch { onUnauthorized(t) } }
        store.appInForeground = fg
    }

    /** 他の人がアイコンを変えたら表示を替える (#148、D-082) */
    val avatars = com.giracle.android.data.AvatarFreshness(imageHttp, scope, object : com.giracle.android.data.AvatarFreshness.IconCache {
        private val loader get() = coil3.SingletonImageLoader.get(appContext)
        override fun diskBytes(url: String): ByteArray? {
            val disk = loader.diskCache ?: return null
            return disk.openSnapshot(url)?.use { snap -> disk.fileSystem.read(snap.data) { readByteArray() } }
        }
        override fun inMemory(url: String): Boolean = loader.memoryCache?.keys?.any { it.key == url } == true
        override fun evict(url: String) {
            loader.diskCache?.remove(url)
            val mem = loader.memoryCache ?: return
            mem.keys.filter { it.key == url }.forEach { mem.remove(it) }
        }
    })
    /** Coil の読み込みに使う。取ったばかりのアイコンを、確かめのためにもう一度取らない (D-201) */
    val imageLoads: OkHttpClient by lazy { imageHttp.newBuilder().apply { interceptors().add(0, avatars.loads) }.build() }

    /**
     * 新しい版の確認 (#147、D-086)。Giracle サーバー用の [http] は使わない (GitHub に Giracle の認証情報を送らない)。
     * 状態は別の保存先に置く (ログアウトしても消さない)
     */
    val updates = com.giracle.android.data.UpdateChecker(
        url = BuildConfig.UPDATE_CHECK_URL,
        currentVersion = BuildConfig.VERSION_NAME,
        store = object : com.giracle.android.data.UpdateChecker.Store {
            private val sp by lazy { appContext.getSharedPreferences("giracle_update", Context.MODE_PRIVATE) }
            override fun read(): String? = sp.getString("state", null)
            override fun write(json: String) { sp.edit().putString("state", json).apply() }
        },
        scope = scope,
        enabledSetting = { prefs.settings.value.checkUpdates },
    )

    /** 添付のファイルをほかのアプリで開く (D-181) */
    val openFiles = com.giracle.android.ui.common.OpenFiles(this)

    /** 電波が無くて送れなかったメッセージ (#30、D-029) */
    val outbox = com.giracle.android.data.Outbox(File(appContext.filesDir, "outbox.json"))

    internal val outboxSender = object : com.giracle.android.data.Outbox.Sender {
        override suspend fun send(item: com.giracle.android.data.OutboxItem): String =
            store.send(item.channelId, item.text, item.fileIds, item.replyTo).id
        override suspend fun recent(channelId: String) = store.recentForResend(channelId)
        override val myUserId: String? get() = store.me.value?.id ?: prefs.userId
    }

    /** 送信待ちを送る。[only] を指定したらそれだけ (利用者が「今すぐ送る」を選んだとき) */
    fun flushOutbox(only: String? = null) {
        if (_phase.value !is AppPhase.SignedIn || outbox.items.value.isEmpty()) return
        // 送り直しのきっかけを記録する (e2e の失敗の手がかり、#101)
        android.util.Log.i("Outbox", "flush requested: items=${outbox.items.value.size} only=${only != null}")
        scope.launch { outbox.flush(outboxSender, only) }
    }

    /** 送信待ちを送り、送り終える (か失敗する) まで待つ ([com.giracle.android.notify.OutboxJob]) */
    suspend fun flushOutboxNow() {
        if (_phase.value is AppPhase.SignedIn) outbox.flush(outboxSender)
    }

    /** つながれば送れる送信待ちがあるか */
    fun outboxNeedsNetwork(): Boolean =
        _phase.value is AppPhase.SignedIn && !outbox.refusedLogin && outbox.items.value.any { it.error == null && it.uploading == 0 }

    /** 送信待ちの 1 件だけを送り、送り終える (か失敗する) まで待つ */
    suspend fun flushOutboxItem(localId: String) { outbox.flush(outboxSender, localId) }

    /** 添付のアップロードを待っている発言 (D-173) */
    val waitingSends = com.giracle.android.ui.channel.WaitingSends(this)

    private fun newStore() =
        ChatStore(api, ws, prefs, scope) { inForeground || prefs.settings.value.keepConnection }.also { it.appInForeground = inForeground }

    private val _store = MutableStateFlow(newStore())
    /** ログアウトのたびに作り直す。画面側はこれを購読する */
    val storeFlow: StateFlow<ChatStore> = _store
    val store: ChatStore get() = _store.value

    private val _phase = MutableStateFlow<AppPhase>(AppPhase.Starting)
    val phase: StateFlow<AppPhase> = _phase

    private val _loading = MutableStateFlow(false)
    /** サーバーからの読み込み ([loadSession]) の最中か。失敗の表示で「やり直している」ことを出すため */
    val loading: StateFlow<Boolean> = _loading
    /** 動いている読み込み。同時に 2 つ走らせない (回線の復帰・WebSocket の接続・前面への切り替えが重なっても 1 回) */
    private var loadJob: kotlinx.coroutines.Job? = null
    /**
     * 読み込みの最中に、やり直しのきっかけ (回線の復帰・WebSocket の接続など) が来た印。その読み込みが失敗したら、もう 1 回やり直す。
     * 捨てると、回線が戻った直後の読み込みが失敗し、その間に WebSocket がつながり終えていた場合に、次のきっかけが来なくなる
     */
    private val retryAfterLoad = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * 回線の失敗で読み込みが失敗したときの、時間をおいたやり直し (#218、D-110)。待っている間だけ持つ。
     * 次の読み込みが始まったら・ログアウトしたら取り消す。触るのは synchronized(this) の中だけ
     */
    private var autoRetryJob: kotlinx.coroutines.Job? = null
    /** 動いている読み込みが、黙って動かしている自動のやり直しか。触るのは synchronized(this) の中だけ */
    private var loadQuiet = false
    /** 続けて自動でやり直した回数。読み込みの成功と、外からのきっかけ ([retryLoad]) で 0 に戻す。触るのは synchronized(this) の中だけ */
    private var autoRetryCount = 0
    /** 自動のやり直しまでの待ち時間 (D-110)。テストで縮めるために書き換えられる */
    internal var autoRetryDelaysMs: List<Long> = AUTO_RETRY_DELAYS_MS

    private var snapshotJob: kotlinx.coroutines.Job? = null
    // init の中で起こす処理から使うので、init より前に置く
    private val snapshotFile = com.giracle.android.data.SafeFile(java.io.File(appContext.filesDir, "snapshot.json"))
    /** 書くのを待っているスナップショット。null は「書くものが無い」(書き終えた後・ログアウト後) */
    private val snapshotToSave = MutableStateFlow<com.giracle.android.data.Snapshot?>(null)
    @Volatile private var sessionLoadStarted = false
    /** ログインの終わり (書きかけのものを残す・捨てる) と、入り直しの引き継ぎを重ねない (D-186) */
    private val endLock = Any()

    init {
        val uid = prefs.userId
        if (prefs.hasToken && uid != null && prefs.serverUrl != null) {
            // 保存済みセッションで即座にメイン画面へ (確認は裏で行う)
            _phase.value = AppPhase.SignedIn(uid, ready = false)
            // 前回の内容を先に出す。サーバーの最新への置き換えは、画面を開いたときか常時接続のときに始める
            // (プッシュで裏から起きたときに、通信と接続を始めないため。ensureSessionLoaded)
            snapshotJob = scope.launch { readSnapshot(uid)?.let { store.restore(it) } }
        } else {
            _phase.value = AppPhase.SignedOut
            // 入り直さないまま日がたったら、残したものを捨てる (D-186)
            if (prefs.kept?.isTooOld() == true) scope.launch(Dispatchers.IO) {
                synchronized(endLock) { if (prefs.kept?.isTooOld() == true) { discardWritten(); prefs.clearSession() } }
            }
        }
        scope.launch {
            // ログイン状態の移り変わりを記録する (e2e の失敗の手がかり)
            _phase.collect { android.util.Log.i("GiracleNav", "phase $it") }
        }
        scope.launch {
            // つながったら送信待ちを送る (#30)。読み込みに失敗していたら (圏外で起動したなど) やり直す (#82)
            ws.state.collect {
                if (it == com.giracle.android.data.net.WsClient.State.Connected) {
                    flushOutbox()
                    retryLoadIfFailed()
                }
            }
        }
        scope.launch {
            // 送信待ちがある間は、つながったら OS に起こしてもらう。返信の知らせも、箱の中身に合わせる (D-202)
            var waiting = emptySet<String>()
            var first = true
            outbox.items.collect { items ->
                val now = items.filter { it.error == null && it.uploading == 0 }.mapTo(HashSet()) { it.localId }
                if (_phase.value is AppPhase.SignedIn && (now - waiting).isNotEmpty()) com.giracle.android.notify.OutboxJob.schedule(appContext, keepExisting = first)
                else if (now.isEmpty() && waiting.isNotEmpty()) com.giracle.android.notify.OutboxJob.cancel(appContext)
                if (now != waiting) com.giracle.android.notify.Notifier.updateWaiting(appContext, items)
                waiting = now
                first = false
            }
        }
        scope.launch(Dispatchers.IO) {
            // 背面に回ったときのスナップショットを書く。書き込みはこの 1 本だけで行い、重ならない (#67)。
            // 書いている間に次が来たら、書き終えてから最新の 1 つだけを書く (StateFlow は途中の値を飛ばす)
            snapshotToSave.collect { if (it != null) writeSnapshot() }
        }
        // 1 つずつ処理する (同時に何件断られても、確かめは重ならない)
        scope.launch { prefs.unauthorized.collect { onUnauthorized(it) } }
        scope.launch {
            // 「セッション切れ」通知を監視 (ストアが作り直されたら付け替える)
            _store.collectLatest { s -> s.sessionExpired.collect { if (it) endSession(s, s.sessionEndBody) } }
        }
    }


    /** 背面にいる間に 401 で断られたトークン。前面に戻ったら確かめる */
    @Volatile private var unchecked401: String? = null

    /**
     * 使っている途中の問い合わせが 401 で断られた (D-190)。ログインを 1 度確かめ、無効なら [endSession] に進む。
     * 背面では確かめない: ログインを終わらせるとプッシュ通知の登録も解くので、期限が切れた後もまだ届いている通知が、黙って止まってしまう
     */
    private suspend fun onUnauthorized(token: String) {
        val s = store
        if (_phase.value !is AppPhase.SignedIn || token != prefs.token || s.sessionExpired.value) return
        if (!inForeground) unchecked401 = token
        // 回数制限で消されたと分かっているので、確かめない (聞くほど、未ログインの回数に数えられる。D-194)
        else if (prefs.isDead(token)) s.expire()
        else s.checkSession()
    }

    private fun readSnapshot(userId: String): com.giracle.android.data.Snapshot? = runCatching {
        val text = snapshotFile.readText() ?: return null
        val s = com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.Snapshot.serializer(), text)
        // 別ユーザー・別サーバーのものは使わない
        if (s.userId == userId && prefs.serverUrl != null) s else null
    }.getOrNull()

    /** アプリが背面に回ったときに呼ぶ。書き込みは裏の 1 本 (init) が行う */
    fun saveSnapshot() {
        snapshotToSave.value = store.snapshot() ?: return
    }

    private fun writeSnapshot() {
        var written: com.giracle.android.data.Snapshot? = null
        try {
            // 書く直前の最新を書く。ログアウトで null になっていたら書かない (前のユーザーの内容を戻さない)
            snapshotFile.write {
                written = snapshotToSave.value
                written?.let { com.giracle.android.data.net.AppJson.encodeToString(com.giracle.android.data.Snapshot.serializer(), it) }
            }
        } catch (e: java.io.IOException) {
            android.util.Log.w("GiracleSnapshot", "save failed", e)
        }
        // 書き終えたものは手放す (メモリに持ち続けない)。その間に次が来ていれば残り、もう一度書く
        written?.let { snapshotToSave.compareAndSet(it, null) }
    }

    fun setServer(url: String, direct: Boolean): Boolean {
        val ep = Endpoint.parse(url, direct) ?: return false
        if (ep.origin != endpoint.origin) requestBudget.onServerChanged()
        endpoint = ep
        api.endpoint = ep
        prefs.serverUrl = url.trim()
        prefs.directBackend = direct
        return true
    }

    /** ログイン前のサーバー確認 */
    suspend fun probeServer(): ServerConfig = api.serverConfig()

    suspend fun signIn(username: String, password: String) {
        val serverAtSignIn = endpoint.origin
        val r = api.signIn(username, password)
        // ここに戻る前に、呼び出し元 (ログイン画面) は画面から外れて取り消されていることがある。続きが要る処理をここに書かない (D-215)
        takeOverKept(r.userId, serverAtSignIn).join()
    }

    suspend fun signUp(username: String, password: String, invite: String?) {
        try {
            api.signUp(username, password, invite)
        } catch (e: ApiException) {
            // 前の試みで登録だけ済み、応答が失われていることがある (#329、D-193)。同じ名前とパスワードで入れれば、自分のもの
            if (serverText(e.body) != "User already exists") throw e
            try { return signIn(username, password) } catch (_: ApiException) { throw e }
        }
        signIn(username, password)
    }

    /**
     * 読み込みを始める。もう動いていれば、それを返す (2 つ走らせない。そのかわり、失敗したらもう 1 回やり直す印を付ける)。
     * [quiet] は時間をおいた自動のやり直し (D-110)。やり直し中の表示 ([loading]) を出さない
     * (前回の内容や失敗の表示を出している画面を、数秒ごとに「つないでいます…」と切り替えてちらつかせないため)
     */
    private fun startLoad(userId: String, before: kotlinx.coroutines.Job? = null, quiet: Boolean = false): kotlinx.coroutines.Job = synchronized(this) {
        loadJob?.takeIf { it.isActive }?.let {
            if (quiet) return it
            if (!loadQuiet) {
                retryAfterLoad.set(true)
                return it
            }
            // 黙って動いている自動のやり直しに、つながりそうだという知らせ・利用者の操作が来たら、取り消して始め直す。
            // 圏外の間に始めた試みは接続の時間切れ (10 秒) を待っていることがあり、それに付くと復帰が遅れるため。
            // 取り消した読み込みの後始末は、loadJob が替わっているので何もしない (下の finally)
            it.cancel()
        }
        retryAfterLoad.set(false)
        loadQuiet = quiet
        // 待っている自動のやり直しは要らなくなる (この読み込みが失敗したら、そこから数え直して積む)
        autoRetryJob?.cancel()
        autoRetryJob = null
        if (!quiet) _loading.value = true
        lateinit var job: kotlinx.coroutines.Job
        job = scope.launch {
            var retryable = false
            try {
                before?.join() // 前回の内容を出し終えてから最新に置き換える (逆になると古い内容で上書きされる)
                retryable = loadSession(userId)
            } finally {
                // 「動いている」をやめることと、最中に来たきっかけでやり直すかの判断を、同じロックの中で行う。
                // 分けると、判断の後・終わる前に来たきっかけが、終わりかけの読み込みに付いたまま捨てられる (レビューで見つけた)。
                // ログアウトで取り消された古い読み込みは、後から始めた読み込みの印を消さない (loadJob === job)
                val again = synchronized(this@AppGraph) {
                    if (loadJob !== job) return@synchronized false
                    loadJob = null
                    _loading.value = false
                    val failed = !job.isCancelled && (_phase.value as? AppPhase.SignedIn)?.error != null
                    when {
                        retryAfterLoad.getAndSet(false) && failed -> true
                        // 回線の失敗なら、きっかけを待たずに間をおいてやり直す (#218)
                        failed && retryable -> { scheduleAutoRetry(userId); false }
                        else -> false
                    }
                }
                if (again) startLoad(userId)
            }
        }
        loadJob = job
        job
    }

    /**
     * 回線の失敗で読み込みが失敗したら、間をおいてやり直す (#218、D-110)。待ち時間は [autoRetryDelaysMs] の順に延ばし、
     * 使い切ったら止める (その後は回線の復帰・前面・WebSocket の接続・「再試行」のきっかけでやり直す)。
     * 以前はきっかけが来なければやり直さず、ログインの直後に 1 件つながらなかっただけで、リアルタイムの受信が始まらないままになった。
     * synchronized(this) の中で呼ぶ
     */
    private fun scheduleAutoRetry(userId: String) {
        val delays = autoRetryDelaysMs
        if (autoRetryCount >= delays.size) {
            android.util.Log.i(LOAD_TAG, "auto retry: gave up after $autoRetryCount")
            return
        }
        // 多くの端末がサーバーの復帰に合わせて一斉に来ないよう、待ち時間を ±25% ずらす (Signal の BackoffUtil と同じ幅)
        val wait = (delays[autoRetryCount++] * kotlin.random.Random.nextDouble(0.75, 1.25)).toLong()
        android.util.Log.i(LOAD_TAG, "auto retry #$autoRetryCount in ${wait}ms")
        autoRetryJob = scope.launch {
            kotlinx.coroutines.delay(wait)
            val self = currentCoroutineContext()[kotlinx.coroutines.Job]
            synchronized(this@AppGraph) {
                // 待ち終えた直後に、ほかの読み込みが始まって取り消されていたら何もしない (そちらが失敗すれば、新しく積み直している)
                if (autoRetryJob !== self) return@launch
                autoRetryJob = null
                // 背面にいて常時接続でもなければ、ここではやり直さない (電池。前面に戻ったら onStart がやり直す)
                if (!inForeground && !prefs.settings.value.keepConnection) return@launch
                val p = _phase.value as? AppPhase.SignedIn ?: return@launch
                if (p.userId == userId && p.error != null) startLoad(userId, quiet = true)
            }
        }
    }

    /** 読み込む。時間をおけば直りうる失敗 (回線の失敗・5xx) なら true を返す (自動でやり直す、D-110) */
    private suspend fun loadSession(userId: String): Boolean {
        val from = store
        try {
            from.initialLoad(userId)
            // ログアウトで取り消されていたら、前のユーザーの状態を書き戻さない (取り消しは次の中断点まで効かないため)
            currentCoroutineContext().ensureActive()
            _phase.value = AppPhase.SignedIn(userId, ready = true)
            synchronized(this) { autoRetryCount = 0 }
            // サーバーに届くと分かったので、送信待ちも送る。WebSocket がつながらなくても送れるように (#101)
            flushOutbox()
            // 開いているチャンネルが前回の内容のまま (圏外で開いて取り直せなかった) なら、ここで最新にする (#82)
            store.refreshOpenChannel()
            return false
        } catch (e: ApiException) {
            currentCoroutineContext().ensureActive()
            if (e.isUnauthorized) endSession(from, e.body)
            else _phase.value = AppPhase.SignedIn(userId, ready = false, error = e.readable())
            // 4xx は待っても直らないので、今までどおりきっかけを待つ。5xx (中継の 502 など) はサーバーが戻れば直る
            return e.code >= 500
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // 取り消しは失敗ではない
        } catch (e: java.io.IOException) {
            // 回線の失敗 (つながらない・時間切れ・途中で切れた)。ApiException もこの仲間なので、上で先に受ける
            currentCoroutineContext().ensureActive()
            _phase.value = AppPhase.SignedIn(userId, ready = false, error = e.readable())
            return true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            _phase.value = AppPhase.SignedIn(userId, ready = false, error = e.readable())
            return false
        }
    }

    /**
     * 保存済みのセッションで起動したときの、サーバーからの読み込みを始める (1 回だけ)。
     * MainActivity の起動・前面への切り替え・常時接続のサービスから呼ぶ。プッシュの受信だけでは呼ばない。
     */
    fun ensureSessionLoaded() {
        val p = _phase.value as? AppPhase.SignedIn ?: return
        synchronized(this) {
            if (sessionLoadStarted || p.ready) return
            sessionLoadStarted = true
        }
        startLoad(p.userId, before = snapshotJob)
    }

    /**
     * 失敗した読み込みをやり直す (「再試行」)。失敗の表示 (error) は、やり直しが終わるまで残す。
     * 消すと、前回の内容を出していた画面が「読み込み中」に戻り、また失敗するとちらつくため。やり直し中かは [loading] で出す
     */
    fun retryLoad() {
        val p = _phase.value as? AppPhase.SignedIn ?: return
        if (p.ready) return
        // 外からのきっかけ (つながりそうだという知らせ・利用者の操作) なので、自動のやり直しの数を数え直す (D-110)
        synchronized(this) { autoRetryCount = 0 }
        startLoad(p.userId)
    }

    /**
     * 読み込みに失敗したままなら、やり直す (#82)。回線が戻ったとき・WebSocket がつながったとき・前面に戻ったときに呼ぶ。
     * 圏外で起動すると読み込みが失敗し、以前は利用者が「再試行」を押すまで最新にならなかった
     */
    fun retryLoadIfFailed() {
        val p = _phase.value as? AppPhase.SignedIn ?: return
        if (p.error != null) retryLoad()
    }

    suspend fun signOut() {
        // サーバーから端末の登録を消すにはログイン中のトークンが要るので、ログアウトより先に解く
        com.giracle.android.notify.PushRegistrar.onSignOut(appContext, this)
        runCatching { api.signOut() }
        signOutLocal()
    }

    /** 書きかけのもの (下書き・編集の途中・送信待ち) を全部捨てる */
    private fun discardWritten() {
        com.giracle.android.ui.channel.Drafts.clear(appContext)
        waitingSends.clear()
        outbox.clear()
    }

    /**
     * サーバーに 401 ([body]) で断られ、[from] のログインが無効になった。期限切れなら、書きかけのものを残して入り直してもらう。
     * ほかの端末から消された・BAN なら、今までどおり全部消す。理由が分からなければ残す (D-186)
     */
    private suspend fun endSession(from: ChatStore, body: String) {
        val end = askSessionEnd(body)
        currentCoroutineContext().ensureActive()
        synchronized(endLock) {
            // 調べている間にログアウトした・もう一方のきっかけで済んだ
            if (store !== from) return
            val uid = prefs.userId
            val opened = openedFrom?.takeIf { it.first == prefs.lastChannelId }
            signOutLocal(
                if (end == SessionEnd.Revoked || uid == null) null
                else com.giracle.android.data.KeptSession(
                    serverUrl = prefs.serverUrl.orEmpty(), direct = prefs.directBackend, userId = uid,
                    username = from.me.value?.name, at = System.currentTimeMillis(), expired = end == SessionEnd.Expired, limited = prefs.rateLimited,
                    openChannelId = opened?.first, openMessageId = opened?.second,
                ),
            )
            // 常時接続のまま背面で切れた。新着が届かなくなるので、黙って止めずに知らせる (D-190)
            if (!inForeground) com.giracle.android.notify.Notifier.postSessionEnded(appContext)
        }
    }

    private suspend fun askSessionEnd(body: String): SessionEnd = when {
        SessionEnd.isBanned(body) -> SessionEnd.Revoked
        // 端末の鍵が消えてトークンを読めない・通信の回数制限で消された。どちらもサーバーに聞くと「無効」としか返らない
        prefs.token == null || prefs.rateLimited -> SessionEnd.Unknown
        else -> SessionEnd.ask(http, endpoint)
    }

    /**
     * 通知からの返信が、ログインが切れていて ([e] が 401・回数制限の 429) 断られたのなら、文を送信待ちに残してよいか。
     * ログインの終わりとしては扱わない (次にアプリを開いたときに分かる)
     */
    suspend fun keepsReplyAfter(e: Exception): Boolean {
        if (e !is ApiException) return false
        // ログインを終わらせる処理の途中を見ない (印が消えた後で画面の状態が替わる前に読むと、文を捨ててしまう)
        synchronized(endLock) {
            if (_phase.value == AppPhase.SignedOut) return prefs.kept != null
            if (prefs.rateLimited && (e.code == 429 || e.isUnauthorized)) return true
        }
        return e.isUnauthorized && askSessionEnd(e.body) != SessionEnd.Revoked
    }

    /** ログインできた [userId] が、残したものの持ち主なら引き継ぎ、違えば捨ててから、画面をログイン済みにして読み込みを始める (D-186) */
    private suspend fun takeOverKept(userId: String, server: okhttp3.HttpUrl): kotlinx.coroutines.Job = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
        // 引き継ぐ前に書き終える (間でアプリが終わっても、次の起動で古いものを送らない)。違う人なら、この後で捨てる
        if (prefs.kept?.userId == userId) outbox.holdOld()
        synchronized(endLock) {
            val k = prefs.kept
            val same = k != null && k.userId == userId && !k.isTooOld() && Endpoint.parse(k.serverUrl, k.direct)?.origin == server
            if (!same) discardWritten()
            openAfterSignIn = if (same) k?.openChannelId?.let { it to k.openMessageId } else null
            prefs.startSession(userId, restore = same)
            com.giracle.android.notify.Notifier.cancelSessionEnded(appContext)
            if (k != null) android.util.Log.i("GiracleSession", "kept: ${if (same) "restored" else "discarded"}")
            // 呼び出し元 (ログイン画面) が取り消されても、トークンだけ保存されてログイン画面のまま、にならないよう、続けてここで行う
            sessionLoadStarted = true
            _phase.value = AppPhase.SignedIn(userId, ready = false)
            // 読み込みはアプリの scope で行い、呼び出し元はその完了を待つだけにする。ログイン画面の scope で読み込むと、
            // 画面が外れたときに途中で止まる (#12)。始めるのもここで行う。戻ってから始めると、始まらないことがある (D-215)
            startLoad(userId)
        }
    }

    /**
     * [from] で始めた送信の後始末 (下書き・送信待ちへの書き込み) を、今してよいか。同じログインの間か、
     * ログインが切れて残した (その後、同じ人が入り直した) ときだけ。ほかの人の所には書かない (#74、D-186)
     */
    fun mayWriteFor(from: ChatStore, userId: String?): Boolean {
        if (store === from) return true
        if (!from.endedKeeping || userId == null) return false
        return (prefs.kept?.userId ?: prefs.userId) == userId
    }

    /** 通知などから開いた (チャンネル, 発言)。開いている間にログインが切れたら、入り直した後に開き直す。背面に回ったら忘れる */
    @Volatile var openedFrom: Pair<String, String?>? = null
    @Volatile private var openAfterSignIn: Pair<String, String?>? = null

    /** 入り直した後に開く発言 (1 度だけ渡す) */
    fun takeOpenAfterSignIn(): Pair<String, String?>? = openAfterSignIn.also { openAfterSignIn = null }

    /** [kept] を渡したら、書きかけのものを消さずに、その人のものとして残す (D-186) */
    private fun signOutLocal(kept: com.giracle.android.data.KeptSession? = null): Unit = synchronized(endLock) {
        // セッション切れでも、前のユーザー宛ての通知を受け続けないよう配信先の登録を解く
        pushRetry.reset()
        if (prefs.pushEndpoint != null) {
            prefs.pushEndpoint = null
            scope.launch(Dispatchers.IO) { runCatching { org.unifiedpush.android.connector.UnifiedPush.unregister(appContext) } }
        }
        // 前のユーザーの読み込みを止める。残すと、次のログインが「もう動いている読み込み」としてそれを待ってしまう (startLoad)
        synchronized(this) {
            loadJob?.cancel()
            loadJob = null
            _loading.value = false
            autoRetryJob?.cancel()
            autoRetryJob = null
            autoRetryCount = 0
        }
        store.stop()
        store.endedKeeping = kept != null
        openedFrom = null
        openAfterSignIn = null
        prefs.clearSession(kept)
        if (kept == null) discardWritten()
        else {
            com.giracle.android.ui.channel.Drafts.persistAll(appContext)
            waitingSends.clear()
            outbox.detachUploads()
            scope.launch { outbox.saveNow() }
        }
        // 「新着をリアルタイムで受け取っています」の常駐通知も下ろす。入り直したら Root がまた始める
        com.giracle.android.notify.ConnectionService.sync(appContext, false)
        com.giracle.android.ui.ChannelShortcuts.clear(appContext)
        com.giracle.android.notify.Notifier.signOut(appContext)
        snapshotToSave.value = null
        snapshotFile.delete()
        scope.launch(Dispatchers.IO) {
            com.giracle.android.ui.common.OpenFiles.clear(appContext)
            com.giracle.android.ui.common.ShareFiles.clear(appContext)
        }
        // 状態を捨てて作り直す
        _store.value = newStore()
        sessionLoadStarted = false
        _phase.value = AppPhase.SignedOut
    }

    companion object {
        const val DEFAULT_SERVER = "http://localhost"
        const val UNCAUGHT_TAG = "GiracleUncaught"
        private const val LOAD_TAG = "GiracleLoad"
        /**
         * 読み込みが回線の失敗で失敗したときの、自動のやり直しまでの待ち時間 (#218、D-110)。8 回・合わせて約 4 分で止める。
         * 1 回のやり直しは問い合わせ 10 件なので、サーバーが落ちたままでも 80 件で止まる
         */
        val AUTO_RETRY_DELAYS_MS = listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L, 60_000L)
    }
}
