package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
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
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 送れなかった既読を、あとで送り直す (D-197)。
 * 偽のサーバーは、既読の時刻と未読の印を本物 (backend ab702f7 の `message.service.ts`) と同じ決め方で答える
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ReadRetryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    /** サーバーが持つ、最新の発言の番号と既読の番号 */
    @Volatile private var latest = 1
    @Volatile private var serverRead = 0
    /** 0 でなければ、既読の更新をこの番号で断る */
    @Volatile private var refuseWith = 0
    /** 届いた既読の番号 (断ったものも含む) */
    private val asked = CopyOnWriteArrayList<Int>()

    private fun t(n: Int) = "2026-12-22T00:00:0$n.000Z"
    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private fun no(code: Int) = MockResponse.Builder().code(code).body("no").build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path.startsWith("/api/channel/get-history/") -> ok(
                        """{"history":[${(latest downTo 1).joinToString(",") { """{"id":"$it","channelId":"ch","userId":"u2","content":"m$it","createdAt":"${t(it)}"}""" }}],"atTop":true,"atEnd":true}""",
                    )
                    path == "/api/message/read-time/update" -> {
                        val n = Regex(":0(\\d)\\.000Z").find(request.body!!.utf8())!!.groupValues[1].toInt()
                        asked += n
                        if (refuseWith != 0) return no(refuseWith)
                        if (serverRead > n) return no(400)
                        serverRead = n
                        ok("{}")
                    }
                    path == "/api/message/read-time/get" -> ok("""[{"userId":"u1","channelId":"ch","readTime":"${t(serverRead)}"}]""")
                    path == "/api/message/get-new" -> ok("""{"ch":${latest > serverRead}}""")
                    path.startsWith("/api/user/info/") -> ok("""{"id":"${path.substringAfterLast('/')}","name":"n"}""")
                    path == "/api/server/config" -> ok("{}")
                    else -> ok("[]")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun newStore(retry: List<Long> = emptyList()): ChatStore {
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-read-retry")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope, shouldConnect = { false })
            .also { it.readRetryDelaysMs = retry }
    }

    private fun signedIn(retry: List<Long> = emptyList()) = newStore(retry).also { it.me.value = User(id = "u1", name = "me") }
    private val ChatStore.unread get() = hasNew.value["ch"] == true
    private val ChatStore.read get() = readTimes.value["ch"]

    /** チャンネルを開いて最新まで読み、ホームへ戻る。既読の送信が届く (断られる) まで待つ */
    private suspend fun ChatStore.readAll() {
        val before = asked.size
        openChannel("ch")
        markRead("ch")
        currentChannelId = null
        until { asked.size > before }
    }
    private suspend fun until(done: () -> Boolean) = withTimeout(5_000) { while (!done()) delay(10) }
    private suspend fun ChatStore.echo(n: Int) =
        handle(AppJson.decodeFromString(WsFrame.serializer(), """{"signal":"message::ReadTimeUpdated","data":{"userId":"u1","channelId":"ch","readTime":"${t(n)}"}}"""))

    @Test fun resentOnReconnect() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.readAll()
        refuseWith = 0
        store.resync()
        assertEquals("サーバーにも届く", 1, serverRead)
        assertEquals(t(1), store.read)
        assertEquals("読んだものに未読の印を付けない", false, store.unread)
        store.resync()
        assertEquals("届いたら繰り返さない", listOf(1, 1), asked.toList())
    }

    /** 切れていた間の新着の印は、送り直した既読の知らせが後から返ってきても残る */
    @Test fun missedMessageStaysUnread() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.readAll()
        refuseWith = 0
        latest = 2
        store.resync()
        assertEquals(true, store.unread)
        store.echo(1)
        assertEquals("見ていない新着", true, store.unread)
        store.echo(2)
        assertEquals("別の端末で新着まで読んだ", false, store.unread)
    }

    /** つなぎ直しでも届かなければ、手元の既読を戻さず、後で送って印を合わせる */
    @Test fun keepsLocalReadWhileStillFailing() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.readAll()
        store.readRetryDelaysMs = listOf(300L)
        store.resync()
        assertEquals("サーバーの古い時刻で戻さない", t(1), store.read)
        refuseWith = 0
        until { serverRead == 1 && !store.unread }
        store.resync()
        assertEquals(false, store.unread)
    }

    /** 上と同じで、切れていた間に新着もあったとき */
    @Test fun lateResendKeepsMissedMessage() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.readAll()
        latest = 2
        store.readRetryDelaysMs = listOf(300L)
        store.resync()
        refuseWith = 0
        until { serverRead == 1 }
        delay(300)
        store.echo(1)
        assertEquals(true, store.unread)
    }

    /** WebSocket が切れないまま送信だけ失敗しても、時間をおいて送る */
    @Test fun retriedWithoutReconnect() = runBlocking<Unit> {
        val store = signedIn(retry = listOf(50L, 50L, 50L))
        refuseWith = 502
        store.readAll()
        refuseWith = 0
        until { serverRead == 1 }
    }

    /** ほかの端末で先まで読んでいたら、古い既読を押し通さない */
    @Test fun otherDeviceReadFurther() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.readAll()
        refuseWith = 0
        latest = 3
        serverRead = 3
        store.resync()
        assertEquals(3, serverRead)
        assertEquals(t(3), store.read)
        assertEquals(false, store.unread)
        val n = asked.size
        store.resync()
        assertEquals("断られたら繰り返さない", n, asked.size)
    }

    /** ログアウトした後 (次に入った人のログイン) では送らない */
    @Test fun notSentAfterSignOut() = runBlocking<Unit> {
        val store = signedIn(retry = listOf(200L, 200L))
        refuseWith = 502
        store.readAll()
        store.stop()
        refuseWith = 0
        delay(700)
        assertEquals(0, serverRead)
        assertEquals(1, asked.size)
    }

    /** アプリが終わっても、次の起動で送る */
    @Test fun survivesRestart() = runBlocking<Unit> {
        val old = signedIn()
        refuseWith = 502
        old.readAll()
        val saved = AppJson.encodeToString(Snapshot.serializer(), old.snapshot()!!)
        old.stop()
        refuseWith = 0
        val store = newStore()
        store.restore(AppJson.decodeFromString(Snapshot.serializer(), saved))
        store.initialLoad("u1")
        assertEquals(1, serverRead)
        assertEquals(t(1), store.read)
        assertEquals(false, store.unread)
    }

    /** 通知の「既読にする」も同じ */
    @Test fun notificationReadIsRetried() = runBlocking<Unit> {
        val store = signedIn()
        refuseWith = 502
        store.advanceReadTime("ch", t(1))
        store.pushReadTimeNow("ch", t(1))
        refuseWith = 0
        store.resync()
        assertEquals(1, serverRead)
        assertEquals(t(1), store.read)
    }
}
