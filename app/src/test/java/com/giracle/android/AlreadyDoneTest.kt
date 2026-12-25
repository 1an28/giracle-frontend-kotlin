package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.ReactionSummary
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.model.User
import com.giracle.android.data.Snapshot
import com.giracle.android.data.net.ApiException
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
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

/** 応答だけが失われて送り直され、「もうそうなっている」と断られたものを、失敗と出さない (#329、D-193) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AlreadyDoneTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private lateinit var api: GiracleApi
    private lateinit var store: ChatStore
    @Volatile private var answer: (path: String, body: String) -> Pair<Int, String> = { _, _ -> 404 to "" }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val (code, body) = answer(request.url.encodedPath, request.body?.utf8().orEmpty())
                return MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-already")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        api = GiracleApi(http, ep)
        store = ChatStore(api, WsClient(http, scope) { ep }, prefs, scope)
        store.restore(Snapshot(userId = "me", me = User(id = "me", name = "me")))
    }

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    @Test fun alreadyDoneIsNotAFailure() = runBlocking {
        val ops = listOf<Triple<Int, String, suspend () -> Unit>>(
            Triple(400, "Message is already same") { api.edit("m1", "a") },
            Triple(404, "Message not found") { api.delete("m1") },
            Triple(400, "You already reacted this message") { api.react("m1", "ch", "heart") },
            Triple(404, "Reaction does not exist") { api.unreact("m1", "ch", "heart") },
            Triple(400, "Already pinned") { api.pin("m1") },
            Triple(400, "Message is not pinned") { api.unpin("m1") },
            Triple(400, "Already joined") { api.joinChannel("ch") },
            Triple(404, "You are not joined this channel") { api.leaveChannel("ch") },
        )
        for ((code, text, op) in ops) {
            answer = { _, _ -> code to text }
            op()
            // 同じ番号でも、ほかの理由なら失敗のまま
            answer = { _, _ -> code to "Channel not found" }
            assertTrue(text, runCatching { op() }.exceptionOrNull() is ApiException)
        }
    }

    /** 知らせが応答の前でも後でも、自分の 1 回は 1 つと数える */
    @Test fun ownReactionIsCountedOnce() = runBlocking {
        val message = """{"id":"m1","channelId":"ch","userId":"u1","content":"a","reactionSummary":[{"emojiCode":"heart","count":1,"includingYou":false}],"createdAt":"2026-11-28T00:00:00.000Z"}"""
        answer = { path, _ ->
            if ("get-history" in path) 200 to """{"message":"ok","data":{"history":[$message],"atTop":true,"atEnd":true}}"""
            else if ("delete-emoji" in path) 404 to "Reaction does not exist" else 400 to "You already reacted this message"
        }
        store.openChannel("ch")
        fun shown() = store.history("ch").value.messages.single()
        suspend fun signal(name: String, user: String) =
            store.handle(WsFrame("message::$name", AppJson.parseToJsonElement("""{"messageId":"m1","channelId":"ch","userId":"$user","emojiCode":"heart"}""")))

        store.toggleReaction(shown(), "heart")
        assertEquals(listOf(ReactionSummary("heart", 2, true)), shown().reactionSummary)
        signal("AddReaction", "me")
        assertEquals(listOf(ReactionSummary("heart", 2, true)), shown().reactionSummary)
        signal("AddReaction", "u2")
        assertEquals(listOf(ReactionSummary("heart", 3, true)), shown().reactionSummary)

        val before = shown()
        signal("DeleteReaction", "me")
        store.toggleReaction(before, "heart")
        assertEquals(listOf(ReactionSummary("heart", 2, false)), shown().reactionSummary)
    }

    @Test fun changedPasswordIsNotReportedAsWrong() = runBlocking {
        var actual = "new1"
        answer = { _, body ->
            val o = AppJson.parseToJsonElement(body).jsonObject
            if (o["currentPassword"]!!.jsonPrimitive.content == actual) { actual = o["newPassword"]!!.jsonPrimitive.content; 200 to """{"message":"Password changed"}""" }
            else 401 to """{"message":"Current password is incorrect"}"""
        }
        api.changePassword("old1", "new1")
        assertEquals("new1", actual)
        // 本当に違うときは、変えずに断られたまま
        val e = runCatching { api.changePassword("wrong", "new2") }.exceptionOrNull()
        assertTrue("$e", e is ApiException && e.isUnauthorized)
        assertEquals("new1", actual)
    }
}
