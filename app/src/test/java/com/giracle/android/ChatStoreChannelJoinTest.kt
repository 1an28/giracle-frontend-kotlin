package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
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
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `channel::Join` で、チャンネルの情報を取ってくる間に同じチャンネルが一覧に入っても、重ねて足さない (#128)。
 * 一覧の更新 (`update`) の中で通信すると、待つ間に一覧が変わったときに更新がやり直され、通信し直して重ねて足していた。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreChannelJoinTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val requested = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @After fun tearDown() {
        release.countDown()
        scope.cancel()
        server.close()
    }

    private fun store(): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.contains("channel/get-info/b")) return MockResponse.Builder().code(404).build()
                requested.countDown()
                release.await(30, TimeUnit.SECONDS)
                val body = """{"message":"ok","data":{"id":"b","name":"B (詳しい情報)"}}"""
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-channel-join")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
    }

    private fun frame(signal: String, data: String) = WsFrame(signal, AppJson.parseToJsonElement(data))

    @Test fun channelAddedDuringFetchIsNotDuplicated() = runBlocking {
        val store = store()
        val join = scope.async { store.handle(frame("channel::Join", """{"channelId":"b"}""")) }
        check(requested.await(10, TimeUnit.SECONDS)) { "チャンネルの情報の取得が始まらない" }
        // 取ってくる間に、別の知らせでそのチャンネルが一覧に入る
        store.handle(frame("channel::UpdateChannel", """{"id":"b","name":"B (更新の知らせ)"}"""))
        release.countDown()
        join.await()
        assertEquals(listOf("b"), store.channels.value.map { it.id })
    }
}
