package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 古い既読の時刻で、新しい既読と新着の未読の印を消さない (#308、D-162)。
 * 知らせは [ChatStore.handle] に順に渡し、「既読 → 新着 → 古い既読の知らせ」の順を必ず作る
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreReadTimeTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    /** サーバーに届いた既読の時刻 (届いた順) */
    private val pushed = CopyOnWriteArrayList<String>()
    /** 最新の 1 件 (履歴の応答)。1〜3 のどれか */
    @Volatile private var latest = 1
    @Volatile private var readTimesBody = "[]"
    @Volatile private var hasNewBody = "{}"
    /** 置くと、既読の時刻・未読の印の応答を、これが開くまで止める (中身は止める前に決まる) */
    @Volatile private var holdLoad: CountDownLatch? = null
    private val loadAsked = CountDownLatch(2)
    /** 既読の更新を受けたときに、応答の前に呼ぶ */
    @Volatile private var onPush: (() -> Unit)? = null

    @After fun tearDown() {
        holdLoad?.countDown()
        scope.cancel()
        server.close()
    }

    private fun t(n: Int) = "2026-12-22T00:00:0$n.000Z"
    private fun msg(n: Int, userId: String = "u2") = Message(id = "$n", channelId = "ch", userId = userId, content = "m$n", createdAt = t(n))
    private fun json(n: Int, userId: String = "u2") = """{"id":"$n","channelId":"ch","userId":"$userId","content":"m$n","createdAt":"${t(n)}"}"""

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private val store: ChatStore by lazy {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                fun held(body: String): MockResponse {
                    loadAsked.countDown()
                    holdLoad?.await(10, TimeUnit.SECONDS)
                    return ok(body)
                }
                return when {
                    path.startsWith("/api/channel/get-history/") ->
                        ok("""{"history":[${(latest downTo 1).joinToString(",") { json(it) }}],"atTop":true,"atEnd":true}""")
                    path == "/api/message/read-time/update" -> {
                        pushed += Regex("\"readTime\":\"([^\"]+)\"").find(request.body!!.utf8())!!.groupValues[1]
                        onPush?.invoke()
                        ok("{}")
                    }
                    path == "/api/message/read-time/get" -> held(readTimesBody)
                    path == "/api/message/get-new" -> held(hasNewBody)
                    path.startsWith("/api/user/info/") -> ok("""{"id":"${path.substringAfterLast('/')}","name":"n"}""")
                    path == "/api/server/config" -> ok("{}")
                    else -> ok("[]")
                }
            }
        }
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-read-time")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope, shouldConnect = { false })
            .also { it.me.value = User(id = "u1", name = "me") }
    }

    private suspend fun signal(name: String, data: String) =
        store.handle(AppJson.decodeFromString(WsFrame.serializer(), """{"signal":"$name","data":$data}"""))
    private suspend fun arrive(n: Int, userId: String = "u2") = signal("message::SendMessage", json(n, userId))
    private suspend fun read(n: Int, userId: String = "u1") =
        signal("message::ReadTimeUpdated", """{"userId":"$userId","channelId":"ch","readTime":"${t(n)}"}""")

    private val unread get() = store.hasNew.value["ch"] == true
    private val readTime get() = store.readTimes.value["ch"]

    /** チャンネルを開いて最新まで読み、ホームへ戻る */
    private suspend fun openReadAndLeave() {
        store.openChannel("ch")
        store.markRead("ch")
        store.currentChannelId = null
    }

    private suspend fun waitPushed(n: Int) = withTimeout(5_000) { while (pushed.size < n) delay(10) }

    /** #308: 既読にした直後に新着が届き、その後に自分の既読が返ってくる */
    @Test fun lateReadSignalKeepsNewerUnread() = runBlocking<Unit> {
        openReadAndLeave()
        arrive(2)
        assertEquals(true, unread)
        read(1)
        assertEquals("見ていない新着の未読が残る", true, unread)
        assertEquals(t(1), readTime)
    }

    /** 履歴を持たない (開いたことのない) チャンネルでも、新着より前の既読では消さない */
    @Test fun olderReadKeepsUnreadWithoutHistory() = runBlocking<Unit> {
        arrive(2)
        read(1)
        assertEquals(true, unread)
        read(2)
        assertEquals("別の端末で最新まで読んだら消える", false, unread)
    }

    /** 手元の既読より前の時刻では、既読の時刻を戻さない */
    @Test fun readTimeDoesNotGoBack() = runBlocking<Unit> {
        read(3)
        read(1)
        assertEquals(t(3), readTime)
    }

    /** 最新が分からないチャンネル (起動時にサーバーから未読とだけ聞いた) は、別の端末の既読で消す */
    @Test fun readElsewhereClearsWhenLatestUnknown() = runBlocking<Unit> {
        store.hasNew.value = mapOf("ch" to true)
        read(1)
        assertEquals(false, unread)
    }

    /** 新着が消されて、残りを別の端末で読んだら消える (消えた発言の時刻と比べない) */
    @Test fun readElsewhereClearsAfterNewestDeleted() = runBlocking<Unit> {
        arrive(1)
        arrive(2)
        signal("message::MessageDeleted", """{"messageId":"2","channelId":"ch"}""")
        read(1)
        assertEquals(false, unread)
    }

    /** 自分がほかの端末から送ると、その既読で消える。ほかの人の既読では消えない */
    @Test fun ownMessageClearsAndOthersReadDoesNot() = runBlocking<Unit> {
        arrive(1)
        read(1, userId = "u2")
        assertEquals(true, unread)
        arrive(2, userId = "u1")
        waitPushed(1)
        assertEquals(listOf(t(2)), pushed)
        read(2)
        assertEquals(false, unread)
    }

    /** 止めてあった古い自分の発言が後から届いても、進んだ既読を戻さず、送る前の新しい既読を取り消さない */
    @Test fun olderOwnMessageDoesNotRewind() = runBlocking<Unit> {
        latest = 3
        openReadAndLeave()
        arrive(2, userId = "u1")
        assertEquals(t(3), readTime)
        waitPushed(1)
        delay(500)
        assertEquals(listOf(t(3)), pushed)
    }

    /** 「すべて既読」: 最新が消されていても印が残らない */
    @Test fun markAllReadAfterNewestDeleted() = runBlocking<Unit> {
        arrive(1)
        arrive(2)
        signal("message::MessageDeleted", """{"messageId":"2","channelId":"ch"}""")
        latest = 1
        assertEquals(0, store.markAllRead())
        assertEquals(false, unread)
    }

    /** 「すべて既読」の最中に、新着が届き、開いて読むと、その後の古い時刻で既読が戻らない。読まなければ未読が残る */
    @Test fun markAllReadDoesNotRewind() = runBlocking<Unit> {
        arrive(1)
        onPush = { onPush = null; runBlocking { arrive(2); latest = 2; openReadAndLeave() } }
        store.markAllRead()
        assertEquals(t(2), readTime)
        assertEquals(false, unread)

        arrive(3)
        latest = 3
        onPush = { onPush = null; runBlocking { signal("message::SendMessage", json(4)) } }
        store.markAllRead()
        assertEquals("最中に届いた新着は残る", true, unread)
    }

    /** 起動の読み込みの最中に開いて読んだチャンネルが、読む前にサーバーが決めた応答で未読に戻らない */
    @Test fun readDuringLoadIsNotOverwritten() = runBlocking<Unit> {
        latest = 2
        readTimesBody = """[{"userId":"u1","channelId":"ch","readTime":"${t(1)}"},{"userId":"u1","channelId":"other","readTime":"${t(1)}"}]"""
        hasNewBody = """{"ch":true,"other":true}"""
        val hold = CountDownLatch(1)
        holdLoad = hold
        store.restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me")))
        store.readTimes.value = mapOf("other" to t(3))
        val load = async(Dispatchers.Default) { store.initialLoad("u1") }
        check(loadAsked.await(5, TimeUnit.SECONDS))
        openReadAndLeave()
        hold.countDown()
        load.await()
        assertEquals("読んだチャンネルは既読のまま", null, store.hasNew.value["ch"])
        assertEquals(t(2), readTime)
        // 読み込みの間に手元で読んでいないチャンネルは、サーバーの値をそのまま使う
        assertEquals(true, store.hasNew.value["other"])
        assertEquals(t(1), store.readTimes.value["other"])
    }
}
