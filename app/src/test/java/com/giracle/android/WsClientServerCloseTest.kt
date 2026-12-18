package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Prefs
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/**
 * サーバーが WebSocket の close フレームを送ってきたとき、アプリが切れたと気づいて、つなぎ直すまでの時間 (#264)。
 * OkHttp は close フレームを受けても自動では閉じ返さず、`onClosing` を受けたアプリが `close` を呼ぶまで `onClosed` を呼ばない。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WsClientServerCloseTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun waitFor(ms: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても「$what」にならない" }
            Thread.sleep(10)
        }
    }

    /** サーバーが close フレームを送っても TCP は閉じない (サーバーの再起動の前や、プロキシの途中など) */
    @Test fun serverCloseFrameStartsReconnectQuickly() {
        val serverSide = AtomicReference<WebSocket?>()
        repeat(2) {
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { serverSide.set(webSocket) }
                // 後始末で偽のサーバーを閉じられるよう、アプリからの閉じの合図には応える
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            }).build())
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val http = buildOkHttp(Prefs(ctx, "test-ws-close"), null)
        val ep = Endpoint.parse(server.url("/").toString())!!
        val ws = WsClient(http, scope, endpointProvider = { ep })

        ws.start()
        waitFor(10_000, "接続") { ws.state.value == WsClient.State.Connected && serverSide.get() != null }
        val first = serverSide.get()!!
        val t0 = System.nanoTime()
        first.close(1012, "service restart")

        waitFor(120_000, "切れた (Disconnected)") { ws.state.value != WsClient.State.Connected }
        val tDisconnected = (System.nanoTime() - t0) / 1_000_000
        waitFor(120_000, "つなぎ直した (2 回目の Connected)") { server.requestCount >= 2 && ws.state.value == WsClient.State.Connected }
        val tReconnected = (System.nanoTime() - t0) / 1_000_000
        println("MEASURE server close -> Disconnected: ${tDisconnected}ms, -> Reconnected: ${tReconnected}ms")
        ws.stop()
        assertTrue("切れたと気づくまで ${tDisconnected}ms かかった", tDisconnected < 3_000)
        assertTrue("つなぎ直すまで ${tReconnected}ms かかった", tReconnected < 6_000)
    }
}
