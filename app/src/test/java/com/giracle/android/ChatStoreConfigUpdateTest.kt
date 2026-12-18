package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.Channel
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
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** WebSocket の設定更新 (`server::ConfigUpdate`) が `defaultJoinChannel` を持たないとき、前の値を残す (#260、D-133) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreConfigUpdateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun store(): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(404).build()
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-config")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
    }

    private fun frame(data: String) = WsFrame("server::ConfigUpdate", AppJson.parseToJsonElement(data))

    @Test fun updateWithoutDefaultJoinChannelKeepsPrevious() = runBlocking {
        val store = store()
        store.serverConfig.value = store.serverConfig.value.copy(defaultJoinChannel = listOf(Channel(id = "c1", name = "general")))
        store.handle(frame("""{"name":"new"}"""))
        assertEquals("new", store.serverConfig.value.name)
        assertEquals(listOf("c1"), store.serverConfig.value.defaultJoinChannel?.map { it.id })
    }

    @Test fun updateWithoutDefaultJoinChannelStaysNullOnNewServer() = runBlocking {
        val store = store()
        store.handle(frame("""{"name":"new"}"""))
        assertNull(store.serverConfig.value.defaultJoinChannel)
    }

    @Test fun updateWithDefaultJoinChannelReplaces() = runBlocking {
        val store = store()
        store.serverConfig.value = store.serverConfig.value.copy(defaultJoinChannel = listOf(Channel(id = "c1", name = "general")))
        store.handle(frame("""{"name":"new","defaultJoinChannel":[]}"""))
        assertEquals(emptyList<Channel>(), store.serverConfig.value.defaultJoinChannel)
    }
}
