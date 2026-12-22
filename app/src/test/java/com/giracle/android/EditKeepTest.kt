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
 * 送信済みメッセージの編集で、打ち直した本文が消えないこと (D-153)。
 * チャンネルの画面を、偽のサーバー (履歴と編集だけに答える) で開き、長押しのメニューから編集に入る。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class EditKeepTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    /** 開けるまで、編集の保存への応答を止める (初めは止めない) */
    @Volatile private var editGate = CountDownLatch(0)
    /** true なら、編集の保存をサーバーが断る */
    @Volatile private var editFails = false
    /** 編集の保存で届いた中身 (届いた順) */
    private val edits = CopyOnWriteArrayList<String>()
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
                        json("""{"message":"ok","data":{"history":[${message("b", "本文B", 2)},${message("a", "本文A", 1)}],"atTop":true,"atEnd":true}}""")
                    path.contains("get-history/") -> json("""{"message":"ok","data":{"history":[],"atTop":true,"atEnd":true}}""")
                    path.endsWith("message/edit") -> {
                        edits += request.body?.utf8().orEmpty()
                        editGate.await(30, TimeUnit.SECONDS)
                        if (editFails) json("断りました", 400) else json("""{"message":"ok"}""")
                    }
                    path.endsWith("message/send") -> { sends += request.body?.utf8().orEmpty(); json("{}", 400) }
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
        com.giracle.android.ui.PendingShare.content = null
        com.giracle.android.ui.PendingShare.target = null
        editGate.countDown()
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
        await("一覧が出る") { rule.onAllNodesWithTag(TestTags.message("a")).fetchSemanticsNodes().isNotEmpty() }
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

    /** 編集中にほかの画面 (設定・ホームなど) へ移って戻っても、打ち直した本文が残る */
    @Test fun editedTextSurvivesLeavingChannel() {
        show()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        step()
        leaveAndReturn()
        assertEquals("打ち直した本文", inputText())
        assertTrue(editing())
        // 戻った後も、新しい発言ではなく編集として保存される
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("保存が届く") { edits.size == 1 }
        await("編集を抜ける") { !editing() }
        assertTrue(edits[0], edits[0].contains("\"a\"") && edits[0].contains("打ち直した本文"))
        assertEquals(0, sends.size)
        assertEquals("", inputText())
    }

    /** 保存を押してすぐ離れ、保存に失敗しても、戻ると打ち直した本文が残っている */
    @Test fun editedTextSurvivesFailedSaveAfterLeaving() {
        editFails = true
        editGate = CountDownLatch(1)
        show()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("保存が届く") { edits.size == 1 }
        shown = null
        rule.waitForIdle()
        editGate.countDown()
        settle()
        shown = "ch"
        settle()
        assertEquals("打ち直した本文", inputText())
        assertTrue(editing())
    }

    /** A の保存の応答を待つ間に B の編集を始めても、A の応答で B の編集が閉じない */
    @Test fun savingOneEditKeepsAnotherOpen() {
        editGate = CountDownLatch(1)
        show()
        startEdit("a")
        input.performTextReplacement("A を直した")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("保存が届く") { edits.size == 1 }
        openMenu("b")
        rule.onNodeWithText("編集").performClick()
        await("B の本文が出る") { inputText() == "本文B" }
        input.performTextReplacement("B を直した")
        step()
        editGate.countDown()
        settle()
        assertEquals("B を直した", inputText())
        assertTrue(editing())
    }

    /** 保存を押した後、応答までに続けて打った文字が消えない */
    @Test fun textTypedWhileSavingSurvives() {
        editGate = CountDownLatch(1)
        show()
        startEdit("a")
        input.performTextReplacement("一度目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("保存が届く") { edits.size == 1 }
        input.performTextInput("と続き")
        step()
        editGate.countDown()
        settle()
        assertEquals("一度目と続き", inputText())
        assertTrue(editing())
        // 続きも保存できる
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("続きの保存が届く") { edits.size == 2 }
        assertTrue(edits[1], edits[1].contains("一度目と続き"))
        await("編集を抜ける") { !editing() }
    }

    /** アプリが終わった後に開き直しても、打ち直した本文から続けられる。下書きは別に残る */
    @Test fun editedTextSurvivesProcessDeath() {
        show()
        input.performTextInput("下書き")
        settle()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        settle() // 端末への保存 (500ms)
        shown = null
        rule.waitForIdle()
        Drafts.forgetEditsInMemory()
        shown = "ch"
        settle()
        assertEquals("打ち直した本文", inputText())
        assertTrue(editing())
        rule.onNodeWithContentDescription("取り消す").performClick()
        await("下書きに戻る") { inputText() == "下書き" }
        // 取り消したものは、開き直しても戻らない
        shown = null
        rule.waitForIdle()
        Drafts.forgetEditsInMemory()
        shown = "ch"
        settle()
        assertEquals("下書き", inputText())
        assertFalse(editing())
    }

    /** ほかのメッセージの編集・返信に切り替えても、同じメッセージの編集をもう一度選べば続きから。返信の入力欄には混ざらない */
    @Test fun switchingAwayKeepsEachEdit() {
        show()
        startEdit("a")
        input.performTextReplacement("A を直した")
        openMenu("b")
        rule.onNodeWithText("編集").performClick()
        await("B の本文が出る") { inputText() == "本文B" }
        input.performTextReplacement("B を直した")
        openMenu("a")
        rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_REPLY).performClick()
        await("編集を抜ける") { !editing() }
        settle()
        assertEquals("", inputText())
        assertEquals("", Drafts.get(ctx, "ch"))
        startEdit("a")
        await("A の続きが出る") { inputText() == "A を直した" }
        openMenu("b")
        rule.onNodeWithText("編集").performClick()
        await("B の続きが出る") { inputText() == "B を直した" }
    }

    /** 直していない編集・空にしただけの編集は、離れて戻ったときに編集中のままにしない (新しい発言のつもりで打つと、上書きしてしまう) */
    @Test fun untouchedEditIsClosedOnLeaving() {
        show()
        startEdit("a")
        leaveAndReturn()
        assertFalse(editing())
        assertEquals("", inputText())
        startEdit("a")
        input.performTextReplacement("")
        step()
        leaveAndReturn()
        assertFalse(editing())
        startEdit("a")
        await("元の本文から始まる") { inputText() == "本文A" }
    }

    /** ログアウトで、編集の途中もメモリと端末の両方から消える。その後に画面が閉じても書き戻さない (#74) */
    @Test fun logoutDropsEdits() {
        show()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        settle()
        assertTrue(ctx.getSharedPreferences("draft_edits", Context.MODE_PRIVATE).all.isNotEmpty())
        Drafts.clear(ctx) // ログアウト。画面はこの後に閉じる
        input.performTextInput("続き")
        settle()
        shown = null
        settle()
        assertTrue(ctx.getSharedPreferences("draft_edits", Context.MODE_PRIVATE).all.isEmpty())
        shown = "ch"
        settle()
        assertEquals("", inputText())
        assertFalse(editing())
    }

    private fun ws(signal: String, data: String) = runBlocking {
        graph.store.handle(WsFrame(signal, AppJson.parseToJsonElement(data)))
    }

    /** 編集の途中で元のメッセージが消された・ほかで変わったら、帯で知らせる。打ち直した本文は触らない */
    @Test fun bannerTellsWhenTargetChangedOrDeleted() {
        show()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        rule.onNodeWithText("メッセージを編集中").assertIsDisplayed()
        ws("message::UpdateMessage", """{"id":"a","channelId":"ch","content":"ほかで直した","createdAt":"2026-12-22T00:00:01.000Z","userId":"u1"}""")
        settle()
        rule.onNodeWithText("編集中 (元の本文は、ほかで変更されています)").assertIsDisplayed()
        assertEquals("打ち直した本文", inputText())
        ws("message::MessageDeleted", """{"messageId":"a","channelId":"ch"}""")
        settle()
        rule.onNodeWithText("編集中のメッセージは削除されました").assertIsDisplayed()
        assertEquals("打ち直した本文", inputText())
    }

    /** 自分の保存の知らせが応答より先に届いても、「ほかで変更された」とは出さない */
    @Test fun ownSaveIsNotShownAsChangedElsewhere() {
        editGate = CountDownLatch(1)
        show()
        startEdit("a")
        input.performTextReplacement("一度目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await("保存が届く") { edits.size == 1 }
        ws("message::UpdateMessage", """{"id":"a","channelId":"ch","content":"一度目","createdAt":"2026-12-22T00:00:01.000Z","userId":"u1"}""")
        settle()
        rule.onNodeWithText("メッセージを編集中").assertIsDisplayed()
    }

    /** 編集の途中が残っているチャンネルに、ほかのアプリから共有しても、共有したものは下書きに入り、編集の本文には混ざらない */
    @Test fun sharedTextGoesToDraftNotEdit() {
        show()
        startEdit("a")
        input.performTextReplacement("打ち直した本文")
        step()
        shown = null
        rule.waitForIdle()
        com.giracle.android.ui.PendingShare.content = com.giracle.android.ui.SharedContent(emptyList(), "共有した文")
        com.giracle.android.ui.PendingShare.target = "ch"
        shown = "ch"
        settle()
        assertEquals("共有した文", inputText())
        assertFalse(editing())
        startEdit("a")
        await("続きが出る") { inputText() == "打ち直した本文" }
    }

    /** 送る前の添付があっても、本文を空にした編集は保存できない (サーバーが断る。#296)。編集を抜ければ添付だけで送れる */
    @Test fun emptyEditCannotBeSavedWithPendingAttachment() {
        Drafts.attachmentsOf("ch") += Attachment(android.net.Uri.parse("content://test/a"), "a.png", 3).apply { fileId = "f1" }
        show()
        startEdit("a")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsEnabled()
        input.performTextReplacement(" ")
        step()
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsNotEnabled()
        rule.onNodeWithContentDescription("取り消す").performClick()
        await("編集を抜ける") { !editing() }
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsEnabled()
        assertEquals(0, edits.size)
    }
}
