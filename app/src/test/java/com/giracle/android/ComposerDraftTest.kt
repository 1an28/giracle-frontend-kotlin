package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.channel.Composer
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.data.model.Message
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 入力欄の送信と下書き (#79)。送信の応答を止めておき、その間に次の文を打つ。
 * サーバーは要らない (送信だけに答える偽のサーバーを使う)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ComposerDraftTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    /** 開けるまで、送信への応答を止める */
    private val release = CountDownLatch(1)
    private val channelId = "ch-draft"
    /** 編集の保存で届いた本文 */
    @Volatile private var editBody: String? = null
    /** true なら、送信をサーバーが断る (電波以外の失敗) */
    @Volatile private var sendFails = false
    /** 送信で届いた本文 (届いた順) */
    private val sendBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** 開けるまで、アップロードへの応答を止める (初めは止めない) */
    @Volatile private var uploadGate = CountDownLatch(0)
    /** 届いたアップロードの数 */
    private val uploads = java.util.concurrent.atomic.AtomicInteger()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("message/edit")) {
                    editBody = request.body?.utf8()
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok"}""").build()
                }
                if (request.url.encodedPath.endsWith("message/file/upload")) {
                    uploads.incrementAndGet()
                    uploadGate.await(30, TimeUnit.SECONDS)
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":{"fileId":{"id":"f1"}}}""").build()
                }
                if (!request.url.encodedPath.endsWith("message/send")) return MockResponse.Builder().code(404).build()
                sendBodies += request.body?.utf8().orEmpty()
                release.await(30, TimeUnit.SECONDS)
                if (sendFails) return MockResponse.Builder().code(400).addHeader("Content-Type", "application/json").body("""{"message":"断りました"}""").build()
                val body = """{"message":"ok","data":{"id":"m1","channelId":"$channelId","userId":"u1","content":"一つ目","createdAt":"2026-11-14T00:00:00.000Z"}}"""
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        Drafts.clear(ctx)
    }

    @After fun tearDown() {
        com.giracle.android.ui.PendingShare.content = null
        com.giracle.android.ui.PendingShare.target = null
        release.countDown()
        uploadGate.countDown()
        server.close()
        Drafts.clear(ctx)
    }

    /** 端末に書かれた下書き (メモリを通さずに読む) */
    private fun persistedDraft(): String? = ctx.getSharedPreferences("drafts", Context.MODE_PRIVATE).getString(channelId, null)

    /**
     * 画面の時計を進めながら、別のスレッド (偽のサーバー・アプリの scope) の処理も待つ。
     * `waitUntil` だけでは、送信の開始や下書きの保存 (500ms 待つ) まで進まなかった
     */
    private fun await(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても条件が満たされない" }
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(20)
        }
    }

    @Test fun textTypedWhileSendingSurvivesSuccess() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        var sentId: String? = null
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {}, onSent = { sentId = it })
            }
        }
        val input = rule.onNodeWithTag(TestTags.COMPOSER_INPUT)
        input.performTextInput("一つ目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { server.requestCount > 0 } // 送信が偽のサーバーに届き、応答を待っている

        // 送信中に次の文を打ち、手が止まって下書きが端末に書かれるまで待つ
        input.performTextInput("二つ目")
        await { persistedDraft() == "二つ目" }

        release.countDown()
        await { sentId != null }
        rule.waitForIdle()
        assertEquals("m1", sentId)
        // 送れた後も、送信中に打った文は下書きに残る (以前は送れた時点で消えていた)
        assertEquals("二つ目", Drafts.get(ctx, channelId))
        assertEquals("二つ目", persistedDraft())
    }

    /** 送信中に何も打たなければ、送った本文は下書きに残らない */
    @Test fun sentTextIsNotKeptAsDraft() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        var sentId: String? = null
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {}, onSent = { sentId = it })
            }
        }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("一つ目")
        await { persistedDraft() == "一つ目" } // 送る前に下書きが端末に書かれた状態にする
        release.countDown()
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { sentId != null }
        rule.waitForIdle()
        assertEquals("", Drafts.get(ctx, channelId))
        assertEquals(null, persistedDraft())
    }

    /**
     * 上限は、送るときの長さ (`:code:` を `:<code>` にした後) で比べる (#231、D-118)。
     * 変換前の長さで比べると、送れる表示のままサーバーに上限超えで断られる
     */
    @Test fun maxLengthCountsConvertedShortcodes() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        java.io.File("src/main/assets/emoji.tsv").bufferedReader().useLines { com.giracle.android.data.Emojis.install(it) { true } }
        // 貼り付けたように、カーソルの直前でない `:smile:` (入力欄では変わらず、送るときに変わる)
        val text = "ab :smile: x"
        graph.store.serverConfig.value = com.giracle.android.data.model.ServerConfig(messageMaxLength = text.length)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {})
            }
        }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(text)
        rule.waitForIdle()
        assertEquals(text, inputText())
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsNotEnabled()
        rule.onNodeWithText("${text.length + 1} / ${text.length} 文字").assertExists()
        // 1 文字消すと送れる
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextReplacement("a :smile: x")
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsEnabled()
    }

    /** 入力欄に今出ている本文 */
    private fun inputText(): String =
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private val mine = Message(id = "m-old", channelId = "ch-draft", userId = "u1", content = "古い本文", createdAt = "2026-11-14T00:00:00.000Z")

    /** 編集を取り消すと、入力欄は元の下書きに戻り、下書きの記録も編集の本文で上書きされない (#92) */
    @Test fun cancelingEditRestoresDraft() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        var editing by mutableStateOf<Message?>(null)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = editing, onCancelEdit = { editing = null })
            }
        }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("下書き")
        await { persistedDraft() == "下書き" }

        editing = mine
        await { inputText() == "古い本文" }
        rule.mainClock.advanceTimeBy(1_000) // 編集の間に下書きが書き換わらないことも見る
        rule.waitForIdle()
        assertEquals("下書き", persistedDraft())

        editing = null // 帯の「取り消す」・返信への切り替えと同じ
        await { inputText() == "下書き" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("下書き", Drafts.get(ctx, channelId))
        assertEquals("下書き", persistedDraft())
    }

    /** 編集を保存できたら、入力欄は元の下書きに戻る */
    @Test fun savingEditRestoresDraft() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        var editing by mutableStateOf<Message?>(null)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = editing, onCancelEdit = { editing = null })
            }
        }
        val input = rule.onNodeWithTag(TestTags.COMPOSER_INPUT)
        input.performTextInput("下書き")
        await { persistedDraft() == "下書き" }

        editing = mine
        await { inputText() == "古い本文" }
        input.performTextInput("と追記")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { editing == null }
        await { inputText() == "下書き" }
        assertTrue(editBody.orEmpty(), editBody.orEmpty().contains("古い本文と追記"))
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("下書き", persistedDraft())
    }

    /** 送信が失敗したら、送った本文が入力欄に戻り、送信中に打った文は後ろに残る */
    @Test fun failedSendRestoresTextBeforeTypedText() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        sendFails = true
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {})
            }
        }
        val input = rule.onNodeWithTag(TestTags.COMPOSER_INPUT)
        input.performTextInput("一つ目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { server.requestCount > 0 }
        input.performTextInput("二つ目")
        await { persistedDraft() == "二つ目" }

        release.countDown()
        await { inputText() == "一つ目\n二つ目" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("一つ目\n二つ目", Drafts.get(ctx, channelId))
        assertEquals("一つ目\n二つ目", persistedDraft())
    }

    /**
     * 送信中に編集に入り、その間に送信が失敗しても、編集の欄に送れなかった本文を混ぜない。
     * 送れなかった本文は下書きに戻り、編集を抜けると入力欄に出る (#97)
     */
    @Test fun failedSendWhileEditingDoesNotMixIntoEdit() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        sendFails = true
        var editing by mutableStateOf<Message?>(null)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = editing, onCancelEdit = { editing = null })
            }
        }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("一つ目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { server.requestCount > 0 }

        editing = mine
        await { inputText() == "古い本文" }
        release.countDown()
        await { Drafts.get(ctx, channelId) == "一つ目" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("古い本文", inputText())
        assertEquals("一つ目", persistedDraft())

        editing = null
        await { inputText() == "一つ目" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("一つ目", Drafts.get(ctx, channelId))
        assertEquals("一つ目", persistedDraft())
    }

    /**
     * 送信中にチャンネルを開き直して (入力欄が作り直される) 打った文も、送信が失敗したときに消えない。
     * 送れなかった本文は、見えている入力欄に戻る (#89)
     */
    @Test fun failedSendAfterReopeningChannelKeepsBoth() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        sendFails = true
        var shown by mutableStateOf(channelId)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(shown, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {})
            }
        }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("一つ目")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        await { server.requestCount > 0 }

        shown = "ch-other"
        rule.waitForIdle()
        shown = channelId // 入力欄は下書きから作り直される
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("二つ目")
        await { persistedDraft() == "二つ目" }

        release.countDown()
        await { inputText() == "一つ目\n二つ目" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertEquals("一つ目\n二つ目", Drafts.get(ctx, channelId))
        assertEquals("一つ目\n二つ目", persistedDraft())
    }

    /**
     * 添付つきの送信中にチャンネルを離れ、戻らないまま送信が失敗しても、戻ったときに添付が入力欄に戻る (D-129)。
     * 以前は、失敗の知らせを受ける入力欄が無いと添付が捨てられていた (本文は下書きに戻っていた)
     */
    @Test fun failedSendAttachmentsReturnAfterLeavingChannel() = failedSendReturnsAttachments(leave = true)

    /** 入力欄を開いたまま失敗したときも、添付が戻る (前からの動き。戻し方を D-129 で変えたので見ておく) */
    @Test fun failedSendAttachmentsReturnToOpenInput() = failedSendReturnsAttachments(leave = false)

    private fun failedSendReturnsAttachments(leave: Boolean) {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        sendFails = true
        org.robolectric.Robolectric.setupContentProvider(MemoProvider::class.java, MemoProvider.AUTHORITY)
        org.robolectric.Shadows.shadowOf(ctx.contentResolver).registerInputStream(MemoProvider.URI, "abc".byteInputStream())
        // 他のアプリの「共有」から添付を受ける (ファイルを選ぶのと同じく addUris に入る)
        com.giracle.android.ui.PendingShare.content = com.giracle.android.ui.SharedContent(listOf(MemoProvider.URI), null)
        com.giracle.android.ui.PendingShare.target = channelId
        var shown by mutableStateOf(channelId)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(shown, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {})
            }
        }
        val send = rule.onNodeWithTag(TestTags.COMPOSER_SEND)
        await { runCatching { send.assertIsEnabled() }.isSuccess } // アップロードが済んだ
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("一つ目")
        send.performClick()
        await { sendBodies.isNotEmpty() }
        rule.onNodeWithText(MemoProvider.NAME).assertDoesNotExist() // 送信を始めたので、入力欄からは外れている

        if (leave) {
            shown = "ch-other" // 送信中に別のチャンネルへ移り、戻らないうちに失敗する
            rule.waitForIdle()
        }
        release.countDown()
        await { Drafts.get(ctx, channelId) == "一つ目" }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        if (leave) {
            rule.onNodeWithText(MemoProvider.NAME).assertDoesNotExist() // 別のチャンネルの入力欄には出さない
            shown = channelId
        }
        await { inputText() == "一つ目" }
        rule.onNodeWithText(MemoProvider.NAME).assertExists()

        // 戻った添付で、もう一度送れる (アップロードし直さずに、同じファイルを送る)
        sendFails = false
        send.assertIsEnabled()
        send.performClick()
        await { sendBodies.size == 2 }
        assertTrue(sendBodies[1], sendBodies[1].contains("f1"))
    }

    /** 共有から [channelId] の入力欄に添付を 1 つ入れて、入力欄を出す ([shown] を変えるとチャンネルを移る) */
    private fun showComposerWithSharedFile(shown: () -> String) {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        org.robolectric.Robolectric.setupContentProvider(MemoProvider::class.java, MemoProvider.AUTHORITY)
        org.robolectric.Shadows.shadowOf(ctx.contentResolver).registerInputStream(MemoProvider.URI, "abc".byteInputStream())
        com.giracle.android.ui.PendingShare.content = com.giracle.android.ui.SharedContent(listOf(MemoProvider.URI), null)
        com.giracle.android.ui.PendingShare.target = channelId
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(shown(), replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {})
            }
        }
    }

    /**
     * 送る前に選んだ添付は、チャンネルを離れて戻っても入力欄に残る (#253、D-130)。
     * 以前は入力欄 (画面) が持っていたので、離れると消えていた (本文は下書きに残っていた)
     */
    @Test fun attachmentSurvivesLeavingChannel() {
        var shown by mutableStateOf(channelId)
        showComposerWithSharedFile { shown }
        val send = rule.onNodeWithTag(TestTags.COMPOSER_SEND)
        await { uploads.get() == 1 }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("一つ目")
        await { runCatching { send.assertIsEnabled() }.isSuccess } // アップロードが済んだ

        shown = "ch-other"
        rule.waitForIdle()
        rule.onNodeWithText(MemoProvider.NAME).assertDoesNotExist() // 別のチャンネルの入力欄には出さない
        shown = channelId
        rule.waitForIdle()
        rule.onNodeWithText(MemoProvider.NAME).assertExists()

        // 戻った添付で送れる (アップロードし直さない)
        release.countDown()
        send.assertIsEnabled()
        send.performClick()
        await { sendBodies.size == 1 }
        assertTrue(sendBodies[0], sendBodies[0].contains("f1"))
        assertEquals(1, uploads.get())
    }

    /**
     * アップロードの途中でチャンネルを離れても、アップロードは続き、戻ったら済んだ添付として出る (D-130)。
     * 同じファイルをもう一度送り直さない
     */
    @Test fun uploadContinuesAfterLeavingChannel() {
        uploadGate = CountDownLatch(1)
        var shown by mutableStateOf(channelId)
        showComposerWithSharedFile { shown }
        await { uploads.get() == 1 } // アップロードがサーバーに届き、応答を待っている

        shown = "ch-other"
        rule.waitForIdle()
        uploadGate.countDown() // 離れている間に、アップロードが済む
        await { Drafts.attachmentsOf(channelId).singleOrNull()?.fileId == "f1" }
        shown = channelId
        rule.waitForIdle()
        rule.onNodeWithText(MemoProvider.NAME).assertExists()
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).assertIsEnabled()
        assertEquals(1, uploads.get())
    }

    /** 外した添付は、離れて戻っても出ない */
    @Test fun removedAttachmentStaysRemoved() {
        var shown by mutableStateOf(channelId)
        showComposerWithSharedFile { shown }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("外す").performClick()
        rule.waitForIdle()
        shown = "ch-other"
        rule.waitForIdle()
        shown = channelId
        rule.waitForIdle()
        rule.onNodeWithText(MemoProvider.NAME).assertDoesNotExist()
    }

    /**
     * 送る前の添付と戻した添付は、ログアウトで捨て、続いているアップロードも止める
     * (前のアカウントのファイルを次のアカウントで送らないため。D-129、D-130)
     */
    @Test fun attachmentsAreDroppedOnClear() {
        val a = com.giracle.android.ui.channel.Attachment(MemoProvider.URI, MemoProvider.NAME, 3).apply { fileId = "f1" }
        Drafts.failSend(ctx, channelId, "一つ目", listOf(a))
        val uploading = com.giracle.android.ui.channel.Attachment(MemoProvider.URI, MemoProvider.NAME, 3).apply { job = kotlinx.coroutines.Job() }
        Drafts.attachmentsOf("ch-other") += uploading
        assertEquals(listOf(a), Drafts.attachmentsOf(channelId).toList())
        Drafts.clear(ctx)
        assertEquals(emptyList<Any>(), Drafts.attachmentsOf(channelId).toList())
        assertEquals(emptyList<Any>(), Drafts.attachmentsOf("ch-other").toList())
        assertTrue(uploading.job!!.isCancelled)
    }

    /**
     * 返信を選んだ合図 (focusSignal が増える) で入力欄にフォーカスが移る (D-119)。
     * 最初の値では移らない (入力欄を作り直したときに、前の頼みで開かない)
     */
    @Test fun focusSignalMovesFocusToInput() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        var signal by mutableStateOf(3)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                Composer(channelId, replyTo = null, onCancelReply = {}, editing = null, onCancelEdit = {}, focusSignal = signal)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).assertIsNotFocused()
        signal = 4
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).assertIsFocused()
    }
}

/** 添付に使う、名前と大きさだけを答える偽のファイル (中身は registerInputStream で渡す) */
class MemoProvider : android.content.ContentProvider() {
    companion object {
        const val AUTHORITY = "com.giracle.android.test.memo"
        const val NAME = "memo.txt"
        val URI: android.net.Uri = android.net.Uri.parse("content://$AUTHORITY/memo.txt")
    }
    override fun onCreate() = true
    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor {
        val cols = projection ?: arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        return android.database.MatrixCursor(cols).apply {
            addRow(cols.map<String, Any> { if (it == android.provider.OpenableColumns.SIZE) 3L else NAME }.toTypedArray())
        }
    }
    override fun getType(uri: android.net.Uri) = "text/plain"
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
