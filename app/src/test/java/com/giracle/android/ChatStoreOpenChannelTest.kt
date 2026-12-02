package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.User
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * チャンネルを開くときの取り直しを 1 往復にする (D-096)。既読の時刻から古い側と新しい側を並べて取り、
 * サーバーの境い目 (古い側は時刻以前・新しい側は時刻以後) で重なる既読の時刻ちょうどのものを 1 つにする。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreOpenChannelTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun json(id: String, t: String) = """{"id":"$id","channelId":"ch","userId":"u1","content":"m$id","createdAt":"$t"}"""
    private fun t(n: Int) = "2026-11-14T00:00:%02d.000Z".format(n)

    /**
     * 古い側と新しい側の応答を返す。[bothArrived] が渡されたら、2 つが届くまで応答しない
     * (片方の応答を待ってからもう片方を送る作りだと、ここで止まってテストが失敗する)
     */
    private fun store(
        readTime: String?,
        older: List<Int>, olderAtTop: Boolean, olderAtEnd: Boolean,
        newer: List<Int>, newerAtEnd: Boolean,
        bodies: MutableList<String>,
        bothArrived: CountDownLatch? = null,
    ): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.contains("channel/get-history")) return MockResponse.Builder().code(404).build()
                val body = request.body?.utf8().orEmpty()
                bodies += body
                if (bothArrived != null) {
                    bothArrived.countDown()
                    check(bothArrived.await(5, TimeUnit.SECONDS)) { "もう片方の問い合わせが並んで来ない" }
                }
                val isNewer = body.contains("\"newer\"")
                val ids = if (isNewer) newer else older
                val history = ids.sortedDescending().joinToString(",") { json("$it", t(it)) }
                val atTop = if (isNewer) false else olderAtTop
                val atEnd = if (isNewer) newerAtEnd else olderAtEnd
                val res = """{"message":"ok","data":{"history":[$history],"atTop":$atTop,"atEnd":$atEnd}}"""
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(res).build()
            }
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-open-channel")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        val api = GiracleApi(http, ep)
        return ChatStore(api, WsClient(http, scope) { ep }, prefs, scope).apply {
            restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me"), readTimes = readTime?.let { mapOf("ch" to it) }.orEmpty()))
        }
    }

    /** 未読があるとき: 2 つを並べて送り、既読の時刻ちょうどのもの (5) を 1 つにしてつなぐ。最新まで届いたかは新しい側で決める */
    @Test fun unreadFetchesBothSidesInParallel() = runBlocking {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val store = store(
            readTime = t(5),
            older = listOf(1, 2, 3, 4, 5), olderAtTop = true, olderAtEnd = false,
            newer = listOf(5, 6, 7), newerAtEnd = true,
            bodies = bodies, bothArrived = CountDownLatch(2),
        )
        withTimeout(10_000) { store.openChannel("ch") }
        val s = store.history("ch").value
        assertEquals(listOf("7", "6", "5", "4", "3", "2", "1"), s.messages.map { it.id })
        assertTrue(s.atEnd)
        assertTrue(s.atTop)
        assertEquals(2, bodies.size)
        // どちらも既読の時刻を起点にする (古い側の応答の id を待たない)
        assertTrue(bodies.all { it.contains("\"messageTimeFrom\":\"${t(5)}\"") })
    }

    /** 未読が 30 件を超えるとき: 新しい側が最新まで届いていなければ、最新まで届いていないままにする (続きは loadNewer) */
    @Test fun manyUnreadKeepsNotAtEnd() = runBlocking {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val store = store(
            readTime = t(5),
            older = listOf(4, 5), olderAtTop = true, olderAtEnd = false,
            newer = (5..34).toList(), newerAtEnd = false,
            bodies = bodies,
        )
        store.openChannel("ch")
        val s = store.history("ch").value
        assertFalse(s.atEnd)
        assertEquals(31, s.messages.size)
        assertEquals("34", s.messages.first().id)
        assertEquals("4", s.messages.last().id)
    }

    /** 既読の時刻が無いとき: 最新から古い側だけを 1 回取る */
    @Test fun noReadTimeFetchesOlderOnly() = runBlocking {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val store = store(
            readTime = null,
            older = listOf(1, 2, 3), olderAtTop = true, olderAtEnd = true,
            newer = emptyList(), newerAtEnd = true,
            bodies = bodies,
        )
        store.openChannel("ch")
        assertEquals(listOf("3", "2", "1"), store.history("ch").value.messages.map { it.id })
        assertEquals(1, bodies.size)
        assertTrue(bodies.single().contains("\"older\""))
    }

    /** 既読の時刻より前に何も無いとき (古い側が空): 新しい側を出す */
    @Test fun emptyOlderStillShowsNewer() = runBlocking {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val store = store(
            readTime = t(1),
            older = emptyList(), olderAtTop = true, olderAtEnd = false,
            newer = listOf(2, 3), newerAtEnd = true,
            bodies = bodies,
        )
        store.openChannel("ch")
        val s = store.history("ch").value
        assertEquals(listOf("3", "2"), s.messages.map { it.id })
        assertTrue(s.atEnd)
    }
}
