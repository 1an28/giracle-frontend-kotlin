package com.giracle.android

import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.model.WsFrame
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 初めて見る人からの知らせにも、送信者の名前を出す (D-203) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticeNameTest {
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val store get() = graph.store
    private val server = MockWebServer()
    private val gate = CountDownLatch(1)
    private val asked = CopyOnWriteArrayList<String>()
    private val got = CopyOnWriteArrayList<InAppNotice>()
    private lateinit var job: Job

    @Before fun setUp() {
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.url.encodedPath.substringAfterLast('/')
                asked += id
                if (id == "slow") gate.await(20, TimeUnit.SECONDS)
                return MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":{"id":"$id","name":"name-$id"}}""").build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        store.restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me"), users = listOf(User(id = "known", name = "alice"))))
        store.notificationConfig.value = store.notificationConfig.value.copy(enabled = true, mode = "all")
        store.appInForeground = false
        job = graph.scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { store.notices.collect { got += it } }
    }

    @After fun tearDown() { gate.countDown(); job.cancel(); server.close() }

    private fun json(id: String, from: String) =
        AppJson.encodeToJsonElement(Message.serializer(), Message(id = id, channelId = "ch1", userId = from, content = id, createdAt = "2026-12-01T00:00:00.000Z"))
    private fun mention(id: String, from: String, type: String = "mention") =
        runBlocking { store.handle(WsFrame("inbox::Added", buildJsonObject { put("type", type); put("message", json(id, from)) })) }
    private fun message(id: String, from: String) = runBlocking { store.handle(WsFrame("message::SendMessage", json(id, from))) }
    private fun await(n: Int) {
        val end = System.currentTimeMillis() + 10_000
        while (got.size < n) { check(System.currentTimeMillis() < end) { "知らせが揃わない $got" }; Thread.sleep(10) }
    }

    @Test fun mentionFromStranger() {
        mention("m1", "new1"); await(1)
        mention("m2", "new2", type = "reply"); await(2)
        assertEquals(listOf("name-new1 さんからのメンション", "name-new2 さんからの返信"), got.map { it.title })
        assertEquals(listOf("name-new1", "name-new2"), got.map { it.sender })
    }

    @Test fun messageFromStranger() {
        message("m1", "new3"); await(1)
        assertEquals("name-new3", got.single().sender)
    }

    /** 知っている人なら、今までどおりその場で出す */
    @Test fun knownIsImmediate() {
        mention("m1", "known")
        assertEquals("alice", got.single().sender)
        assertTrue(asked.isEmpty())
    }

    /** 名前が取れなくても、知らせは出す */
    @Test fun nameNeverHoldsTheNotice() {
        store.noticeNameWaitMs = 200
        mention("m1", "slow"); await(1)
        assertEquals("誰か さんからのメンション", got.single().title)
    }

    /** 待つ間にそのチャンネルを開いたら、新着の知らせは出さない */
    @Test fun openedWhileWaiting() {
        message("m1", "slow")
        store.appInForeground = true; store.currentChannelId = "ch1"
        gate.countDown()
        message("m2", "known"); Thread.sleep(500)
        assertTrue("$got", got.isEmpty())
        store.currentChannelId = null
    }
}
