package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.Attachment
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.model.WsFrame
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 書きかけの返信の返信先が、本文と一緒に残ること (D-187)。
 * チャンネルの画面を、偽のサーバー (履歴・1 件の取得・送信に答える) で開き、長押しのメニューから返信を選ぶ。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ReplyKeepTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    /** 1 件の取得への応答。null なら接続を切る */
    @Volatile private var single: Pair<Int, String>? = 404 to "{}"
    /** 履歴から a を外す (読み込んだ範囲の外にある代わり) */
    @Volatile private var historyWithoutA = false
    /** 送信への応答のコード */
    @Volatile private var sendCode = 200
    /** 開けるまで、送信への応答を止める (初めは止めない) */
    @Volatile private var sendGate = CountDownLatch(0)
    /** 新しい発言の送信で届いた中身 */
    private val sends = CopyOnWriteArrayList<String>()

    /** 見せている画面 (null は、チャンネルを離れて別の画面にいる) */
    private var shown by mutableStateOf<String?>("ch")

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun message(id: String, content: String, sec: Int) =
        """{"id":"$id","channelId":"ch","userId":"u1","content":"$content","createdAt":"2026-12-22T00:00:0$sec.000Z"}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path.endsWith("get-history/ch") ->
                        json("""{"message":"ok","data":{"history":[${listOfNotNull(message("b", "本文B", 2), message("a", "本文A", 1).takeIf { !historyWithoutA }).joinToString(",")}],"atTop":true,"atEnd":true}}""")
                    path.contains("get-history/") -> json("""{"message":"ok","data":{"history":[],"atTop":true,"atEnd":true}}""")
                    path.endsWith("message/edit") -> json("""{"message":"ok"}""")
                    path.endsWith("message/a") -> single?.let { json(it.second, it.first) } ?: MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    path.endsWith("message/send") -> { sends += request.body?.utf8().orEmpty(); sendGate.await(30, TimeUnit.SECONDS); json("""{"message":"ok","data":${message("s${sends.size}", "送った", 9)}}""", sendCode) }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = "u1", name = "me", channelJoin = listOf(ChannelRef("ch"), ChannelRef("other")))
        graph.store.channels.value = listOf(Channel("ch", "一つ目"), Channel("other", "二つ目"))
    }

    @After fun tearDown() {
        sendGate.countDown()
        com.giracle.android.ui.PendingShare.content = null
        com.giracle.android.ui.PendingShare.target = null
        server.close()
        Drafts.clear(ctx)
    }

    /** 画面の時計を進めながら、別のスレッド (偽のサーバー・アプリの scope) の処理も待つ (ComposerDraftTest と同じ) */
    private fun await(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても: $what。入力欄=「${runCatching { inputText() }.getOrNull()}」" }
            step()
        }
    }

    private fun step(ms: Long = 100) {
        rule.mainClock.advanceTimeBy(ms)
        rule.waitForIdle()
        Thread.sleep(20)
    }

    /** 応答の後始末や下書きの保存 (500ms) が済むまで進める */
    private fun settle() = repeat(15) { step() }

    private fun inputText(): String =
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private val input get() = rule.onNodeWithTag(TestTags.COMPOSER_INPUT)

    private fun show() {
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) {
                shown?.let { ch -> key(ch) { ChannelScreen(ch, null) } }
            }
        }
        await("一覧が出る") { rule.onAllNodesWithTag(TestTags.message("b")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openMenu(id: String) {
        rule.onNodeWithTag(TestTags.message(id)).performTouchInput { longClick(center) }
        await("メニューが出る") { rule.onAllNodesWithTag(TestTags.MESSAGE_ACTIONS).fetchSemanticsNodes().isNotEmpty() }
    }

    /** 長押しのメニューから編集に入る */
    private fun startEdit(id: String) {
        openMenu(id)
        rule.onNodeWithText("編集").performClick()
        await("編集に入る") { editing() }
        await("メニューが閉じる") { rule.onAllNodesWithTag(TestTags.MESSAGE_ACTIONS).fetchSemanticsNodes().isEmpty() }
    }

    private fun editing() = runCatching { rule.onNodeWithContentDescription("保存").fetchSemanticsNode() }.isSuccess

    private fun leaveAndReturn() {
        shown = null
        rule.waitForIdle()
        shown = "ch"
        rule.waitForIdle()
        settle()
    }

    private fun banner() = rule.onAllNodesWithTag(TestTags.COMPOSER_REPLY).fetchSemanticsNodes().isNotEmpty()

    private fun startReply(id: String) {
        openMenu(id)
        rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_REPLY).performClick()
        await("返信に入る") { banner() }
        await("メニューが閉じる") { rule.onAllNodesWithTag(TestTags.MESSAGE_ACTIONS).fetchSemanticsNodes().isEmpty() }
    }

    private fun press() = rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()

    /** アプリが終わって、開き直したのと同じにする (メモリの記録だけを外す) */
    private fun restartApp() {
        settle() // 端末への保存 (500ms)
        shown = null
        rule.waitForIdle()
        Drafts.forgetDraftsInMemory(); Drafts.forgetEditsInMemory()
        shown = "ch"
        settle()
    }

    private fun assertSentAsReply() {
        press()
        await("送信が届く") { sends.isNotEmpty() }
        assertTrue(sends[0], sends[0].contains("\"replyingMessageId\":\"a\"") && sends[0].contains("それで"))
    }

    /** 別の画面を見て戻っても返信のまま送れ、送った後は残らない */
    @Test fun replySurvivesLeavingAndIsGoneAfterSending() {
        show()
        startReply("a")
        input.performTextInput("それで")
        leaveAndReturn()
        assertEquals("それで", inputText())
        assertTrue(banner())
        assertSentAsReply()
        settle()
        assertFalse(banner())
        assertTrue(ctx.getSharedPreferences("draft_replies", Context.MODE_PRIVATE).all.isEmpty())
    }

    /** 送信の応答を待つ間に次の文を打ち、そこでアプリが終わっても、次の文に前の返信先は付かない */
    @Test fun nextTextDoesNotInheritReply() {
        sendGate = CountDownLatch(1)
        show()
        startReply("a")
        input.performTextInput("それで")
        assertSentAsReply()
        input.performTextInput("次の話")
        restartApp()
        assertEquals("次の話", inputText())
        assertFalse(banner())
    }

    /** アプリが終わっても残る。ほかのチャンネルには出ない */
    @Test fun replySurvivesProcessDeathPerChannel() {
        show()
        startReply("a")
        input.performTextInput("それで")
        restartApp()
        assertTrue(banner())
        shown = "other"; settle()
        assertFalse(banner())
        shown = "ch"; settle()
        assertSentAsReply()
    }

    /** 本文を打つ前に離れても、戻れば残る。アプリが終わった後は、帯だけでは残さない。× で外したものは戻らない */
    @Test fun replyWithoutText() {
        show()
        startReply("a")
        leaveAndReturn()
        assertTrue(banner())
        restartApp()
        assertFalse(banner())
        input.performTextInput("別の話"); restartApp()
        assertFalse("後から打った本文に、前の返信先が付いた", banner())
        startReply("a")
        rule.onNodeWithContentDescription("取り消す").performClick()
        restartApp()
        assertFalse(banner())
        assertEquals("別の話", inputText())
    }

    /** 返信を書いている途中で編集に入ると、帯は隠れ、編集を抜けると本文と一緒に戻る */
    @Test fun replyComesBackAfterEditing() {
        show()
        startReply("a")
        input.performTextInput("それで")
        startEdit("b")
        assertFalse(banner())
        input.performTextReplacement("B を直した")
        restartApp()
        assertTrue(editing())
        assertFalse(banner())
        press()
        await("編集を抜ける") { !editing() }
        settle()
        assertEquals("それで", inputText())
        assertTrue(banner())
    }

    /** 送信を断られたら、本文と一緒に返信先も戻る。離れていても */
    @Test fun refusedSendRestoresReply() {
        sendCode = 500
        show()
        startReply("a")
        input.performTextInput("それで")
        press()
        shown = null
        await("送信が届く") { sends.isNotEmpty() }
        settle()
        shown = "ch"; settle()
        assertEquals("それで", inputText())
        assertTrue(banner())
    }

    /** 見ている間に返信先が消されたら外れ、本文は残る */
    @Test fun deletedTargetIsRemoved() {
        show()
        startReply("a")
        input.performTextInput("それで")
        runBlocking { graph.store.handle(WsFrame("message::MessageDeleted", AppJson.parseToJsonElement("""{"messageId":"a","channelId":"ch"}"""))) }
        await("帯が消える") { !banner() }
        assertEquals("それで", inputText())
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("返信ではなくなりました"))
    }

    /** 読み込んだ範囲に無い返信先は、あれば残し、つながらなければ残し、消されていれば外す */
    @Test fun targetOutsideHistoryIsChecked() {
        show()
        startReply("a")
        input.performTextInput("それで")
        settle()
        historyWithoutA = true
        fun reopen() { rule.runOnIdle { (graph.store.history("ch") as kotlinx.coroutines.flow.MutableStateFlow).value = com.giracle.android.data.HistoryState() }; restartApp() }
        single = null
        reopen(); assertTrue("つながらない", banner())
        single = 200 to """{"message":"ok","data":${message("a", "直した本文A", 1)}}"""
        reopen(); assertTrue(banner())
        rule.onNodeWithText("直した本文A", substring = true).assertIsDisplayed()
        single = 404 to "{}"
        reopen()
        await("帯が消える") { !banner() }
        assertEquals("それで", inputText())
    }

    /** ログアウトで、メモリと端末の両方から消え、その後に画面が閉じても書き戻さない (#74) */
    @Test fun logoutDropsReply() {
        show()
        startReply("a")
        input.performTextInput("それで")
        settle()
        val saved = ctx.getSharedPreferences("draft_replies", Context.MODE_PRIVATE)
        assertTrue(saved.all.isNotEmpty())
        Drafts.clear(ctx)
        startReply("b")
        settle()
        shown = null
        settle()
        assertTrue(saved.all.isEmpty())
        shown = "ch"; settle()
        assertFalse(banner())
    }
}
