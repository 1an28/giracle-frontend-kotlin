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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 起動時の読み込みの最中に WebSocket で届いた知らせを、読み込みの結果に当てる (#244、D-127)。
 * 保存済みのセッションでの起動では、WebSocket は前面に来たとき (GiracleApp.onStart) に読み込みと並べて始まり、読み込みより先につながりうる。
 * 直す前は、知らせの購読を読み込みの成功の後に始めていたので、その間 (つながってから読み込みが終わるまで) に届いた知らせは捨てられ、
 * 未読の印・受信箱に出なかった (このテストの元の形で確かめた)。
 * 偽のサーバーで、未読の印 (get-new)・受信箱を返した後、ほかの問い合わせ (カスタム絵文字) を止めている間に知らせを送る。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreLoadGapTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var serverSocket: WebSocket? = null
    /** 置くと、カスタム絵文字の応答をこれが開くまで止める (読み込みの終わりを遅らせる) */
    @Volatile private var holdEmoji: CountDownLatch? = null
    /** 置くと、2 回目からの未読の印の応答を、サーバーが読んだ後 (中身を決めた後) これが開くまで止める (つなぎ直しの取り直し) */
    @Volatile private var holdGetNewAfterRead: CountDownLatch? = null
    /** true なら、自分の情報の問い合わせを ([holdEmoji] が開いてから) 500 で失敗させる (読み込みの失敗) */
    @Volatile private var failUserInfo = false

    @After fun tearDown() {
        holdEmoji?.countDown()
        scope.cancel()
        server.close()
    }

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private fun hit(path: String) = hits[path]?.get() ?: 0

    private fun newStore(): Pair<ChatStore, WsClient> {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                return when {
                    path == "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { serverSocket = webSocket }
                        // 後始末で偽のサーバーを閉じられるよう、閉じの合図に応える
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    }).build()
                    path == "/api/server/custom-emoji" -> {
                        holdEmoji?.await(10, TimeUnit.SECONDS)
                        ok("[]")
                    }
                    path == "/api/user/info/u1" && failUserInfo -> {
                        holdEmoji?.await(10, TimeUnit.SECONDS)
                        MockResponse.Builder().code(500).body("down").build()
                    }
                    path.startsWith("/api/user/info/") -> ok("""{"id":"${path.substringAfterLast('/')}","name":"n"}""")
                    path.startsWith("/api/channel/get-history/") ->
                        ok("""{"history":[{"id":"1","channelId":"ch","userId":"u2","content":"a","createdAt":"2026-12-06T00:00:01Z"}],"atTop":true,"atEnd":true}""")
                    path == "/api/message/get-new" -> {
                        val r = ok("{}")
                        if (hit(path) >= 2) holdGetNewAfterRead?.await(10, TimeUnit.SECONDS)
                        r
                    }
                    path == "/api/server/config" -> ok("{}")
                    else -> ok("[]")
                }
            }
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-load-gap")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        val ws = WsClient(http, scope) { ep }
        return ChatStore(GiracleApi(http, ep), ws, prefs, scope) to ws
    }

    private val newMessageFrame =
        """{"signal":"message::SendMessage","data":{"id":"m9","channelId":"ch2","userId":"u2","content":"hi","createdAt":"2026-12-06T00:00:09Z"}}"""
    private val inboxFrame =
        """{"signal":"inbox::Added","data":{"type":"mention","message":{"id":"m9","channelId":"ch2","userId":"u2","content":"hi","createdAt":"2026-12-06T00:00:09Z"}}}"""

    /** 前面に来たときの起動の形: WebSocket が先につながり、未読の印・受信箱を取った後、読み込みが終わる前に新着が届く */
    @Test fun frameDuringLoadReachesUnreadAndInbox() = runBlocking<Unit> {
        val (store, ws) = newStore()
        ws.start()
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val hold = CountDownLatch(1)
        holdEmoji = hold
        val load = async(Dispatchers.Default) { store.initialLoad("u1") }
        withTimeout(5_000) {
            while (hit("/api/message/get-new") == 0 || hit("/api/message/inbox") == 0 || hit("/api/server/custom-emoji") == 0) delay(20)
        }
        delay(200) // 未読の印・受信箱の応答を当て終えるのを待つ
        serverSocket!!.send(newMessageFrame)
        serverSocket!!.send(inboxFrame)
        delay(300) // 知らせがアプリに届くのを待つ
        hold.countDown()
        load.await()
        val unread = withTimeoutOrNull(3_000) { store.hasNew.first { it["ch2"] == true } }
        val inbox = withTimeoutOrNull(3_000) { store.inbox.first { l -> l.any { it.message.id == "m9" } } }
        assertEquals("読み込み中に届いた新着が未読の印に出る", true, unread?.get("ch2"))
        assertEquals("読み込み中に届いたメンションが受信箱に出る", listOf("m9"), inbox?.map { it.message.id })
        // 問い合わせを足していない (読み込みの 10 件だけ。未読の印・受信箱は 1 回ずつ)
        assertEquals(1, hit("/api/message/get-new"))
        assertEquals(1, hit("/api/message/inbox"))
    }

    /** 読み込みに失敗しても、止めていた知らせは捨てずに当てる (止めたままにすると受信が詰まる) */
    @Test fun heldFramesAreAppliedWhenLoadFails() = runBlocking<Unit> {
        val (store, ws) = newStore()
        failUserInfo = true
        ws.start()
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val hold = CountDownLatch(1)
        holdEmoji = hold
        val load = async(Dispatchers.Default) { runCatching { store.initialLoad("u1") } }
        withTimeout(5_000) { while (hit("/api/user/info/u1") == 0 || hit("/api/message/get-new") == 0) delay(20) }
        delay(200)
        serverSocket!!.send(newMessageFrame)
        delay(300)
        hold.countDown()
        assertTrue("読み込みは失敗する", load.await().isFailure)
        val unread = withTimeoutOrNull(3_000) { store.hasNew.first { it["ch2"] == true } }
        assertEquals(true, unread?.get("ch2"))
    }

    /**
     * つながった後・読み込みの最中に取り終えた履歴は、受信が効き始めた後に取ったものなので、取り直さない。
     * 受信が効き始めたかの判断を読み込みの成功まで待っていた形では、取り直しが 1 回増えていた
     */
    @Test fun noRefetchForHistoryFetchedDuringLoadAfterConnect() = runBlocking<Unit> {
        val (store, ws) = newStore()
        ws.start()
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val hold = CountDownLatch(1)
        holdEmoji = hold
        val load = async(Dispatchers.Default) { store.initialLoad("u1") }
        withTimeout(5_000) { while (hit("/api/server/custom-emoji") == 0) delay(20) }
        store.openChannel("ch")
        hold.countDown()
        load.await()
        delay(1_000)
        assertEquals(1, hit("/api/channel/get-history/ch"))
    }

    /**
     * つなぎ直しの取り直し (resync) の最中に届いた知らせも、取り直しの結果で上書きしない。
     * サーバーが未読の印を読んだ後・応答が当たる前に新着が届く形を作る
     */
    @Test fun frameDuringResyncIsNotOverwritten() = runBlocking<Unit> {
        val (store, ws) = newStore()
        store.initialLoad("u1")
        withTimeout(10_000) { ws.state.first { it == WsClient.State.Connected } }
        val hold = CountDownLatch(1)
        holdGetNewAfterRead = hold
        withTimeout(5_000) { while (serverSocket == null) delay(20) }
        val first = serverSocket!!
        // つなぎ直す (背面に回って切り、前面で戻ったのと同じ)
        ws.stop()
        ws.start()
        withTimeout(10_000) { while (hit("/api/message/get-new") < 2 || serverSocket == null || serverSocket === first) delay(20) }
        serverSocket!!.send(newMessageFrame)
        delay(300)
        hold.countDown()
        withTimeout(5_000) {
            while (org.robolectric.shadows.ShadowLog.getLogsForTag("GiracleSync").none { it.msg.startsWith("resync:") }) delay(20)
        }
        val unread = withTimeoutOrNull(3_000) { store.hasNew.first { it["ch2"] == true } }
        assertEquals("取り直しの最中に届いた新着が未読の印に残る", true, unread?.get("ch2"))
    }
}
