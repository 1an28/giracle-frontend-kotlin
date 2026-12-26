package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.Root
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * サーバーを変える操作は、押してすぐ画面を離れても最後まで行い、失敗したら知らせる (D-216)。
 * 偽のサーバーで応答を止め、その間に画面を離れてから、応答を返す。入力のダイアログは [FormKeepTest] で見る
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ActOutlivesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val open = mutableStateOf<Pair<String, String?>?>(null)
    private val server = MockWebServer()

    /** 応答を止める操作 (パスの終わり) と、止める門 */
    @Volatile private var gated = ""
    private val gate = CountDownLatch(1)
    /** 止めた操作を断るなら、その番号と文 */
    @Volatile private var refuse: Pair<Int, String>? = null
    @Volatile private var loginAs = "u1"
    /** 届いた操作 (「トークン パス」)。読み込み (GET) は入れない */
    private val acts = CopyOnWriteArrayList<String>()

    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private val message = """{"id":"m1","channelId":"c0","userId":"u1","content":"発言","reactionSummary":[{"emojiCode":"heart","count":1,"includingYou":false}],"createdAt":"2026-12-20T00:00:00.000Z"}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath.removePrefix("/api/")
                if (request.method != "GET") acts += request.headers["Cookie"].orEmpty().removePrefix("token=") + " " + p
                if (gated.isNotEmpty() && p.endsWith(gated)) {
                    gate.await(30, TimeUnit.SECONDS)
                    refuse?.let { return MockResponse.Builder().code(it.first).body(it.second).build() }
                }
                return when {
                    p == "/ws" || p == "ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
                    p == "user/sign-in" -> ok("""{"userId":"$loginAs"}""").newBuilder().addHeader("Set-Cookie", "token=t-$loginAs; Path=/").build()
                    p == "user/info/u2" -> ok("""{"id":"u2","name":"ボブ"}""")
                    p.startsWith("user/info/") -> ok("""{"id":"${p.takeLast(2)}","name":"me-${p.takeLast(2)}","ChannelJoin":[{"channelId":"c0"},{"channelId":"c1"}],"RoleLink":[{"roleId":"HOST"}]}""")
                    p == "user/list" -> ok("""[{"id":"u2","name":"ボブ"}]""")
                    p == "user/reset-password" -> ok("""{"newPassword":"new-pass"}""")
                    p == "role/list" -> ok("""[{"id":"HOST","name":"ホスト","manageServer":true}]""")
                    p == "server/config" || p == "message/get-new" -> ok("{}")
                    p == "channel/list" -> ok("""[{"id":"c0","name":"ch0"},{"id":"c1","name":"ch1"}]""")
                    p.startsWith("channel/get-info/") -> ok("""{"id":"${p.takeLast(2)}","name":"ch${p.takeLast(1)}"}""")
                    p == "channel/create" -> ok("""{"channelId":"c2"}""")
                    p == "message/inbox" -> ok("""[{"type":"mention","messageId":"m1","happendAt":"2026-12-20T00:00:00.000Z","Message":$message}]""")
                    p.endsWith("get-history/c0") -> ok("""{"history":[$message],"atTop":true,"atEnd":true}""")
                    "get-history" in p -> ok("""{"history":[],"atTop":true,"atEnd":true}""")
                    else -> ok("[]")
                }
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        graph.prefs.lastChannelId = null
        graph.setForeground(true)
        login()
        rule.setContent { Root(graph, open) }
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        settle()
        ShadowToast.reset()
        acts.clear()
    }

    @After fun tearDown() {
        gate.countDown()
        graph.ws.stop()
        Thread.sleep(100)
        runCatching { server.close() }
    }

    private fun login() = runBlocking { graph.signIn("me", "pass") }
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(15) { step() }
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what にならない。届いた操作=$acts 知らせ=${toasts()}" }; step() }
    }
    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle() }
    private fun openC0() { rule.runOnIdle { open.value = "c0" to null }; waitFor("一覧") { exists(TestTags.message("m1")) }; settle() }
    private fun press(label: String) { rule.onNodeWithContentDescription(label).performClick(); settle() }
    /** 文字のあるボタン。後から出た窓のものを優先する */
    private fun button(label: String) {
        val m = hasText(label) and hasClickAction() and !hasSetTextAction()
        waitFor("「$label」が出る") { rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() }
        val all = rule.onAllNodes(m)
        all[all.fetchSemanticsNodes().lastIndex].performSemanticsAction(SemanticsActions.OnClick)
        repeat(3) { step() }
    }
    private fun toasts(): List<String> = List(ShadowToast.shownToastCount()) { ShadowToast.getTextOfLatestToast() }
    private fun arrived(path: String) = acts.count { it.endsWith(" $path") }

    /** [path] の応答を止めて [press] し、[leave] で離れてから応答を返す */
    private fun leaveWhile(path: String, press: () -> Unit, leave: () -> Unit) {
        gated = path
        press()
        waitFor("$path が届く") { arrived(path) == 1 }
        leave()
        assertEquals("離れただけでは何も知らせない", emptyList<String>(), toasts())
        gate.countDown()
    }

    private fun history() = graph.store.history("c0").value.messages.single()

    // ---------- 最後まで行う ----------

    @Test fun reactionIsAppliedAfterLeaving() {
        openC0()
        leaveWhile("message/emoji-reaction", { rule.onNodeWithTag(TestTags.reaction("m1", "heart")).performClick() }, ::back)
        waitFor("付く") { history().reactionSummary.single().includingYou }
        settle()
        assertEquals(emptyList<String>(), toasts())
    }

    @Test fun muteIsAppliedAfterLeaving() {
        openC0()
        leaveWhile("notification/mute-channel", { rule.onNodeWithContentDescription("ミュート").performClick() }, ::back)
        waitFor("ミュートされる") { "c0" in graph.store.mutedChannels.value }
    }

    // ---------- 知らせ ----------

    @Test fun failureAfterLeavingIsToldInJapanese() {
        refuse = 403 to "Role level not enough"
        openC0()
        leaveWhile("notification/mute-channel", { rule.onNodeWithContentDescription("ミュート").performClick() }, ::back)
        waitFor("知らせる") { toasts().isNotEmpty() }
        assertTrue("${toasts()}", toasts().single().endsWith("この操作をする権限がありません"))
    }

    private fun deleteM1() {
        rule.onNodeWithTag(TestTags.message("m1")).performSemanticsAction(SemanticsActions.OnLongClick); settle()
        button("削除"); settle()
        button("削除")
    }

    /** 打ち直した途中の本文も、消した発言と一緒に捨てる */
    @Test fun deleteAfterLeavingDropsEdit() {
        val app = ApplicationProvider.getApplicationContext<GiracleApp>()
        openC0()
        rule.runOnIdle { Drafts.editsOf(app, "c0").apply { start(history()); active!!.text = "直し"; persist() } }
        leaveWhile("message/delete", ::deleteM1, ::back)
        waitFor("消える") { graph.store.history("c0").value.messages.isEmpty() }
        settle()
        assertEquals(emptyList<String>(), toasts())
        assertEquals(null, Drafts.editsOf(app, "c0").active)
    }

    @Test fun failedDeleteIsToldAfterLeaving() {
        refuse = 500 to ""
        openC0()
        leaveWhile("message/delete", ::deleteM1, ::back)
        waitFor("知らせる") { toasts().isNotEmpty() }
        assertEquals("メッセージを削除できませんでした: サーバーが処理できませんでした (500)", toasts().single())
        assertEquals("m1", history().id)
    }

    /** 新しいパスワードは応答にしか無い。見せる画面が無くなっていたら、もう一度リセットが要ると知らせる */
    @Test fun resetPasswordIsToldAfterLeaving() {
        rule.onNodeWithTag(TestTags.HOME_MEMBERS).performClick(); settle()
        button("ボブ"); settle()
        leaveWhile("user/reset-password", { button("パスワードをリセット"); button("リセット") }, { rule.runOnIdle { open.value = "c1" to null }; settle() })
        waitFor("知らせる") { toasts().isNotEmpty() }
        assertTrue("${toasts()}", toasts().single().contains("もう一度リセット"))
    }

    // ---------- 離れた後の画面 ----------

    private fun leaveChannel(leave: () -> Unit) {
        openC0(); press("チャンネル情報")
        leaveWhile("channel/leave", {
            rule.onNode(hasText("チャンネルから退出") and hasClickAction()).performScrollTo().performClick(); settle()
            rule.onNodeWithTag(TestTags.CONFIRM_OK).performClick()
        }, leave)
    }

    @Test fun leavingChannelDoesNotMoveOtherScreen() {
        leaveChannel { rule.runOnIdle { open.value = "c1" to null }; settle() }
        settle()
        assertTrue(exists(TestTags.SCREEN_CHANNEL))
        assertEquals(emptyList<String>(), toasts())
    }

    /** 画面に残っていれば、今までどおりホームへ戻る */
    @Test fun leavingChannelGoesHomeWhenStaying() {
        leaveChannel { settle() }
        waitFor("ホームに戻る") { exists(TestTags.SCREEN_HOME) }
    }

    // ---------- ログアウト ----------

    /** 操作の途中でログアウトして別の人が入ったら、その人に失敗を知らせず、その人の状態も変えない */
    @Test fun logoutStopsActs() {
        refuse = 500 to ""
        openC0()
        leaveWhile("notification/mute-channel", { rule.onNodeWithContentDescription("ミュート").performClick() }, {
            runBlocking { graph.signOut() }
            loginAs = "u9"
            login(); settle()
        })
        settle()
        assertEquals("u9", graph.prefs.userId)
        assertEquals(emptyList<String>(), toasts())
        assertEquals(emptySet<String>(), graph.store.mutedChannels.value)
    }

    /** 前の人の画面が残っている間に始めた操作は、行わない */
    @Test fun actsOfEndedLoginDoNotStart() {
        val old = graph.store
        runBlocking { graph.signOut() }
        loginAs = "u9"
        login(); settle(); acts.clear()
        runBlocking { old.readInbox("m1") }
        settle()
        assertFalse("$acts", acts.any { it.endsWith("message/inbox/read") })
    }
}
