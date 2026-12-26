package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.InboxItem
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 自分の操作での削除 (#291)。削除の知らせはそのチャンネルの参加者にだけ届く (backend #192) ので、
 * 参加していないチャンネルでも、削除が成功したら知らせを待たずに手元から消す。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreDeleteTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @Volatile private var deleteCode = 200
    /** 履歴の問い合わせに返す id (新しい順) */
    @Volatile private var serverIds = listOf(3, 2, 1)
    /** 削除の応答を止める門。[deleteEntered] は削除の問い合わせが届いたこと */
    @Volatile private var deleteGate: java.util.concurrent.CountDownLatch? = null
    private val deleteEntered = java.util.concurrent.Semaphore(0)

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun msg(id: Int) = Message(id = "$id", channelId = "ch", userId = "u1", content = "m$id", createdAt = "2026-12-22T00:00:0$id.000Z")

    private fun store(joined: Boolean = false): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val (code, body) = when {
                    path.contains("channel/get-history/") -> {
                        val history = serverIds.joinToString(",") { AppJson.encodeToString(Message.serializer(), msg(it)) }
                        200 to """{"message":"ok","data":{"history":[$history],"atTop":true,"atEnd":true}}"""
                    }
                    path.endsWith("message/delete") -> {
                        deleteEntered.release()
                        deleteGate?.let { check(it.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "門が開かない" } }
                        deleteCode to """{"message":"x","data":"3"}"""
                    }
                    else -> 404 to """{"message":"not found"}"""
                }
                return MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-delete")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope).apply {
            restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me", channelJoin = if (joined) listOf(ChannelRef("ch")) else emptyList()), inbox = listOf(InboxItem(type = "mention", messageId = "3", message = msg(3), happendAt = msg(3).createdAt))))
        }
    }

    private fun ChatStore.ids() = history("ch").value.messages.map { it.id }
    private suspend fun ChatStore.wsDeleted(id: String) =
        handle(WsFrame("message::MessageDeleted", buildJsonObject { put("messageId", id); put("channelId", "ch") }))

    /** 知らせが届かなくても (参加していないチャンネル)、履歴・受信箱・最後の発言から消える。後から取った応答にも戻らない */
    @Test fun successAppliesWithoutSignal() = runBlocking {
        val store = store()
        store.openChannel("ch")
        assertEquals("3", store.lastMessage("ch").value?.id)
        store.deleteMessage(msg(3))
        assertEquals(listOf("2", "1"), store.ids())
        assertEquals("2", store.lastMessage("ch").value?.id)
        assertTrue(store.inbox.value.isEmpty())
        // 偽のサーバーは消された 3 をまだ返す (消される前の応答を表す)
        store.jumpToLatest("ch")
        assertEquals(listOf("2", "1"), store.ids())
    }

    /** 参加しているチャンネルでは知らせも届く。前でも後でも、二重に当てて最後の発言などが狂わない */
    @Test fun signalAndResponseBothApply() = runBlocking {
        val store = store()
        store.openChannel("ch")
        store.deleteMessage(msg(3))
        store.wsDeleted("3")
        assertEquals(listOf("2", "1"), store.ids())
        assertEquals("2", store.lastMessage("ch").value?.id)

        // 知らせが先で、応答が後
        deleteGate = java.util.concurrent.CountDownLatch(1)
        deleteEntered.drainPermits()
        val job = launch(Dispatchers.Default) { store.deleteMessage(msg(2)) }
        check(deleteEntered.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS))
        store.wsDeleted("2")
        deleteGate!!.countDown()
        job.join()
        assertEquals(listOf("1"), store.ids())
        assertEquals("1", store.lastMessage("ch").value?.id)
    }

    /** 参加していないチャンネルは知らせが届かないので、離れて開き直したら取り直し、ほかの人が消した発言を残さない */
    @Test fun previewRefetchesOnReopen() = runBlocking {
        val store = store()
        store.openChannel("ch")
        store.leaveChannel("ch")
        serverIds = listOf(3, 1)
        store.openChannel("ch")
        assertEquals(listOf("3", "1"), store.ids())
    }

    /** 参加しているチャンネルは知らせで追えるので、開き直しても取り直さない */
    @Test fun joinedDoesNotRefetchOnReopen() = runBlocking {
        val store = store(joined = true)
        store.openChannel("ch")
        store.leaveChannel("ch")
        serverIds = listOf(3, 1)
        store.openChannel("ch")
        assertEquals(listOf("3", "2", "1"), store.ids())
    }

    /** 削除に失敗したら、何も消さない */
    @Test fun failureKeeps() = runBlocking {
        val store = store()
        store.openChannel("ch")
        deleteCode = 404
        assertTrue(runCatching { store.deleteMessage(msg(3)) }.isFailure)
        assertEquals(listOf("3", "2", "1"), store.ids())
        assertEquals("3", store.lastMessage("ch").value?.id)
        assertEquals(1, store.inbox.value.size)
    }

    /** 画面からの操作 ([ChatStore.actions]) は、ログインが終わったら取り消す (離れたときは続ける。[ActOutlivesScreenTest]) */
    @Test fun cancelledWhenLoginEnds() = runBlocking {
        val store = store()
        store.openChannel("ch")
        deleteGate = java.util.concurrent.CountDownLatch(1)
        val job = store.actions.launch { store.deleteMessage(msg(3)) }
        check(deleteEntered.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS))
        store.stop()
        deleteGate!!.countDown()
        job.join()
        assertEquals(listOf("3", "2", "1"), store.ids())
    }
}
