package com.giracle.android

import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.TokenStore
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** サーバー設定の保存で、`defaultJoinChannel` を返さないサーバーには `DefaultJoinChannel` を送らない (#260、D-133) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ServerConfigBodyTest {
    private val server = MockWebServer()
    private lateinit var api: GiracleApi

    @Before fun setUp() {
        server.start()
        val store = object : TokenStore { override var token: String? = null }
        api = GiracleApi(buildOkHttp(store, null), Endpoint.parse(server.url("/").toString())!!)
    }

    @After fun tearDown() { server.close() }

    private fun reply(data: String) =
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build())

    @Test fun configWithoutDefaultJoinChannelIsNull() = runBlocking {
        reply("""{"name":"g"}""")
        assertNull(api.serverConfig().defaultJoinChannel)
    }

    @Test fun configWithDefaultJoinChannelIsKept() = runBlocking {
        reply("""{"name":"g","defaultJoinChannel":[]}""")
        assertEquals(emptyList<Any>(), api.serverConfig().defaultJoinChannel)
    }

    @Test fun nullDefaultJoinChannelIsNotSent() = runBlocking {
        reply("null")
        api.changeServerConfig(true, false, "", 3000, 512_000, null, false)
        val body = server.takeRequest().body!!.utf8()
        assertFalse(body, body.contains("DefaultJoinChannel"))
        assertTrue(body, body.contains("MessageMaxLength"))
    }

    @Test fun givenDefaultJoinChannelIsSent() = runBlocking {
        reply("null")
        api.changeServerConfig(true, false, "", 3000, 512_000, listOf("c1"), false)
        val body = server.takeRequest().body!!.utf8()
        assertTrue(body, body.contains(""""DefaultJoinChannel":["c1"]"""))
    }
}
