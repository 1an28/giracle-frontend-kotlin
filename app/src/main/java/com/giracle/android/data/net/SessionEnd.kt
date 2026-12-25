package com.giracle.android.data.net

import android.util.Log
import com.giracle.android.data.model.WsFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicInteger

/** ログインが無効になった理由 (D-186) */
enum class SessionEnd {
    /** 14 日の期限が切れた */
    Expired,
    /** ほかの端末から消された・BAN された */
    Revoked,
    /** 分からない (つながらない・知らない返事) */
    Unknown;

    companion object {
        private const val TAG = "GiracleSession"

        fun isBanned(body: String) = "User is banned" in body

        /**
         * HTTP の 401 を受けた後に、理由を調べる。HTTP は期限切れも削除も同じ `Invalid token` を返すので、
         * BAN ([isBanned]) のほかは WebSocket を 1 度つないで聞く (サーバーは断るときに `token is expired` か `token not valid` を送って閉じる)。
         * つなぎ先の候補 ([Endpoint.wsUrls]) は同時に試す (古い構成では、片方が返事をしないまま固まるため)
         */
        suspend fun ask(client: OkHttpClient, endpoint: Endpoint, timeoutMs: Long = 5_000L): SessionEnd {
            val answer = CompletableDeferred<SessionEnd>()
            val left = AtomicInteger(endpoint.wsUrls.size)
            val sockets = endpoint.wsUrls.map { url ->
                val req = Request.Builder().url(url).header("Origin", endpoint.originHeader).tag(SessionProbe::class.java, SessionProbe).build()
                client.newWebSocket(req, object : WebSocketListener() {
                    private fun over() { if (left.decrementAndGet() == 0) answer.complete(Unknown) }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val f = runCatching { AppJson.decodeFromString(WsFrame.serializer(), text) }.getOrNull() ?: return
                        if (f.signal != "ERROR") return
                        when (f.data.toString().trim('"')) {
                            "token is expired" -> answer.complete(Expired)
                            "token not valid" -> answer.complete(Revoked)
                        }
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = over()
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = over()
                })
            }
            try {
                return (withTimeoutOrNull(timeoutMs) { answer.await() } ?: Unknown).also { Log.i(TAG, "session ended: $it") }
            } finally {
                sockets.forEach { it.cancel() }
            }
        }
    }
}
