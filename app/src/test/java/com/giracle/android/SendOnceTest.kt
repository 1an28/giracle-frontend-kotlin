package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import okhttp3.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 送信の途中で接続が切れても、発言が二重にも、失われもしない (#327、D-176)。
 * サーバーとの間に TCP の中継を置き、応答だけ・要求だけを捨てて接続を切る。HTTP/1.1 と HTTP/2 (本番と同じ) の両方で見る
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SendOnceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closing = Collections.synchronizedList(ArrayList<AutoCloseable>())

    @After fun tearDown() {
        scope.cancel()
        closing.forEach { it.close() }
    }

    private class Relay(private val to: Int) : AutoCloseable {
        private val listen = ServerSocket(0, 50, InetAddress.getByName("0.0.0.0"))
        private val socks = Collections.synchronizedList(ArrayList<Socket>())
        val port = listen.localPort
        /** 次に端末から来たものを、サーバーへ渡さずに接続を切る */
        @Volatile var dropRequest = false
        /** 新しい接続を受けたらすぐ切る (圏外の代わり) */
        @Volatile var refuse = false
        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val c = listen.accept()
                        if (refuse) { c.close(); continue }
                        val s = Socket("127.0.0.1", to)
                        socks += c; socks += s
                        pump(c, s, fromClient = true); pump(s, c, fromClient = false)
                    }
                }
            }
        }
        private fun pump(a: Socket, b: Socket, fromClient: Boolean) = thread(isDaemon = true) {
            runCatching {
                val buf = ByteArray(8192)
                while (true) {
                    val n = a.getInputStream().read(buf)
                    if (n < 0) break
                    if (fromClient && dropRequest) { dropRequest = false; break }
                    b.getOutputStream().write(buf, 0, n)
                }
            }
            runCatching { a.close() }; runCatching { b.close() }
        }
        fun cut() = synchronized(socks) { socks.toList().also { socks.clear() } }.forEach { it.close() }
        override fun close() { listen.close(); cut() }
    }

    private inner class Env(h2: Boolean, routes: Int, readTimeoutMs: Long = 30_000) {
        val saved = Collections.synchronizedList(ArrayList<Message>())
        @Volatile var loseResponse = false
        @Volatile var slowResponse = false
        private val protocols = if (h2) listOf(Protocol.H2_PRIOR_KNOWLEDGE) else listOf(Protocol.HTTP_1_1)
        private val server = MockWebServer().also { closing += it }
        val relay: Relay
        val store: ChatStore

        init {
            server.protocols = protocols
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    if (path.contains("get-history")) {
                        val list = synchronized(saved) { saved.reversed() }
                        return ok("""{"history":[${list.joinToString(",") { AppJson.encodeToString(Message.serializer(), it) }}],"atTop":true,"atEnd":true}""")
                    }
                    if (!path.contains("message/send")) return MockResponse.Builder().code(404).build()
                    val text = AppJson.parseToJsonElement(request.body!!.utf8()).jsonObject["message"]!!.jsonPrimitive.content
                    val m = Message(id = "r${saved.size + 1}", channelId = "ch", userId = "me", content = text, createdAt = Instant.now().toString())
                    saved += m
                    if (loseResponse) { loseResponse = false; relay.cut(); Thread.sleep(50) }
                    if (slowResponse) { slowResponse = false; return ok(AppJson.encodeToString(Message.serializer(), m)).newBuilder().headersDelay(2, TimeUnit.SECONDS).build() }
                    return ok(AppJson.encodeToString(Message.serializer(), m))
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            relay = Relay(server.port).also { closing += it }
            val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-send-once")
            val ep = Endpoint.parse("http://relay.test:${relay.port}")!!
            // 宛先が 2 つあると、新しい接続が切れたときも OkHttp は次の宛先へ送り直す (本番も IPv4 の宛先が 2 つある)
            val dns = object : Dns {
                override fun lookup(hostname: String) = (1..routes).map { InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, it.toByte())) }
            }
            val http = buildOkHttp(prefs, null).newBuilder().dns(dns).protocols(protocols).readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS).build()
            store = ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
            store.restore(Snapshot(userId = "me", me = User(id = "me", name = "me")))
        }

        suspend fun send(text: String) = store.send("ch", text, emptyList(), null)
        fun texts() = synchronized(saved) { saved.map { it.content } }
    }

    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private fun each(f: suspend (String, Env) -> Unit) = runBlocking {
        for (h2 in listOf(false, true)) for (routes in listOf(1, 2)) f("h2=$h2 宛先=$routes", Env(h2, routes))
    }

    @Test fun lostResponseOnReusedConnectionIsNotSentTwice() = each { name, e ->
        e.send("前")
        e.loseResponse = true
        assertEquals(name, "r2", e.send("了解").id)
        assertEquals(name, listOf("前", "了解"), e.texts())
    }

    @Test fun lostResponseOnNewConnectionIsNotSentTwice() = each { name, e ->
        e.loseResponse = true
        assertEquals(name, "r1", e.send("了解").id)
        assertEquals(name, listOf("了解"), e.texts())
    }

    /** 使い回した接続が切れていただけなら、送信待ちに回さずにその場で送り直す */
    @Test fun lostRequestIsSentAgain() = each { name, e ->
        e.send("前")
        delay(100)
        e.relay.dropRequest = true
        assertEquals(name, "r2", e.send("了解").id)
        assertTrue("$name 要求を捨てていない", !e.relay.dropRequest)
        assertEquals(name, listOf("前", "了解"), e.texts())
    }

    /** 直前に送った同じ本文の発言を「届いていた」と取り違えて、発言を失わない */
    @Test fun sameTextJustSentIsNotMistaken() = each { name, e ->
        e.send("了解")
        delay(100)
        e.relay.dropRequest = true
        assertEquals(name, "r2", e.send("了解").id)
        assertEquals(name, listOf("了解", "了解"), e.texts())
    }

    /** 確かめることもできなければ、回線の失敗として投げる (呼んだ側が送信待ちに入れる)。戻ってから箱が送っても二重にならない */
    @Test fun whenItCannotCheckItGoesToOutbox() = each { name, e ->
        e.send("了解")
        delay(100)
        e.relay.refuse = true
        e.loseResponse = true
        val err = runCatching { e.send("了解") }.exceptionOrNull()
        assertTrue("$name $err", err != null && Outbox.isNetworkFailure(err))
        e.relay.refuse = false
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val outbox = Outbox(File(ctx.filesDir, "outbox-once-${System.nanoTime()}.json"))
        outbox.add("ch", "了解", emptyList(), null, "me")
        assertEquals(name, 1, outbox.flush(sender(e)))
        assertEquals(name, listOf("了解", "了解"), e.texts())
        // 要求のほうが失われていたとき: 前に送り終えた同じ本文と取り違えず、送る
        outbox.add("ch", "了解", emptyList(), null, "me")
        assertEquals(name, 1, outbox.flush(sender(e)))
        assertEquals(name, listOf("了解", "了解", "了解"), e.texts())
    }

    /** 時間切れは、サーバーがまだ処理しているかもしれないので、その場では送り直さない */
    @Test fun timeoutIsNotSentAgain() = runBlocking {
        for (h2 in listOf(false, true)) {
            val e = Env(h2, 2, readTimeoutMs = 500)
            e.slowResponse = true
            val err = runCatching { e.send("了解") }.exceptionOrNull()
            assertTrue("h2=$h2 $err", err != null && Outbox.isNetworkFailure(err))
            assertEquals("h2=$h2", listOf("了解"), e.texts())
        }
    }

    private fun sender(e: Env) = object : Outbox.Sender {
        override suspend fun send(item: OutboxItem) = e.store.send(item.channelId, item.text, item.fileIds, item.replyTo).id
        override suspend fun recent(channelId: String) = e.store.recentForResend(channelId)
        override val myUserId = "me"
    }
}
