package com.giracle.android.data.net

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** アプリ全体で 1 つだけ使う JSON 設定 */
val AppJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = false
}

/** サーバーがエラーを返したとき。[body] はサーバーの文言 (例: "Invalid token") */
class ApiException(val code: Int, val body: String) : IOException("HTTP $code: $body") {
    val isUnauthorized: Boolean get() = code == 401
}

/**
 * セッショントークンの保持役。
 * バックエンドは Cookie `token` で認証するが、Cookie Jar を使わず自前で付ける。
 * (WebSocket・画像読み込みにも同じヘッダを付けたいので、1 か所で管理する方が単純で速い)
 */
interface TokenStore {
    var token: String?

    /** 通信の回数制限で断られた。サーバーはそのトークンを消すので、次からは 401 になる (D-186) */
    fun onRateLimited(token: String) {}

    /** このトークンを付けた問い合わせが 401 で断られた。ログインが無効とは限らない (役割が足りないときもサーバーは 401 を返す。D-190) */
    fun onUnauthorized(token: String) {}

    /** 回数制限で消されたと分かっているトークンか。もう送っても無駄なので、送らない (D-194) */
    fun isDead(token: String?): Boolean = false
}

private val Request.isSignIn get() = url.encodedPath.endsWith("/user/sign-in")

/** ログインが無効になった理由を聞く問い合わせの印。止めている間も通す ([TokenInterceptor]) */
object SessionProbe

/**
 * すべてのリクエストに Cookie を付ける。トークンは [TokenReceiver] が受け取る。
 *
 * 回数制限 (D-194) のため、[budget] の枠を取ってから送る。また、トークンが無効になった後は、同じトークンで送り続けない。
 * サーバーは無効なトークンの問い合わせを「未ログイン」として回線 (IP) ごとに数え、60 秒で 25 回を超えると断り、35 回を超えると
 * その回線を登録して、ログインもできなくする。そこで、通信せずに、サーバーと同じ 401 をアプリの中で返す
 */
class TokenInterceptor(private val store: TokenStore, private val budget: RequestBudget) : Interceptor {
    /** 401 `Invalid token` で断られたトークン。確かめ (`verify-token`) が済むまで、ほかを送らない */
    @Volatile private var suspended: String? = null
    @Volatile private var suspendedAt = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val path = original.url.encodedPath
        val verify = path.endsWith("/user/verify-token")
        val ws = original.header("Upgrade") != null
        val kind = original.tag(RequestBudget.Kind::class.java)
            ?: if (original.method == "GET" && !verify) RequestBudget.Kind.Read else RequestBudget.Kind.Write
        val asksSession = verify || original.tag(SessionProbe::class.java) != null
        while (true) {
            val token = store.token
            // ログインしていないときの画像は、断られて未ログインの回数に数えられるだけなので送らない
            if (token == null && kind.low) return refused(original)
            if (token != null && store.isDead(token)) return refused(original).also { store.onUnauthorized(token) }
            val stopped = { token != null && (store.isDead(token) || !asksSession && isSuspended(token)) }
            if (stopped()) return refused(original)
            val entry = budget.tryEnter(token, kind, force = ws || verify || original.isSignIn) ?: run {
                // 控えにあるものは、待たずに出せる
                if (original.method == "GET" && !original.cacheControl.noCache) {
                    val cached = chain.proceed(original.newBuilder().cacheControl(CacheControl.Builder().onlyIfCached().build()).build())
                    if (cached.code != 504) return cached
                    cached.close()
                }
                val t0 = System.nanoTime()
                budget.enter(token, kind) { !chain.call().isCanceled() && store.token == token && !stopped() }
                    .also { NetTrace.held(path, (System.nanoTime() - t0) / 1_000_000) }
            }
            if (entry == null) {
                if (chain.call().isCanceled()) throw IOException("Canceled")
                continue // 待つ間に、ログインが替わった・無効になった
            }
            // 枠が空いたのは、前のものが断られて無効と分かったためかもしれない
            if (stopped()) {
                entry.close()
                continue
            }
            // 応答を見て、無効なら印を付けてから、次に枠を渡す (断られた後に続けて送らない)
            return try { send(chain, original, token, entry, verify, ws) } finally { entry.close() }
        }
    }

    private fun send(chain: Interceptor.Chain, original: Request, token: String?, entry: RequestBudget.Entry, verify: Boolean, ws: Boolean): Response {
        val req = original.newBuilder().tag(RequestBudget.Entry::class.java, entry)
            .apply { if (token != null && original.header("Cookie") == null) header("Cookie", "token=$token") }.build()
        if (ws) entry.onSend() // WebSocket の接続は [SendCounter] を通らない
        val res = try {
            chain.proceed(req)
        } catch (e: Throwable) {
            if (verify) suspended = null
            throw e
        }
        // ログインできた。新しいトークンなので、止めていたものを通す
        if (res.isSuccessful && original.isSignIn) suspended = null
        if (token == null) return res
        // 中継 (Cloudflare など) の 429 ではトークンは消えないので、サーバーの文かどうかも見る
        if (res.code == 429 && res.says("Too Many Requests")) {
            if (store.token == token && !store.isDead(token)) budget.onLimited()
            store.onRateLimited(token)
        }
        if (res.code == 401) {
            // 役割が足りないときなども 401 なので、文を見る
            if (res.says("Invalid token")) suspend(token)
            store.onUnauthorized(token)
        } else if (verify) suspended = null
        return res
    }

    private fun suspend(token: String) { suspendedAt = System.nanoTime(); suspended = token }

    /** 確かめが来ないまま (背面にいるなど) 時間がたったら、止めるのをやめて、まだ無効かを見る。無効ならまた止まる */
    private fun isSuspended(token: String): Boolean = suspended == token && System.nanoTime() - suspendedAt < SUSPEND_NS

    private fun Response.says(text: String) = text == runCatching { peekBody(64).string().trim('"') }.getOrNull()

    private fun refused(req: Request): Response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
        .body("Invalid token".toResponseBody()).build()

    private companion object { const val SUSPEND_NS = 60_000_000_000L }
}

/** 実際に通信へ出した回数を数える (控えから出たものは数えず、OkHttp の中での送り直しは数える。D-194) */
private object SendCounter : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        chain.request().tag(RequestBudget.Entry::class.java)?.onSend()
        return chain.proceed(chain.request())
    }
}

/**
 * ログインの応答の Set-Cookie からだけトークンを受け取り、どの応答からも Set-Cookie を取り除く (D-195)。
 * サーバーは、長く使い回せる応答 (アイコン・添付) にも、期限を延ばすための Set-Cookie を付ける (値は受け取ったものと同じ)。
 * 控えから出た応答や遅れて届いた応答から受け取ると、入り直した後に前のトークン (別の人のこともある) に戻ってしまう。
 * 控えより通信側 (addNetworkInterceptor) で取り除き、控えにトークンを残さない
 */
class TokenReceiver(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val res = chain.proceed(chain.request())
        if (chain.request().isSignIn) {
            res.headers("Set-Cookie").firstOrNull { it.startsWith("token=") }
                ?.substringAfter("token=")?.substringBefore(';')?.takeIf { it.isNotEmpty() }?.let { store.token = it }
        }
        return res.newBuilder().removeHeader("Set-Cookie").build()
    }
}

/**
 * 1 つのサーバーへ同時に送る数の上限 (OkHttp の既定は 5)。[RequestBudget] が抑える (送信などは含めない)。起動時は読み込み (10 件) とアイコンなどが一度に出るので、
 * 既定のままだと、開いているチャンネルの取り直しがその後ろに並び、往復 2 秒の回線では 5 秒待たされていた (D-094、e2e の slowLoad)。
 * 起動時に一度に出る数 (15 件ほど) が並ばずに出せる数にする。画像や名前が並んでいても履歴などを出せるよう、それら (合わせて 15 件まで) より多くする。
 * これより増やさない: ログインが無効になった瞬間に飛んでいた分は、未ログインの回数 (60 秒 25 回) に数えられる。
 * 確かめ 1・理由を聞く WebSocket 2・ログイン画面の確認 1・ログイン 1 と合わせて 23 で、送信などに 2 件残る (D-194)
 */
const val MAX_REQUESTS_PER_HOST = 18

fun buildOkHttp(store: TokenStore, cacheDir: java.io.File?, budget: RequestBudget = RequestBudget()): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // WebSocket の死活監視は OkHttp の ping に任せる (サーバーの ping シグナルとは別)
        .pingInterval(25, TimeUnit.SECONDS)
        .addInterceptor(TokenInterceptor(store, budget))
        .addNetworkInterceptor(SendCounter)
        .addNetworkInterceptor(TokenReceiver(store))
        .eventListenerFactory(NetTrace.factory)
        .dispatcher(wideDispatcher())
        .apply { if (cacheDir != null) cache(okhttp3.Cache(cacheDir, 64L * 1024 * 1024)) }
        .build()

/**
 * 書き始めた後は、OkHttp に内側で送り直させない本文 (#327、D-176)。
 * OkHttp は、応答を受け取る前に接続が切れると、サーバーが受け取っていても同じ POST をもう一度送る。
 * 書き始める前の失敗 (使い回した接続が閉じていた、など) は届いていないので、今までどおり送り直させる
 */
class SendOnceBody(private val inner: okhttp3.RequestBody) : okhttp3.RequestBody() {
    @Volatile var started = false
        private set
    override fun contentType() = inner.contentType()
    override fun contentLength() = inner.contentLength()
    override fun isOneShot() = started
    override fun writeTo(sink: okio.BufferedSink) {
        started = true
        inner.writeTo(sink)
    }
}

/** 送った後に、応答を受け取れないまま接続が切れた。サーバーに届いたかは分からない (#327) */
class MaybeDeliveredException(cause: IOException) : IOException(cause.message, cause)

/** OkHttp の Call をコルーチンで待つ。キャンセルされたら Call も止める */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, _, _ -> response.close() }
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}

/** リクエストを送り、本文を文字列で返す。2xx 以外は [ApiException] */
suspend fun OkHttpClient.fetchString(request: Request): String {
    val res = newCall(request).await()
    return withContext(Dispatchers.IO) {
        res.use {
            val body = it.body.string()
            if (!it.isSuccessful) {
                // 画面には言い換えた文を出すので、元の文はここに残す (D-188)。クエリには検索の言葉が入るので書かない
                Log.i("GiracleHttp", "HTTP ${it.code} ${request.method} ${request.url.encodedPath}: ${body.take(200)}")
                throw ApiException(it.code, body)
            }
            body
        }
    }
}
