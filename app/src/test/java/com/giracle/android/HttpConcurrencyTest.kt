package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Prefs
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.MAX_REQUESTS_PER_HOST
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.data.net.fetchString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 起動時に一度に出す問い合わせ (読み込みの 10 件・アイコン・チャンネルの取り直しなど) が、同時に送る数の上限で並ばない (D-094)。
 * OkHttp の既定 (1 つのサーバーに 5 件まで) では、6 件目からは前のものが終わるまで送られず、往復 2 秒の回線で取り直しが 5 秒待たされた
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class HttpConcurrencyTest {
    private val server = MockWebServer()
    private val count = 15
    private val allArrived = CountDownLatch(count)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    /** 全部 ([n] 件) がサーバーに届くまで、どれにも応えない。上限で並ぶと、ここで待ち続ける。WebSocket の申し込みにはつなぐ応答を返す */
    private fun holdUntilAll(n: Int) = object : Dispatcher() {
        private val arrived = CountDownLatch(n)
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.headers["Upgrade"] == "websocket") {
                return MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                }).build()
            }
            arrived.countDown()
            val ok = arrived.await(10, TimeUnit.SECONDS)
            return MockResponse.Builder().code(if (ok) 200 else 503).body("ok").build()
        }
    }

    /**
     * WebSocket がつながっている間も、上限の数だけ同時に送れる (D-099)。
     * OkHttp の WebSocket は、つながっている間ずっと Dispatcher の 1 件として数えられ、同じサーバーへの枠を 1 つ持ち続ける。
     * 起動時に 16 件が出た e2e で、16 件目が前の 1 件が終わるまで約 0.9 秒待った
     */
    @Test fun webSocketDoesNotTakeARequestSlot() = runBlocking {
        server.dispatcher = holdUntilAll(MAX_REQUESTS_PER_HOST)
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-http-concurrency-ws")
        val http = buildOkHttp(prefs, null)
        val ws = WsClient(http, scope) { Endpoint.parse(server.url("/").toString())!! }
        ws.start()
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val bodies = withTimeout(30_000) {
            (1..MAX_REQUESTS_PER_HOST).map { i -> async { http.fetchString(Request.Builder().url(server.url("/r$i")).build()) } }.awaitAll()
        }
        ws.stop()
        assertEquals(List(MAX_REQUESTS_PER_HOST) { "ok" }, bodies)
    }

    @Test fun fifteenRequestsReachTheServerTogether() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                allArrived.countDown()
                // 全部がサーバーに届くまで、どれにも応えない。上限で並ぶと、ここで待ち続ける
                val ok = allArrived.await(10, TimeUnit.SECONDS)
                return MockResponse.Builder().code(if (ok) 200 else 503).body("ok").build()
            }
        }
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-http-concurrency")
        val http = buildOkHttp(prefs, null)
        val bodies = withTimeout(30_000) {
            (1..count).map { i -> async { http.fetchString(Request.Builder().url(server.url("/r$i")).build()) } }.awaitAll()
        }
        assertEquals(List(count) { "ok" }, bodies)
    }
}
