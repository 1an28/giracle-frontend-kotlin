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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * WebSocket のつなぎ先を `/api/ws` と `/ws` から選ぶ (#259、D-135)。
 * サーバーの構成ごとの応答は、手元に立てたバックエンド・Web 版 (vite) に curl で問い合わせて確かめた形に合わせている:
 * - バックエンドの `/ws` に Upgrade なしで来ると 404 (古い nginx の構成で `/api/ws` が Upgrade なしで転送されたとき)
 * - Origin が違うと 403
 * - Web 版の新しい構成の `/ws` は Web 版の画面 (200 の HTML)。vite の開発用の転送では、返事をせずに放っておかれる
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WsPathFallbackTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val paths = CopyOnWriteArrayList<String>()
    private val clients = mutableListOf<WsClient>()

    /** 止めた応答を放す (止めたまま終えると、サーバーを閉じるのを待ってしまう) */
    private val release = CountDownLatch(1)

    @After fun tearDown() {
        clients.forEach { it.stop() }
        release.countDown()
        scope.cancel()
        server.close()
    }

    private fun upgrade() = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }).build()

    private fun status(code: Int, body: String = "") = MockResponse.Builder().code(code).body(body).build()

    private val html = { status(200, "<!doctype html><html></html>") }

    /**
     * 返事をしない。古い構成の vite (6be9655^ の vite.config.ts、dev・preview とも) の `/api/ws` と、
     * 新しい構成の vite の `/ws` で、子セッションが curl で確かめた振る舞い (dev の `/api/ws` は 60 秒たっても返事が無かった)
     */
    private val noAnswer = {
        release.await(30, TimeUnit.SECONDS)
        status(504)
    }

    private fun serve(routes: Map<String, () -> MockResponse>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                paths.add(path)
                return routes[path]?.invoke() ?: status(404)
            }
        }
        server.start()
    }

    private fun client(
        memory: WsClient.UrlMemory = WsClient.UrlMemory.InProcess(),
        direct: Boolean = false,
        watchdogMs: Long = 20_000L,
        firstProbeMs: Long = 8_000L,
    ): WsClient {
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-ws-path")
        val ep = Endpoint.parse(server.url("/").toString(), direct)!!
        return WsClient(buildOkHttp(prefs, null), scope, connectWatchdogMs = watchdogMs, firstProbeWatchdogMs = firstProbeMs, urlMemory = memory) { ep }
            .also { clients += it }
    }

    private suspend fun WsClient.awaitState(s: WsClient.State, timeoutMs: Long = 10_000) =
        withTimeout(timeoutMs) { state.first { it == s } }

    private fun wsUrl(path: String) = server.url(path).toString().replaceFirst("http://", "ws://")

    @Test fun newConfigConnectsToApiWsFirst() = runBlocking {
        serve(mapOf("/api/ws" to ::upgrade, "/ws" to html))
        val memory = WsClient.UrlMemory.InProcess()
        val ws = client(memory)
        ws.start()
        ws.awaitState(WsClient.State.Connected)
        assertEquals(listOf("/api/ws"), paths)
        assertEquals(wsUrl("/api/ws"), memory.load())
    }

    @Test fun oldConfigFallsBackToWsAndRemembersIt() = runBlocking {
        // 古い構成: `/api/ws` は Upgrade なしでバックエンドの `/ws` に転送され 404、`/ws` が WebSocket
        serve(mapOf("/api/ws" to { status(404, "NOT_FOUND") }, "/ws" to ::upgrade))
        val memory = WsClient.UrlMemory.InProcess()
        val first = client(memory)
        first.start()
        first.awaitState(WsClient.State.Connected)
        assertEquals("待ち時間を置かずにもう一方を試す", listOf("/api/ws", "/ws"), paths)
        assertEquals(wsUrl("/ws"), memory.load())
        first.stop()

        // 起動し直した (覚えた先を読む) ときは、覚えた方から試す
        paths.clear()
        val second = client(memory)
        second.start()
        second.awaitState(WsClient.State.Connected)
        assertEquals(listOf("/ws"), paths)
    }

    @Test fun rememberedPathThatStopsWorkingSwitchesBack() = runBlocking {
        // `/ws` で覚えていたが、サーバーが新しい構成に替わり `/ws` は Web 版の画面を返す
        serve(mapOf("/api/ws" to ::upgrade, "/ws" to html))
        val memory = WsClient.UrlMemory.InProcess().apply { save(wsUrl("/ws")) }
        val ws = client(memory)
        ws.start()
        ws.awaitState(WsClient.State.Connected)
        assertEquals(listOf("/ws", "/api/ws"), paths)
        assertEquals(wsUrl("/api/ws"), memory.load())
    }

    @Test fun reconnectAfterDropUsesConnectedPath() = runBlocking {
        val sockets = CopyOnWriteArrayList<WebSocket>()
        serve(mapOf(
            "/api/ws" to { status(404) },
            "/ws" to {
                MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { sockets += webSocket }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                }).build()
            },
        ))
        val ws = client()
        ws.start()
        ws.awaitState(WsClient.State.Connected)
        withTimeout(5_000) { while (sockets.isEmpty()) delay(20) }
        // 回線が切れた (サーバー側の WebSocket は cancel() できない (call が無い) ので、失敗として閉じる)
        (sockets.first() as okhttp3.internal.ws.RealWebSocket).failWebSocket(java.io.IOException("drop"))
        withTimeout(10_000) { ws.reconnects.first { it == 1 } }
        assertEquals("つながった後に切れたときは、つながっていた方でつなぎ直す", listOf("/api/ws", "/ws", "/ws"), paths)
    }

    @Test fun authRejectionOnBothIsAuthErrorWithoutLooping() = runBlocking {
        serve(mapOf("/api/ws" to { status(403) }, "/ws" to { status(403) }))
        val ws = client()
        ws.start()
        ws.awaitState(WsClient.State.AuthError)
        delay(1_500) // 待ち時間 (1 秒〜) の後につなぎ直していないこと
        assertEquals(listOf("/api/ws", "/ws"), paths)
        assertEquals(WsClient.State.AuthError, ws.state.value)
    }

    @Test fun authRejectionFromBackendWinsOverHtml() = runBlocking {
        // 新しい構成で Origin が違う: `/api/ws` はバックエンドが 403、`/ws` は Web 版の画面
        serve(mapOf("/api/ws" to { status(403) }, "/ws" to html))
        val ws = client()
        ws.start()
        ws.awaitState(WsClient.State.AuthError)
        assertEquals(listOf("/api/ws", "/ws"), paths)
        // 次に始めるときは、認証で断った (バックエンドに届いた) 方から試す
        paths.clear()
        ws.start()
        withTimeout(5_000) { while (paths.isEmpty()) delay(20) }
        assertEquals("/api/ws", paths.first())
    }

    @Test fun bothRejectedWaitsBeforeRetrying() = runBlocking {
        // バックエンドが落ちていて前段が 502 を返すなど。2 つを交互に、待ち時間を置いて試す (詰めて繰り返さない)
        serve(mapOf("/api/ws" to { status(502) }, "/ws" to { status(502) }))
        val ws = client()
        ws.start()
        withTimeout(5_000) { while (paths.size < 2) delay(20) }
        delay(700)
        assertEquals(listOf("/api/ws", "/ws"), paths)
        withTimeout(5_000) { while (paths.size < 3) delay(20) }
        assertEquals("待ち時間の後は、もう一方から試す", "/api/ws", paths[2])
        assert(ws.state.value != WsClient.State.AuthError)
    }

    @Test fun stuckUnconfirmedPathSwitchesAfterWatchdog() = runBlocking {
        // 古い構成の vite: `/api` の転送が WebSocket を扱わず、申し込みは返事なしで放っておかれる
        serve(mapOf("/api/ws" to noAnswer, "/ws" to ::upgrade))
        val memory = WsClient.UrlMemory.InProcess()
        val first = client(memory, watchdogMs = 500)
        first.start()
        first.awaitState(WsClient.State.Connected, timeoutMs = 10_000)
        assertEquals(listOf("/api/ws", "/ws"), paths)
        assertEquals(wsUrl("/ws"), memory.load())
        first.stop()

        // 起動し直したときは、覚えた `/ws` から試し、見張りを待たない
        paths.clear()
        val second = client(memory, watchdogMs = 20_000, firstProbeMs = 20_000)
        val started = System.nanoTime()
        second.start()
        second.awaitState(WsClient.State.Connected, timeoutMs = 3_000)
        assertEquals(listOf("/ws"), paths)
        assert((System.nanoTime() - started) / 1_000_000 < 3_000)
    }

    @Test fun firstAttemptUsesShorterWatchdogOnce() = runBlocking {
        // 覚えている URL が無いときの最初の 1 回だけ、見張りを縮める (古い構成の vite で、初めての接続が 20 秒遅れないように)
        serve(mapOf("/api/ws" to noAnswer, "/ws" to noAnswer))
        val ws = client(watchdogMs = 2_500, firstProbeMs = 200)
        ws.start()
        // 1 回目 (`/api/ws`) は 0.2 秒で捨て、待ち時間 (1〜1.5 秒) の後に `/ws` を試す
        withTimeout(5_000) { while (paths.size < 2) delay(20) }
        val second = System.nanoTime()
        assertEquals(listOf("/api/ws", "/ws"), paths)
        // 2 回目は縮めない: 2.5 秒の見張り + 待ち時間 (2 秒〜) まで、3 回目は来ない
        delay(1_500)
        assertEquals(2, paths.size)
        assertEquals(WsClient.State.Connecting, ws.state.value)
        withTimeout(10_000) { while (paths.size < 3) delay(20) }
        assert((System.nanoTime() - second) / 1_000_000 >= 2_500)
    }

    @Test fun directUsesBackendWsOnly() = runBlocking {
        serve(mapOf("/api/ws" to ::upgrade, "/ws" to ::upgrade))
        val ws = client(direct = true)
        ws.start()
        ws.awaitState(WsClient.State.Connected)
        assertEquals(listOf("/ws"), paths)
    }
}
