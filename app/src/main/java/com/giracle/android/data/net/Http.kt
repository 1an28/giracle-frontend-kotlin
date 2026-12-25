package com.giracle.android.data.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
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

    /** 今のトークンが [sent] のままなら [new] に替える。その間にログアウトした・入り直したときは替えない (D-195) */
    fun renew(sent: String?, new: String?) { if (token == sent) token = new }

    /** 通信の回数制限で断られた。サーバーはそのトークンを消すので、次からは 401 になる (D-186) */
    fun onRateLimited(token: String) {}

    /** このトークンを付けた問い合わせが 401 で断られた。ログインが無効とは限らない (役割が足りないときもサーバーは 401 を返す。D-190) */
    fun onUnauthorized(token: String) {}
}

/** すべてのリクエストに Cookie を付ける。Set-Cookie は [TokenRenewer] が受け取る */
class TokenInterceptor(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = store.token
        val req = if (token != null && chain.request().header("Cookie") == null) {
            chain.request().newBuilder().header("Cookie", "token=$token").build()
        } else chain.request()
        val res = chain.proceed(req)
        // 中継 (Cloudflare など) の 429 ではトークンは消えないので、サーバーの文かどうかも見る
        if (res.code == 429 && token != null && "Too Many Requests" == runCatching { res.peekBody(64).string().trim('"') }.getOrNull()) store.onRateLimited(token)
        if (res.code == 401 && token != null) store.onUnauthorized(token)
        return res
    }
}

/**
 * サーバーから届いた Set-Cookie でトークンを新しくし、応答からは取り除く (D-195)。
 * サーバーは、長く使い回せる応答 (アイコン・添付) にも Set-Cookie を付ける。HTTP の控えに残すと、入り直した後に控えから出た応答で
 * 前のトークン (別の人のこともある) に戻ってしまうので、控えより通信側 (addNetworkInterceptor) で受け取り、控えには残さない
 */
class TokenRenewer(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val sent = chain.request().header("Cookie")?.removePrefix("token=")
        val res = chain.proceed(chain.request())
        for (h in res.headers("Set-Cookie")) {
            if (!h.startsWith("token=")) continue
            val value = h.substringAfter("token=").substringBefore(';')
            // 期限切れ (削除) 指定なら消す
            val expired = h.contains("Max-Age=0", ignoreCase = true) ||
                h.contains("Expires=Thu, 01 Jan 1970", ignoreCase = true)
            store.renew(sent, if (value.isEmpty() || expired) null else value)
        }
        return res.newBuilder().removeHeader("Set-Cookie").build()
    }
}

/**
 * 1 つのサーバーへ同時に送る数の上限 (OkHttp の既定は 5)。起動時は読み込み (10 件) とアイコンなどが一度に出るので、
 * 既定のままだと、開いているチャンネルの取り直しがその後ろに並び、往復 2 秒の回線では 5 秒待たされていた (D-094、e2e の slowLoad)。
 * 起動時に一度に出る数 (15 件ほど) が並ばずに出せる数にする
 */
const val MAX_REQUESTS_PER_HOST = 16

fun buildOkHttp(store: TokenStore, cacheDir: java.io.File?): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // WebSocket の死活監視は OkHttp の ping に任せる (サーバーの ping シグナルとは別)
        .pingInterval(25, TimeUnit.SECONDS)
        .addInterceptor(TokenInterceptor(store))
        .addNetworkInterceptor(TokenRenewer(store))
        .eventListenerFactory(NetTrace.factory)
        .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = MAX_REQUESTS_PER_HOST })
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
            if (!it.isSuccessful) throw ApiException(it.code, body)
            body
        }
    }
}
