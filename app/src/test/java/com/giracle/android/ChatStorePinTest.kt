package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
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
import kotlinx.coroutines.runBlocking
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

/**
 * ピン留め (D-091) の、サーバーに頼らない部分:
 * 古いサーバー (履歴に isPinned が無い) を非対応と判定すること、WebSocket の知らせで印が変わること、
 * 編集の知らせ (isPinned を含まない) で印が消えないこと
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStorePinTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun store(historyItem: String): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.contains("channel/get-history")) return MockResponse.Builder().code(404).build()
                val body = """{"message":"ok","data":{"history":[$historyItem],"atTop":true,"atEnd":true}}"""
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-pin")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
    }

    private fun frame(signal: String, data: String) = WsFrame(signal, AppJson.parseToJsonElement(data))

    @Test fun oldServerIsNotSupported() = runBlocking {
        val store = store("""{"id":"m1","channelId":"ch","userId":"u1","content":"a","createdAt":"2026-11-28T00:00:00.000Z"}""")
        assertEquals(null, store.pinSupported.value)
        store.openChannel("ch")
        assertEquals(false, store.pinSupported.value)
        assertFalse(store.history("ch").value.messages.single().pinned)
    }

    @Test fun pinSignalsUpdateMessage() = runBlocking {
        val store = store("""{"id":"m1","channelId":"ch","userId":"u1","content":"a","isPinned":false,"createdAt":"2026-11-28T00:00:00.000Z"}""")
        store.openChannel("ch")
        assertEquals(true, store.pinSupported.value)
        store.handle(frame("message::Pinned", """{"messageId":"m1","channelId":"ch"}"""))
        assertTrue(store.history("ch").value.messages.single().pinned)
        // 編集の知らせには isPinned が付かない。印を消さない
        store.handle(frame("message::UpdateMessage", """{"id":"m1","channelId":"ch","userId":"u1","content":"b","isEdited":true,"createdAt":"2026-11-28T00:00:00.000Z"}"""))
        val edited = store.history("ch").value.messages.single()
        assertEquals("b", edited.content)
        assertTrue(edited.pinned)
        store.handle(frame("message::Unpinned", """{"messageId":"m1","channelId":"ch"}"""))
        assertFalse(store.history("ch").value.messages.single().pinned)
    }
}
