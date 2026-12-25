package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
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
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 名前が古いまま・「不明なユーザー」のまま残らない (D-198)。
 * 偽のサーバーの `user/list` は、本物 (backend ab702f7 の `user.query.ts`) と同じく、削除された人を除いて登録順に返す
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UserRefreshTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val people = java.util.Collections.synchronizedMap(LinkedHashMap<String, String>())
    private val deleted = CopyOnWriteArrayList<String>()
    /** 0 でなければ、人の情報 (1 人・一覧) をこの番号で断る */
    @Volatile private var refuseWith = 0
    @Volatile private var refuseBody = "no"
    private val lists = AtomicInteger()
    private val infos = CopyOnWriteArrayList<String>()
    /** 置くと、一覧の応答を、これが開くまで止める (中身は止める前に決まる) */
    @Volatile private var holdList: CountDownLatch? = null

    private fun json(id: String) = """{"id":"$id","name":"${people[id]}","selfIntroduction":"","isDeleted":${id in deleted}}"""
    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private fun no(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    @Before fun setUp() {
        people["me"] = "me"
        people["u2"] = "alice"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path == "/api/user/info/me" -> ok(json("me"))
                    path.startsWith("/api/user/info/") -> {
                        val id = path.substringAfterLast('/')
                        infos += id
                        if (refuseWith != 0) no(refuseWith, refuseBody) else if (id in people) ok(json(id)) else no(404, "User not found")
                    }
                    path == "/api/user/list" -> {
                        lists.incrementAndGet()
                        if (refuseWith != 0) return no(refuseWith, refuseBody)
                        val all = people.keys.filter { it !in deleted }
                        val from = request.url.queryParameter("cursorUserId")?.let { all.indexOf(it) + 1 } ?: 0
                        val body = all.drop(from).take(request.url.queryParameter("length")!!.toInt()).joinToString(",", "[", "]") { json(it) }
                        holdList?.await(10, TimeUnit.SECONDS)
                        ok(body)
                    }
                    path == "/api/message/get-new" -> ok("{}")
                    path == "/api/server/config" -> ok("{}")
                    else -> ok("[]")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() {
        holdList?.countDown()
        scope.cancel()
        server.close()
    }

    private fun newStore(minInterval: Long = 0, retries: List<Long> = emptyList()): ChatStore {
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-user-refresh")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope, shouldConnect = { false })
            .also { it.userSyncTimes = ChatStore.UserSyncTimes(minInterval, retries, page = 10) }
    }

    /** 前回の内容 (人は [users]) から起動する */
    private suspend fun started(vararg users: User, minInterval: Long = 0, retries: List<Long> = emptyList()) = newStore(minInterval, retries).also {
        it.restore(Snapshot(userId = "me", me = User(id = "me", name = "me"), users = users.toList()))
        it.initialLoad("me")
    }
    private fun ChatStore.name(id: String) = users.value[id]?.name
    private suspend fun until(done: () -> Boolean) = withTimeout(5_000) { while (!done()) delay(10) }

    /** 離れている間に変わった名前が、起き直し・つなぎ直しで新しくなる */
    @Test fun renamedWhileAway() = runBlocking<Unit> {
        people["u2"] = "佐藤"
        val store = started(User(id = "u2", name = "alice"))
        until { store.name("u2") == "佐藤" }
        people["u2"] = "鈴木"
        store.resync()
        until { store.name("u2") == "鈴木" }
        assertEquals("1 人ずつは聞かない", emptyList<String>(), infos.toList())
    }

    /** サーバーの一時的な失敗では「いない人」にせず、後で取れる */
    @Test fun failureIsNotUnknownUser() = runBlocking<Unit> {
        for ((code, body) in listOf(502 to "Bad Gateway", 429 to "Too Many Requests", 401 to "Invalid token", 404 to "<html>404</html>")) {
            val store = started()
            refuseWith = code
            refuseBody = body
            infos.clear()
            store.ensureUser("u2")
            until { infos.isNotEmpty() }
            delay(200)
            assertFalse("$code で入れない", "u2" in store.users.value)
            refuseWith = 0
            store.resync()
            until { store.name("u2") == "alice" }
            assertEquals("$code の後はまとめて聞く", 1, infos.size)
            store.stop()
        }
    }

    /** つなぎ直さなくても、時間をおいて取り直す */
    @Test fun retriedWithoutReconnect() = runBlocking<Unit> {
        val store = started(retries = listOf(200L, 200L, 200L))
        refuseWith = 502
        store.ensureUser("u2")
        until { infos.isNotEmpty() }
        refuseWith = 0
        until { store.name("u2") == "alice" }
    }

    /** 前の版が「不明なユーザー」として保存した人も直る */
    @Test fun savedUnknownIsHealed() = runBlocking<Unit> {
        val store = started(User(id = "u2", name = null, isDeleted = true))
        until { store.name("u2") == "alice" }
        assertEquals(false, store.users.value["u2"]!!.isDeleted)
        assertEquals(emptyList<String>(), infos.toList())
    }

    /** 本当にいない人は「不明なユーザー」にして、繰り返し聞かない。保存もしない */
    @Test fun absentUserIsAskedOnce() = runBlocking<Unit> {
        val store = started()
        store.ensureUser("gone")
        until { "gone" in store.users.value }
        assertEquals("不明なユーザー", store.users.value["gone"]!!.displayName)
        store.ensureUser("gone")
        store.resync()
        delay(300)
        assertEquals(listOf("gone"), infos.toList())
        val m = Message(id = "m", channelId = "ch", userId = "gone", content = "x", createdAt = "2026-12-22T00:00:00.000Z")
        store.handle(AppJson.decodeFromString(WsFrame.serializer(), """{"signal":"message::SendMessage","data":${AppJson.encodeToString(Message.serializer(), m)}}"""))
        assertEquals(emptyList<User>(), store.snapshot()!!.users.filter { it.id == "gone" })
    }

    /** 人数が多くても、50 人ずつまとめて聞く。離れている間に削除された人の名前は残す */
    @Test fun manyUsersInPages() = runBlocking<Unit> {
        for (i in 1..250) people["p$i"] = "new$i"
        deleted += "p7"
        val store = started(*(1..250).map { User(id = "p$it", name = "old$it") }.toTypedArray())
        until { store.name("p250") == "new250" }
        assertEquals("new1", store.name("p1"))
        assertEquals("old7", store.name("p7"))
        until { lists.get() == 6 }
        assertEquals(emptyList<String>(), infos.toList())
    }

    /** 聞いている間に届いた変更を、古い応答で戻さない */
    @Test fun signalDuringFetchWins() = runBlocking<Unit> {
        val hold = CountDownLatch(1)
        holdList = hold
        val store = started(User(id = "u2", name = "alice"))
        until { lists.get() == 1 }
        store.handle(AppJson.decodeFromString(WsFrame.serializer(), """{"signal":"user::ProfileUpdate","data":{"id":"u2","name":"佐藤"}}"""))
        hold.countDown()
        delay(500)
        assertEquals("佐藤", store.name("u2"))
    }

    /** つなぎ直しを繰り返しても、続けては聞かない */
    @Test fun flappingDoesNotMultiplyRequests() = runBlocking<Unit> {
        val store = started(User(id = "u2", name = "alice"), minInterval = 60_000)
        until { lists.get() == 1 }
        delay(200)
        repeat(5) { store.resync() }
        delay(300)
        assertEquals(1, lists.get())
    }
}
