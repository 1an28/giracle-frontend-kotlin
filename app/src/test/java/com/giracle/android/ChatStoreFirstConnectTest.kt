package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * WebSocket が最初につながる前に取った履歴の後に届いた発言を、つながったときに取り直して出す (#242、D-124)。
 * 直す前は、最初の接続では取り直さず (取り直すのはつなぎ直しのときだけ)、開き直すまで出なかった (このテストの元の形で確かめた)。
 * WebSocket では何も送らない偽のサーバーで、「履歴を取った後、つながる前に届いた」形を作る。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreFirstConnectTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val historyHits = AtomicInteger()

    /** サーバーにある発言 (新しい順) */
    @Volatile private var messages = listOf(msg("1", "2026-12-06T00:00:01Z"))

    /** 置くと、履歴の応答をこれが開くまで止める */
    @Volatile private var holdHistory: java.util.concurrent.CountDownLatch? = null

    @After fun tearDown() {
        holdHistory?.countDown()
        scope.cancel()
        server.close()
    }

    private fun msg(id: String, t: String) =
        """{"id":"$id","channelId":"ch","userId":"u2","content":"m$id","createdAt":"$t"}"""

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private fun newStore(): Pair<ChatStore, WsClient> {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path == "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
                    path.startsWith("/api/channel/get-history/") -> {
                        historyHits.incrementAndGet()
                        holdHistory?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        ok("""{"history":[${messages.joinToString(",")}],"atTop":true,"atEnd":true}""")
                    }
                    path.startsWith("/api/user/info/") -> ok("""{"id":"u1","name":"me"}""")
                    path == "/api/server/config" || path == "/api/message/get-new" -> ok("{}")
                    else -> ok("[]")
                }
            }
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-first-connect")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        val ws = WsClient(http, scope) { ep }
        return ChatStore(GiracleApi(http, ep), ws, prefs, scope) to ws
    }

    /** Issue の CI の記録と同じ順: 読み込みの途中でチャンネルを開き、つながる前に相手が送る */
    @Test fun messageBeforeFirstConnectIsShown() = runBlocking<Unit> {
        val (store, ws) = newStore()
        store.openChannel("ch")
        assertEquals(listOf("1"), store.history("ch").value.messages.map { it.id })
        // 履歴を取った後、WebSocket がつながる前に届いた発言 (WebSocket では届かない)
        messages = listOf(msg("2", "2026-12-06T00:00:02Z")) + messages
        store.initialLoad("u1")
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val shown = withTimeoutOrNull(5_000) { store.history("ch").first { h -> h.messages.any { it.id == "2" } } }
        assertEquals("つながる前に届いた発言が出る", listOf("2", "1"), (shown ?: store.history("ch").value).messages.map { it.id })
        assertEquals("取り直しは 1 回だけ", 2, historyHits.get())
    }

    /** ふだんの順 (つながった後にチャンネルを開く) では、取り直しを足さない */
    @Test fun noExtraFetchWhenOpenedAfterConnect() = runBlocking<Unit> {
        val (store, ws) = newStore()
        store.initialLoad("u1")
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        store.openChannel("ch")
        delay(1_500)
        assertEquals(1, historyHits.get())
    }

    /**
     * ふだんの起動の形 (前回のチャンネルの取り直しが、つながったときにまだ終わっていない) では、取り直しを足さない。
     * 取得中に届いた発言は控えに入るので、抜けはこの取得で埋まる
     */
    @Test fun noExtraFetchWhenFetchStillRunningAtConnect() = runBlocking<Unit> {
        val (store, ws) = newStore()
        val hold = java.util.concurrent.CountDownLatch(1)
        holdHistory = hold
        val open = launch(Dispatchers.Default) { store.openChannel("ch") }
        withTimeout(5_000) { while (historyHits.get() == 0) delay(20) }
        store.initialLoad("u1")
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        withTimeout(5_000) { while (firstConnectLogs().isEmpty()) delay(20) }
        hold.countDown()
        open.join()
        delay(500)
        assertEquals(listOf("firstConnect: current=ch refetch=false marked=0"), firstConnectLogs())
        assertEquals(1, historyHits.get())
    }

    private fun firstConnectLogs() =
        org.robolectric.shadows.ShadowLog.getLogsForTag("GiracleSync").map { it.msg }.filter { it.startsWith("firstConnect") }

    /** 開いていないチャンネルの、つながる前に取った履歴は、取り直さずに「キャッシュから」の印を付け、次に開いたときに取り直す */
    @Test fun otherChannelFetchedBeforeConnectIsMarkedAsCache() = runBlocking<Unit> {
        val (store, ws) = newStore()
        store.openChannel("ch")
        store.leaveChannel("ch")
        store.initialLoad("u1")
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        withTimeout(5_000) { store.history("ch").first { it.fromCache } }
        assertEquals("開いていないので、その場では取り直さない", 1, historyHits.get())
    }
}
