package com.giracle.android

import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.net.ApiException
import kotlinx.coroutines.runBlocking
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

/** 新規登録の応答だけが失われ、もう一度押して「同じ名前がいる」と断られたとき (#329、D-193) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignUpAgainTest {
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()

    @After fun tearDown() {
        graph.setForeground(false)
        server.close()
    }

    @Test fun ownNameSignsInAndAnothersIsRefused() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val (code, body) = when {
                    path.endsWith("sign-up") -> 400 to """{"message":"User already exists"}"""
                    path.endsWith("sign-in") && "right" in request.body!!.utf8() -> 200 to """{"message":"ok","data":{"userId":"me"}}"""
                    path.endsWith("sign-in") -> 400 to """{"message":"Auth info is incorrect"}"""
                    else -> 404 to ""
                }
                return MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
        val e = runCatching { graph.signUp("alice", "wrong", null) }.exceptionOrNull()
        assertTrue("$e", e is ApiException && "User already exists" in e.body)
        assertTrue(graph.phase.value is AppPhase.SignedOut)
        graph.signUp("alice", "right", null)
        assertEquals("me", (graph.phase.value as AppPhase.SignedIn).userId)
    }
}
