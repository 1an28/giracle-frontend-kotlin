package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.ServerConfig
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.MaybeDeliveredException
import com.giracle.android.data.net.readable
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.login.LoginScreen
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.EOFException
import java.io.IOException

/** 断られた理由を、読める日本語で出す (D-188) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ErrorTextTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()

    @After fun tearDown() { runCatching { server.close() } }

    private fun text(code: Int, body: String) = ApiException(code, body).readable()

    @Test fun knownReasonsAreJapanese() {
        assertEquals("ユーザー名かパスワードが違います", text(400, """{"message":"Auth info is incorrect"}"""))
        assertEquals("この操作をする権限がありません", text(401, "Role level not enough"))
        assertEquals("チャンネルが見つかりません。削除されたか、見る権限がありません", text(404, "Channel not found"))
        assertEquals("メッセージが長すぎます (3000 文字まで)", text(400, "Message is too long. Maximum length is 3000"))
        assertEquals("操作が多すぎます。少し待ってください", text(429, "Too Many Requests"))
        assertEquals("サーバーが処理できませんでした (500)。入力が長すぎる、同じ名前が既にある、サーバー側の問題のどれかです", text(500, "somethin went wrong :("))
    }

    @Test fun unknownReasonsAreShownAsTheyAre() {
        assertEquals("Something new", text(400, """{"message":"Something new"}"""))
        assertEquals("Something new", text(400, "\"Something new\""))
        assertEquals("権限がないか、ログインが切れています (Something new)", text(401, "Something new"))
        assertEquals("見つかりません (Something new)", text(404, """{"message":"Something new"}"""))
    }

    @Test fun uselessBodiesAreNotShown() {
        val page = "\n<!DOCTYPE html><html><body>nginx</body></html>"
        assertEquals("Giracle のサーバーからの返事ではありません (404)。URL とネットワークを確かめてください", text(404, page))
        assertEquals("サーバーが応答していません (502)。少し待ってから試してください", text(502, page))
        assertEquals("サーバーが応答していません (530)。少し待ってから試してください", text(530, "error code: 1033"))
        assertEquals("サーバーが処理できませんでした (500)", text(500, """{"message":"Internal error"}"""))
        assertEquals("ファイルが大きすぎます", text(413, page))
        for (body in listOf("", "{}", """{"message":{"a":1}}""", """{"message":null}""", "x".repeat(201))) assertEquals("エラー (400)", text(400, body))
        assertEquals("見つかりません", text(404, ""))
    }

    @Test fun networkFailuresAreJapanese() {
        val cut = IOException("unexpected end of stream on https://example.com/...", EOFException())
        assertEquals("通信が途中で切れました", cut.readable())
        assertEquals("通信が途中で切れました", MaybeDeliveredException(cut).readable())
        assertEquals("サーバーに接続できません", java.net.ConnectException("Failed to connect to /10.0.0.1:80").readable())
        assertEquals("通信がタイムアウトしました", java.io.InterruptedIOException("timeout").readable())
    }

    private fun openLogin(answer: (String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request.url.encodedPath)
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
        rule.setContent { CompositionLocalProvider(LocalGraph provides graph) { LoginScreen() } }
    }

    private fun waitText(text: String) =
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun wrongPasswordIsToldOnTheLoginScreen() {
        openLogin { path ->
            if (path.endsWith("sign-in")) MockResponse.Builder().code(400).body("""{"message":"Auth info is incorrect"}""").build()
            else MockResponse.Builder().body("""{"message":"ok","data":${AppJson.encodeToString(ServerConfig.serializer(), ServerConfig(name = "テスト"))}}""").build()
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag(TestTags.LOGIN_USERNAME).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(TestTags.LOGIN_USERNAME).performScrollTo().performTextInput("me")
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performScrollTo().performTextInput("wrong-password")
        rule.onNodeWithTag(TestTags.LOGIN_SUBMIT).performScrollTo().performClick()
        waitText("ユーザー名かパスワードが違います")
    }

    /** URL を打ち間違えて、別のサイトのページ (200) が返ったとき */
    @Test fun anotherSiteIsToldOnTheLoginScreen() {
        openLogin { MockResponse.Builder().body("<!DOCTYPE html><html><body>welcome</body></html>").build() }
        waitText("サーバーの返事を読み取れませんでした。Giracle のサーバーか確かめてください")
        assertFalse(rule.onAllNodesWithText("html", substring = true).fetchSemanticsNodes().isNotEmpty())
    }
}
