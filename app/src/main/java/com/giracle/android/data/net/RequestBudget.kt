package com.giracle.android.data.net

import okhttp3.OkHttpClient
import java.io.IOException

/**
 * サーバーへの問い合わせを数え、回数制限に届く前に、急がないものから待たせる (D-194)。
 *
 * サーバーはログインごとに 60 秒で [DEFAULT_LIMIT] 回まで受け、超えるとログインそのものを消す。区切りは最初の 1 回から 60 秒で、
 * アプリからは見えない。そこで、応答を受け取ってから [WINDOW_MS] の間と、応答を待つ間のものを「まだ数えられている」とみなす。
 * サーバーが数えるのは送ってから応答までの間なので、同じ区切りに入りうるものは必ずこの中にある (途中の遅れや区切りの位置によらない)。
 */
class RequestBudget(private val memory: Memory? = null, private val now: () -> Long = { System.nanoTime() / 1_000_000 }, private val wall: () -> Long = System::currentTimeMillis) {
    /** 数えたものを端末に置く先。アプリが終わってすぐ開き直しても、前の分を忘れないため */
    interface Memory {
        fun load(): String?
        fun save(state: String)
    }

    /** 急がない順。[share] は、上限のどこまで使ってよいか */
    enum class Kind(val share: Double) {
        /** アイコン・バナーが替わったかの確かめ (D-082) */
        Check(0.5),
        Image(0.7),
        /** 検索の結果をアプリで絞るために、続けて取るページ (D-217)。探し続けても、チャンネルを開く分が残るようにする */
        Scan(0.8),
        /** 発言した人などの名前。画面を開くと人数分が一度に出る (D-209) */
        Name(0.9),
        /** 履歴・一覧など */
        Read(0.9),
        /** 送信・既読など、利用者の操作。残りは、アプリから見えない分のゆとり */
        Write(0.95);

        val low get() = this == Check || this == Image

        /** 一度にたくさん出るもの。合わせて [MAX_BULK_REQUESTS] まで */
        val bulk get() = low || this == Name
    }

    inner class Entry internal constructor(internal val token: String?, internal val kind: Kind) {
        /** null の間は応答待ち */
        internal var expiresAt: Long? = null
        private var sent = false

        /** 通信に出す直前に呼ぶ。OkHttp の中での送り直しも 1 回と数える */
        fun onSend(): Unit = synchronized(lock) {
            if (sent) entries += Entry(token, kind).also { it.expiresAt = now() + WINDOW_MS + LATE_MS } else sent = true
            noteAdded()
        }

        /** 応答を受け取った・失敗した。通信に出していなければ (控えから出たなど) 数えない */
        fun close(): Unit = synchronized(lock) {
            if (expiresAt != null) return
            expiresAt = now() + WINDOW_MS
            if (!sent) entries.remove(this)
            lock.notifyAll()
        }
    }

    private val lock = Object()
    private val entries = ArrayList<Entry>()
    /** 待っているもの。同じ急ぎ方の中では、来た順に通す */
    private val waiting = Kind.entries.associateWith { ArrayDeque<Any>() }
    private var token: String? = null
    private var loaded = false
    /** サーバーに断られて分かった、既定より低い上限 */
    private var learned: Int? = null
    private var learnedAt = 0L
    private var unsaved = 0
    private var savedAt = 0L

    private val limit get() = learned ?: DEFAULT_LIMIT

    /** 数える枠を 1 つ取る。上限の手前か、同時に送る数がいっぱいなら null。[force] なら必ず取る */
    fun tryEnter(token: String?, kind: Kind, force: Boolean = false): Entry? = synchronized(lock) {
        if (!force && waiting.getValue(kind).isNotEmpty()) null else take(token, kind, force)
    }

    private fun take(token: String?, kind: Kind, force: Boolean = false): Entry? {
        load()
        // 数えるのはログインごと。入り直したら 0 から。起き直した直後は、前と同じログインとみなす
        if (token != this.token) {
            if (this.token != null) entries.clear()
            this.token = token
        }
        val t = now()
        entries.removeAll { e -> e.expiresAt.let { it != null && it <= t } }
        if (!force) {
            if (entries.size >= (limit * kind.share).toInt()) return null
            if (kind != Kind.Write) {
                val flying = entries.filter { it.expiresAt == null && it.kind != Kind.Write }
                if (flying.size >= MAX_REQUESTS_PER_HOST || kind.bulk && flying.count { it.kind.bulk } >= MAX_BULK_REQUESTS) return null
            }
        }
        return Entry(token, kind).also { entries += it }
    }

    /** 空くまで待って枠を取る。待つ間に [stillWanted] が false になったら null */
    fun enter(token: String?, kind: Kind, stillWanted: () -> Boolean): Entry? {
        val queue = waiting.getValue(kind)
        val me = Any()
        synchronized(lock) { queue.addLast(me) }
        try {
            while (stillWanted()) {
                synchronized(lock) {
                    if (queue.first() === me) take(token, kind)?.let { return it }
                    try { lock.wait(POLL_MS) } catch (e: InterruptedException) { throw IOException("interrupted", e) }
                }
            }
            return null
        } finally {
            synchronized(lock) { queue.remove(me); lock.notifyAll() }
        }
    }

    /** 上限の手前のはずなのに断られた。このサーバーの上限は既定より低いとみて、次のログインから控えめにする */
    fun onLimited(): Unit = synchronized(lock) {
        learned = minOf(limit, (entries.size * 0.8).toInt()).coerceAtLeast(MIN_LIMIT)
        learnedAt = wall()
        save()
    }

    /** サーバーを替えた。低いとみた上限を忘れる */
    fun onServerChanged(): Unit = synchronized(lock) { load(); learned = null; save() }

    internal val size: Int get() = synchronized(lock) { entries.size }

    private fun noteAdded() {
        if (++unsaved >= SAVE_EVERY || now() - savedAt > SAVE_MS) save()
    }

    /** 「低いとみた上限,その時刻;忘れてよい時刻(秒):件数,…」。端末の時計で書く (起き直すと経過時間の時計は続かない) */
    private fun save() {
        val m = memory ?: return
        unsaved = 0; savedAt = now()
        val offset = wall() - now()
        val counts = entries.groupingBy { ((it.expiresAt ?: (now() + WINDOW_MS)) + offset) / 1000 + 1 }.eachCount()
        m.save("${learned ?: ""},$learnedAt;" + counts.entries.joinToString(",") { "${it.key}:${it.value}" })
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val s = memory?.load() ?: return
        runCatching {
            val (l, counts) = s.split(';')
            val (value, at) = l.split(',')
            if (value.isNotEmpty() && wall() - at.toLong() in 0..LEARNED_MS) { learned = value.toInt().coerceIn(MIN_LIMIT, DEFAULT_LIMIT); learnedAt = at.toLong() }
            for (c in counts.split(',')) {
                if (c.isEmpty()) continue
                val (sec, n) = c.split(':')
                // 端末の時計が戻っていても、1 区切りより長くは覚えない
                val left = (sec.toLong() * 1000 - wall()).coerceAtMost(WINDOW_MS)
                if (left > 0) repeat(n.toInt().coerceIn(0, DEFAULT_LIMIT)) { entries += Entry(null, Kind.Read).also { it.expiresAt = now() + left } }
            }
        }
    }

    companion object {
        /** サーバーの既定 (backend の .env.sample の RATE_LIMIT_AUTHORIZED_COUNT) */
        const val DEFAULT_LIMIT = 200
        /** 画像・確かめ・名前を同時に送る数。残り 3 件は、チャンネルを開くとき (履歴 2・ピン留め 1) のために空けておく */
        const val MAX_BULK_REQUESTS = 15
        /** サーバーの区切り (60 秒) に、取り消したものが遅れて届く分のゆとりを足したもの */
        private const val WINDOW_MS = 61_000L
        private const val LATE_MS = 30_000L
        private const val MIN_LIMIT = 40
        private const val POLL_MS = 100L
        private const val SAVE_EVERY = 10
        private const val SAVE_MS = 2_000L
        private const val LEARNED_MS = 7L * 24 * 60 * 60 * 1000
    }
}

/**
 * 同時に通信する数は [RequestBudget] が抑えるので、OkHttp の列は広く取る。狭いと、待っているものが列をふさぎ、
 * 待たなくてよいもの (送信・控えにある画像) まで後ろに並ぶ (D-194)
 */
internal fun wideDispatcher() = okhttp3.Dispatcher().apply { maxRequests = 256; maxRequestsPerHost = 256 }

/** 画像の読み込み (Coil) に付けると、一覧の画像より先に通す印。利用者が待っている 1 枚 (通知の写真・大きく開いた写真) に使う。通信には出さない */
const val URGENT_IMAGE_HEADER = "X-Giracle-Urgent"
val urgentImageHeaders: coil3.network.NetworkHeaders = coil3.network.NetworkHeaders.Builder().set(URGENT_IMAGE_HEADER, "1").build()

/**
 * 画像用のクライアント。接続・控え・Cookie は [http] と同じで、待ち列だけを分ける。
 * 画像は回数制限の手前で待たせるので、列が同じだと、送信などが後ろに並んでしまう (D-194)
 */
fun imageHttp(http: OkHttpClient): OkHttpClient = http.newBuilder()
    .dispatcher(wideDispatcher())
    .apply {
        interceptors().add(0) { chain ->
            val r = chain.request()
            val kind = r.tag(RequestBudget.Kind::class.java)
                ?: if (r.header(URGENT_IMAGE_HEADER) != null) RequestBudget.Kind.Read else RequestBudget.Kind.Image
            chain.proceed(r.newBuilder().removeHeader(URGENT_IMAGE_HEADER).tag(RequestBudget.Kind::class.java, kind).build())
        }
    }.build()
