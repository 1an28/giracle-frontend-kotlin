package com.giracle.android

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.WsClient
import com.giracle.android.ui.Root
import com.giracle.android.ui.channel.Attachment
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.home.HomeRowProbe
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap

private val app get() = ApplicationProvider.getApplicationContext<GiracleApp>()
private val replyTarget = Message(id = "m5", channelId = "c0", userId = "u2", content = "発言", createdAt = "2026-12-20T00:00:00.000Z")

/** ホームの行に出す下書き ([Drafts.marks]) が、いつ変わるか (D-211) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DraftMarksTest {
    private val marks get() = Drafts.marks.value
    private fun file() = Attachment(Uri.parse("content://x/a"), "a.png", 1)

    @Before fun setUp() = Drafts.clear(app)
    @After fun tearDown() = Drafts.clear(app)

    @Test fun typingAloneDoesNotChangeIt() {
        Drafts.set("c0", "あ")
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.persist(app, "c0")
        assertEquals(mapOf("c0" to "あ"), marks)
        Drafts.set("c0", "  \n"); Drafts.persist(app, "c0")
        assertEquals(emptyMap<String, String>(), marks)
    }

    @Test fun sendingRemovesItAndFailureBringsItBack() {
        Drafts.set("c0", "一つ目"); Drafts.persist(app, "c0")
        Drafts.startSend("c0")
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.loadMarks(app) // 端末には、送れたと分かるまで残してある。それを拾わない
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.failSend(app, "c0", "一つ目", emptyList())
        assertEquals(mapOf("c0" to "一つ目"), marks)
        Drafts.startSend("c0"); Drafts.finishSend(app, "c0")
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.failSend(app, "c0", "", listOf(file()))
        assertEquals(mapOf("c0" to "(添付ファイル 1 件)"), marks)
    }

    @Test fun filesShowButReplyAloneDoesNot() {
        Drafts.replyOf(app, "c0").set(replyTarget)
        Drafts.mark(app, "c0")
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.attachmentsOf("c0") += file(); Drafts.attachmentsOf("c0") += file()
        Drafts.mark(app, "c0")
        assertEquals(mapOf("c0" to "(添付ファイル 2 件)"), marks)
        Drafts.set("c0", "本文"); Drafts.mark(app, "c0")
        assertEquals(mapOf("c0" to "本文"), marks)
    }

    @Test fun loadedAfterRestartAndGoneAfterClear() {
        Drafts.set("c0", "前の人"); Drafts.persist(app, "c0")
        Drafts.forgetDraftsInMemory()
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.loadMarks(app)
        assertEquals(mapOf("c0" to "前の人"), marks)
        Drafts.clear(app)
        assertEquals(emptyMap<String, String>(), marks)
        Drafts.loadMarks(app); Drafts.mark(app, "c0")
        assertEquals(emptyMap<String, String>(), marks)
    }
}

/** ホームの行の 2 段目に、下書きと止まっている発言を出す (D-211)。偽のサーバーで、アプリ全体 (Root) を操作する */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class HomeNoteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = app.graph
    private val server = MockWebServer()
    private val open = mutableStateOf<Pair<String, String?>?>(null)
    @Volatile private var loginAs = "u1"
    @Volatile private var ended = false
    private val composed = ConcurrentHashMap<String, Int>()

    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    @Before fun setUp() {
        Drafts.clear(app); graph.outbox.clear(); graph.prefs.clearSession()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                if (p == "/api/user/sign-in") { ended = false; return ok("""{"userId":"$loginAs"}""").newBuilder().addHeader("Set-Cookie", "token=t-$loginAs; Path=/").build() }
                if (p == "/ws") return MockResponse.Builder().code(404).build()
                if (p == "/api/ws") return MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (ended) { webSocket.send("""{"signal":"ERROR","data":"token is expired"}"""); webSocket.close(1000, null) }
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                }).build()
                if (ended) return MockResponse.Builder().code(401).body("Invalid token").build()
                val joins = (0..3).joinToString(",") { """{"userId":"u1","channelId":"c$it"}""" }
                return when {
                    p == "/api/user/info/u1" || p == "/api/user/info/u9" -> ok("""{"id":"${p.takeLast(2)}","name":"me","ChannelJoin":[$joins]}""")
                    p == "/api/user/info/u2" -> ok("""{"id":"u2","name":"alice"}""")
                    p == "/api/server/config" || p == "/api/message/get-new" -> ok("{}")
                    p == "/api/channel/list" -> ok((0..3).joinToString(",", "[", "]") { """{"id":"c$it","name":"ch$it"}""" })
                    "get-history" in p -> ok("""{"history":[],"atTop":true,"atEnd":true}""")
                    else -> ok("[]")
                }
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        graph.setForeground(true)
    }

    @After fun tearDown() {
        HomeRowProbe.onCompose = null
        graph.ws.stop()
        Drafts.clear(app); graph.outbox.clear()
        server.close()
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun login() { graph.prefs.lastChannelId = null; runBlocking { graph.signIn("me", "pass") } }
    private fun start(size: DpSize? = null, beforeHome: () -> Unit = {}) {
        login(); beforeHome()
        rule.setContent {
            if (size == null) Root(graph, open) else DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) { Root(graph, open) }
        }
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        waitFor("接続") { graph.ws.state.value == WsClient.State.Connected }
        settle()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what にならない: ${(0..3).map { line("c$it") }}" }; step() }
    }
    private fun line(ch: String) = rule.onAllNodesWithTag(TestTags.homeChannelLast(ch), useUnmergedTree = true).fetchSemanticsNodes()
        .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    private fun waitLine(ch: String, text: String) = waitFor("$ch が「$text」") { line(ch) == text }
    private fun draft(ch: String, text: String) { Drafts.set(ch, text); Drafts.persist(app, ch) }
    private fun arrive(ch: String, id: String, text: String) = runBlocking {
        graph.store.handle(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.model.WsFrame.serializer(),
            """{"signal":"message::SendMessage","data":{"id":"$id","channelId":"$ch","userId":"u2","content":"$text","createdAt":"${java.time.Instant.now()}"}}"""))
    }
    private fun stopped(id: String, ch: String, text: String, error: String? = "断られた", user: String = "u1") =
        runBlocking { graph.outbox.add(OutboxItem(id, ch, text, createdAt = System.currentTimeMillis(), error = error, userId = user)) }

    @Test fun draftShowsAndGivesWayToUnread() {
        // アプリを起動し直した代わりに、メモリから外す。端末から読む
        start { draft("c0", "@<u2> さん\nあとで"); Drafts.forgetDraftsInMemory() }
        waitLine("c0", "下書き: @alice さん あとで")
        assertEquals("", line("c1"))
        // 読む未読があれば、最後の発言のほうを出す。ミュート中は読むつもりの無い未読なので、下書きのまま
        rule.runOnIdle { draft("c1", "ミュート中の下書き"); graph.store.mutedChannels.value = setOf("c1") }
        arrive("c0", "m1", "新着"); arrive("c1", "m2", "新着")
        waitLine("c0", "alice: 新着"); waitLine("c1", "下書き: ミュート中の下書き")
        // 時刻は最後の発言のものだと、読み上げで分かる
        val time = rule.onNodeWithTag(TestTags.homeChannelTime("c1"), useUnmergedTree = true).fetchSemanticsNode().config
        assertTrue(time.getOrNull(SemanticsProperties.ContentDescription)!!.single().startsWith("最後の発言 "))
        rule.runOnIdle { graph.store.hasNew.value = emptyMap() }
        waitLine("c0", "下書き: @alice さん あとで")
        rule.runOnIdle { draft("c0", "") }
        waitLine("c0", "alice: 新着")
    }

    @Test fun stoppedComesFirst() {
        start()
        draft("c0", "書きかけ"); stopped("a", "c0", "断られた文"); arrive("c0", "m1", "新着")
        waitLine("c0", "送れませんでした: 断られた文")
        stopped("b", "c0", "古い文", error = Outbox.HELD_OLD)
        waitLine("c0", "まだ送っていません: 古い文")
        stopped("w", "c1", "電波待ち", error = null); stopped("o", "c2", "前の人", user = "u9")
        settle()
        assertEquals("" to "", line("c1") to line("c2"))
        runBlocking { graph.outbox.remove("a"); graph.outbox.remove("b") }
        waitLine("c0", "alice: 新着")
    }

    /** 変わった行だけが組み直される */
    @Test fun onlyTheChangedRowRecomposes() {
        start()
        HomeRowProbe.onCompose = { composed.merge(it, 1, Int::plus) }
        rule.runOnIdle { draft("c1", "下書き 1") }
        waitLine("c1", "下書き: 下書き 1")
        assertEquals(mapOf("c1" to 1), composed.toMap())
        composed.clear()
        stopped("a", "c2", "断られた文")
        waitLine("c2", "送れませんでした: 断られた文")
        assertEquals(setOf("c2"), composed.keys.toSet())
    }

    /** 2 ペインで打っても、打つ手が止まって保存されても、ホームの行は組み直されない。ほかへ移ると下書きが出る */
    @Test fun typingInTwoPanesDoesNotRecomposeHome() {
        start(DpSize(1000.dp, 700.dp))
        rule.onNodeWithTag(TestTags.homeChannel("c0")).performClick()
        waitFor("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        settle()
        HomeRowProbe.onCompose = { composed.merge(it, 1, Int::plus) }
        repeat(5) { rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("あ"); rule.waitForIdle() }
        waitFor("保存") { Drafts.marks.value["c0"] == "あああああ" }
        settle()
        assertEquals(emptyMap<String, Int>(), composed.toMap())
        assertEquals("", line("c0"))
        // 手が止まる前に、ほかのチャンネルへ移る
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("い"); rule.waitForIdle()
        rule.onNodeWithTag(TestTags.homeChannel("c1")).performClick()
        waitLine("c0", "下書き: あああああい")
    }

    private fun saved() = app.getSharedPreferences("drafts", Context.MODE_PRIVATE).all
    private fun openAndType(text: String) {
        rule.onNodeWithTag(TestTags.homeChannel("c0")).performClick()
        waitFor("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        settle()
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(text); rule.waitForIdle()
        assertEquals("まだ端末に書いていない", emptyMap<String, Any?>(), saved())
    }

    /** 手が止まる前 (500ms) に離れても端末に書き、起動し直しても残る */
    @Test fun leavingRightAfterTypingKeepsItOnDevice() {
        start(); openAndType("急いで離れた")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        waitLine("c0", "下書き: 急いで離れた")
        assertEquals(mapOf("c0" to "急いで離れた"), saved())
        // 送信中に離れたときは、端末に残してある送る本文を消さない
        rule.runOnIdle { Drafts.startSend("c0"); Drafts.leave(app, "c0") }
        assertEquals(mapOf("c0" to "急いで離れた"), saved())
    }

    /** 入力欄を開いたままログアウトしても、画面が外れるときに書き戻さない */
    @Test fun signOutWithOpenComposerWritesNothingBack() {
        start(); openAndType("消えるはず")
        runBlocking { graph.signOut() }
        waitFor("ログイン画面") { !exists(TestTags.COMPOSER_INPUT) }
        settle()
        assertEquals(emptyMap<String, Any?>(), saved())
        assertEquals(emptyMap<String, String>(), Drafts.marks.value)
    }

    @Test fun signedOutThenOtherUserSeesNothing() {
        start()
        draft("c0", "前の人の下書き"); stopped("a", "c1", "前の人の発言")
        waitLine("c0", "下書き: 前の人の下書き")
        runBlocking { graph.signOut() }
        waitFor("ログイン画面") { !exists(TestTags.homeChannel("c0")) }
        loginAs = "u9"; login()
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        settle()
        assertEquals("" to "", line("c0") to line("c1"))
    }

    /** ログインの期限切れでは残す (D-186)。同じ人には戻り、別の人には見えない */
    @Test fun expiredThenSameUserSeesIt() = expired("u1", "下書き: 書きかけ", "送れませんでした: 止まった発言")
    @Test fun expiredThenOtherUserSeesNothing() = expired("u9", "", "")

    private fun expired(next: String, c0: String, c1: String) {
        start()
        draft("c0", "書きかけ"); stopped("a", "c1", "止まった発言")
        waitLine("c0", "下書き: 書きかけ")
        graph.ws.stop(); ended = true; graph.ws.start()
        waitFor("ログイン画面") { graph.phase.value == AppPhase.SignedOut && !exists(TestTags.homeChannel("c0")) }
        assertNull(rule.onAllNodesWithTag(TestTags.homeChannelLast("c0"), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull())
        loginAs = next; login()
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        settle()
        waitLine("c0", c0); waitLine("c1", c1)
    }
}
