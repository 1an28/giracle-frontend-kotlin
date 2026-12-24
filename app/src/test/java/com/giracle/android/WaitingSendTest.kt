package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Outbox
import com.giracle.android.data.model.Message
import com.giracle.android.ui.PendingShare
import com.giracle.android.ui.SharedContent
import com.giracle.android.ui.channel.Composer
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.SignOutButton
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 添付のアップロードが済む前に送信を押したとき、本文・添付・返信先を失わず、二重に送らない (D-173) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class WaitingSendTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph: AppGraph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private val channelId = "ch-wait"
    private val replyTarget = Message(id = "r1", channelId = channelId, userId = "u2", content = "返信先の本文", createdAt = "2026-12-24T00:00:00.000Z")

    /** 開けるまで、アップロードへの応答を止める */
    @Volatile private var uploadGate = CountDownLatch(1)
    private val uploads = AtomicInteger()
    /** 残りの回数だけ、アップロードの接続を切る */
    private val uploadDrops = AtomicInteger()
    /** この名前のファイルのアップロードを断る */
    @Volatile private var rejectedFile: String? = null
    /** 断る応答だけは、[uploadGate] を待たずに返す */
    @Volatile private var rejectAtOnce = false
    private val sendBodies = CopyOnWriteArrayList<String>()
    /** サーバーが受け取って発言にした数。本物と同じく、発言に付いたファイルをもう一度使う送信は断る */
    private val accepted = AtomicInteger()
    /** 残りの回数だけ、受け取った後で応答を返さずに切る */
    private val lostResponses = AtomicInteger()
    @Volatile private var sendCode = 200
    @Volatile private var history = "[]"
    /** 履歴の問い合わせに応えずに切る */
    @Volatile private var historyDown = false
    /** 応答を失わせたら、その後の [historyDown] も立てる (電波がそのまま切れた代わり) */
    @Volatile private var staysDown = false

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = request.body?.utf8().orEmpty()
                return when {
                    path.endsWith("message/file/upload") -> {
                        uploads.incrementAndGet()
                        if (uploadDrops.getAndUpdate { maxOf(0, it - 1) } > 0) return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                        assertTrue(body, body.contains(channelId))
                        val name = NAMES.first { body.contains(it) }
                        if (!(rejectAtOnce && name == rejectedFile)) uploadGate.await(30, TimeUnit.SECONDS)
                        if (name == rejectedFile) return json(413, "大きすぎます")
                        json(200, """{"message":"ok","data":{"fileId":{"id":"id-$name"}}}""")
                    }
                    path.endsWith("message/send") -> {
                        sendBodies += body
                        val files = NAMES.filter { body.contains("id-$it") }.joinToString(",") { """{"id":"id-$it","actualFileName":"$it","savedFileName":"$it","type":"text/plain"}""" }
                        val m = """{"id":"m${sendBodies.size}","channelId":"$channelId","userId":"me","replyingMessageId":${if (body.contains("\"r1\"")) "\"r1\"" else "null"},"content":"x","createdAt":"2026-12-24T00:00:00.000Z","MessageFileAttached":[$files]}"""
                        val reused = files.isNotEmpty() && history.contains(files)
                        if (sendCode == 200 && !reused) { accepted.incrementAndGet(); if (files.isNotEmpty()) history = "[$m]" }
                        when {
                            sendCode != 200 -> json(sendCode, "断りました")
                            lostResponses.getAndUpdate { maxOf(0, it - 1) } > 0 -> { historyDown = staysDown; MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
                            reused -> json(400, "File already attached")
                            else -> json(200, """{"message":"ok","data":$m}""")
                        }
                    }
                    path.contains("channel/get-history") -> if (historyDown) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else json(200, """{"message":"ok","data":{"history":$history,"atTop":true,"atEnd":true}}""")
                    path.endsWith("message/r1") -> json(200, """{"message":"ok","data":{"id":"r1","channelId":"$channelId","userId":"u2","content":"返信先の本文","createdAt":"2026-12-24T00:00:00.000Z"}}""")
                    else -> json(404, "{}")
                }
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.waitingSends.clear()
        graph.outbox.clear()
        graph.waitingSends.retryDelayMs = 50
        graph.setServer(server.url("/").toString(), true)
        Robolectric.setupContentProvider(NamedProvider::class.java, NamedProvider.AUTHORITY)
    }

    @After fun tearDown() {
        PendingShare.content = null
        PendingShare.target = null
        uploadGate.countDown()
        graph.waitingSends.clear()
        graph.outbox.clear()
        graph.waitingSends.retryDelayMs = 5_000
        graph.prefs.userId = null
        server.close()
        Drafts.clear(ctx)
    }

    private fun await(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても条件が満たされない" }
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(20)
        }
    }

    /** 起きないことを確かめる前に、しばらく進める */
    private fun settle() = repeat(20) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(20) }

    private var shown by mutableStateOf(channelId)
    private var reply: Message?
        get() = Drafts.replyOf(ctx, channelId).target
        set(m) = Drafts.replyOf(ctx, channelId).set(m)

    private fun show(g: AppGraph = graph, vararg names: String) {
        val uris = names.map { NamedProvider.uri(it) }
        for (u in uris) Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(u) { "abc".byteInputStream() }
        if (uris.isNotEmpty()) {
            PendingShare.content = SharedContent(uris, null)
            PendingShare.target = channelId
        }
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides g, LocalStore provides g.store) {
                Composer(shown)
            }
        }
        rule.waitForIdle()
    }

    private val send get() = rule.onNodeWithTag(TestTags.COMPOSER_SEND)
    private val input get() = rule.onNodeWithTag(TestTags.COMPOSER_INPUT)
    private fun inputText() = input.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun item(g: AppGraph = graph) = g.outbox.items.value.singleOrNull()

    /** 添付を付けて本文を打ち、アップロードが済む前に送信を押す */
    private fun pressWhileUploading(vararg names: String = arrayOf("a.txt")) {
        reply = replyTarget
        show(graph, *names)
        input.performTextInput("一つ目")
        send.assertIsEnabled()
        send.performClick()
        rule.waitForIdle()
        assertEquals("", inputText())
        assertEquals(null, reply)
        for (n in names) rule.onNodeWithText(n).assertDoesNotExist()
    }

    private fun assertSentOnce(vararg names: String = arrayOf("a.txt")) {
        settle()
        assertEquals(1, sendBodies.size)
        val b = sendBodies[0]
        assertTrue(b, b.contains("一つ目") && b.contains("\"$channelId\"") && b.contains("\"r1\"") && names.all { b.contains("id-$it") })
    }

    @Test fun sendsAfterUploadAndKeepsTextTypedMeanwhile() {
        pressWhileUploading("a.txt", "b.txt")
        input.performTextInput("二つ目")
        settle()
        assertEquals(0, sendBodies.size) // 添付が抜けたまま送らない
        rule.onNodeWithText("一つ目").assertExists()
        uploadGate.countDown()
        await { item() == null }
        assertSentOnce("a.txt", "b.txt")
        assertEquals("二つ目", inputText())
        assertEquals("二つ目", Drafts.get(ctx, channelId))
        assertTrue(graph.waitingSends.held.isEmpty())
    }

    @Test fun sendsToOriginalChannelAfterLeaving() {
        pressWhileUploading()
        shown = "ch-other"
        rule.waitForIdle()
        rule.onNodeWithText("一つ目").assertDoesNotExist()
        uploadGate.countDown()
        await { sendBodies.isNotEmpty() }
        assertSentOnce()
    }

    /** 待っている間に打った次の発言は、待たずに先に届く */
    @Test fun nextMessageDoesNotWait() {
        pressWhileUploading()
        input.performTextInput("二つ目")
        send.performClick()
        await { sendBodies.size == 1 }
        assertTrue(sendBodies[0], sendBodies[0].contains("二つ目") && !sendBodies[0].contains("id-a.txt"))
        uploadGate.countDown()
        await { sendBodies.size == 2 }
        assertTrue(sendBodies[1], sendBodies[1].contains("一つ目") && sendBodies[1].contains("id-a.txt"))
    }

    @Test fun retriesAfterNetworkFailure() {
        uploadDrops.set(3)
        pressWhileUploading()
        uploadGate.countDown()
        await { sendBodies.isNotEmpty() }
        assertTrue("uploads=${uploads.get()}", uploads.get() >= 4)
        assertSentOnce()
    }

    /** 1 つだけ断られたら、何も送らず、入力欄に戻せば本文・両方の添付・返信先が戻る。後から打った文も残る */
    @Test fun oneFailedUploadKeepsEverything() {
        rejectedFile = "b.txt"
        pressWhileUploading("a.txt", "b.txt")
        uploadGate.countDown()
        input.performTextInput("二つ目")
        await { item()?.error != null }
        settle()
        assertEquals(0, sendBodies.size)
        rule.onNodeWithText("b.txt", substring = true).assertExists() // どれが失敗したか
        rule.onNodeWithText("入力欄に戻す").performClick()
        await { inputText() == "一つ目\n二つ目" }
        rule.onNodeWithText("a.txt").assertExists()
        rule.onNodeWithText("b.txt").assertExists()
        assertEquals("r1", reply?.id)
        assertEquals(null, item())
    }

    @Test fun takingBackWhileUploadingDoesNotSend() {
        pressWhileUploading()
        rule.onNodeWithText("入力欄に戻す").performClick()
        await { inputText() == "一つ目" }
        assertEquals("r1", reply?.id)
        uploadGate.countDown()
        settle()
        assertEquals(0, sendBodies.size)
        send.performClick() // 戻した添付でそのまま送れる
        await { sendBodies.size == 1 }
        assertSentOnce()
        assertEquals(1, uploads.get())
    }

    /** サーバーは受け取ったが応答が届かなかった。その場で履歴を見て届いていたと気づき、送り直さない (D-176) */
    @Test fun noticesDeliveredMessageRightAwayWhenResponseIsLost() {
        graph.prefs.userId = "me"
        lostResponses.set(1)
        pressWhileUploading()
        uploadGate.countDown()
        await { sendBodies.isNotEmpty() && graph.waitingSends.held.isEmpty() && item() == null }
        settle()
        assertEquals(1, sendBodies.size)
        assertEquals(1, accepted.get())
    }

    /** 応答が届かず、その後は履歴も取れなかった。送信待ちに残し、送り直すときに、履歴の添付の ID で気づいて二重に送らない */
    @Test fun doesNotSendTwiceWhenResponseIsLost() {
        graph.prefs.userId = "me"
        lostResponses.set(Int.MAX_VALUE)
        staysDown = true
        pressWhileUploading()
        uploadGate.countDown()
        await { sendBodies.isNotEmpty() && graph.waitingSends.held.isEmpty() }
        assertEquals(0, item()?.uploading) // 届いたか確かめられないので、送信待ちに残っている
        lostResponses.set(0)
        staysDown = false
        historyDown = false
        val before = sendBodies.size
        graph.scope.launch { graph.flushOutboxItem(item()!!.localId) }
        await { item() == null }
        settle()
        assertEquals(before, sendBodies.size)
        assertEquals(1, accepted.get())
    }

    /** 応答を失い、すぐ送り直した分がサーバーに断られても (添付済みのファイル)、届いているので「送れませんでした」にしない */
    @Test fun refusedResendOfDeliveredMessageIsNotAnError() {
        graph.prefs.userId = "me"
        lostResponses.set(1)
        pressWhileUploading()
        uploadGate.countDown()
        await { graph.waitingSends.held.isEmpty() }
        if (item() != null) {
            graph.scope.launch { graph.flushOutboxItem(item()!!.localId) }
        }
        await { item() == null }
        println("refusedResend: requests=${sendBodies.size}")
        assertEquals(1, accepted.get())
    }

    @Test fun rejectedSendCanBeTakenBack() {
        sendCode = 400
        pressWhileUploading()
        uploadGate.countDown()
        await { item()?.error != null }
        rule.onNodeWithText("入力欄に戻す").performClick()
        await { inputText() == "一つ目" }
        rule.onNodeWithText("a.txt").assertExists()
        assertEquals("r1", reply?.id)
    }

    /** アプリが終わった後に開き直す。添付は無いので送らず、理由を出し、本文と返信先を戻せる */
    @Test fun afterProcessDeathTextAndReplyAreKept() {
        val file = File(ctx.filesDir, "outbox.json")
        // 端末に残ったものから作り直す (前のプロセスはアップロードの途中で終わった)
        runBlocking {
            Outbox(file).add(com.giracle.android.data.OutboxItem("x", channelId, "一つ目", replyTo = "r1", createdAt = 1, uploading = 2, draft = "一つ目"))
        }
        val reopened = AppGraph(ctx)
        reopened.setServer(server.url("/").toString(), true)
        assertEquals(Outbox.LOST_ATTACHMENTS, item(reopened)?.error)
        runBlocking { reopened.flushOutboxItem("x") }
        assertEquals(0, sendBodies.size) // 添付の抜けた発言を送らない
        show(reopened)
        rule.onNodeWithText(Outbox.LOST_ATTACHMENTS, substring = true).assertExists()
        rule.onNodeWithText("入力欄に戻す").performClick()
        await { inputText() == "一つ目" && reply?.id == "r1" }
        await { Outbox(file).items.value.isEmpty() }
        assertEquals("一つ目", ctx.getSharedPreferences("drafts", Context.MODE_PRIVATE).getString(channelId, null))
    }

    /** 押した時点の本文が、端末のファイルに残っている */
    @Test fun pressedTextIsOnDisk() {
        pressWhileUploading()
        val file = File(ctx.filesDir, "outbox.json")
        await { Outbox(file).items.value.singleOrNull()?.let { it.text == "一つ目" && it.replyTo == "r1" && it.uploading == 1 } == true }
    }

    @Test fun signOutDropsWaitingSend() {
        pressWhileUploading()
        val held = graph.waitingSends.held.values.single()
        val done = AtomicInteger()
        graph.scope.launch { graph.signOut(); done.incrementAndGet() }
        await { done.get() == 1 }
        uploadGate.countDown()
        settle()
        assertEquals(0, sendBodies.size)
        assertTrue(graph.waitingSends.held.isEmpty() && graph.outbox.items.value.isEmpty())
        assertTrue(held.job!!.isCancelled && held.attachments.all { it.job!!.isCancelled })
        assertEquals("", Drafts.get(ctx, channelId))
    }

    @Test fun signOutButtonWarnsAboutUnsent() {
        runBlocking { graph.outbox.add(channelId, "一つ目", emptyList(), null, null) }
        rule.setContent { CompositionLocalProvider(LocalGraph provides graph) { SignOutButton() } }
        rule.onNodeWithText("ログアウト").performClick()
        rule.onNodeWithText("1 件あります", substring = true).assertExists()
        rule.onNodeWithText("やめる").performClick()
        settle()
        assertFalse(graph.outbox.items.value.isEmpty())
        rule.onNodeWithText("ログアウト").performClick()
        rule.onNodeWithText("消してログアウト").performClick()
        await { graph.outbox.items.value.isEmpty() }
    }

    /** 直らない失敗の添付が見えている間は、待たせる送信を始めさせない */
    @Test fun cannotPressWithFailedAttachment() {
        rejectedFile = "a.txt"
        rejectAtOnce = true
        show(graph, "a.txt", "b.txt")
        await { Drafts.attachmentsOf(channelId).any { it.error != null } }
        send.assertIsNotEnabled()
    }

    /** 待つ間に選んで先に済んだ添付があるとき、戻した後の並びは、サーバーに並ぶ順 (済んだ順) に合わせる */
    @Test fun restoredAttachmentsFollowServerOrder() {
        fun a(n: String, no: Long) = com.giracle.android.ui.channel.Attachment(android.net.Uri.EMPTY, n, 1).apply { if (no > 0) { fileId = n; uploadedNo = no } }
        val list = mutableListOf(a("held", 5), a("heldWaiting", 0), a("new", 3))
        com.giracle.android.ui.channel.sortUploaded(list)
        assertEquals(listOf("new", "heldWaiting", "held"), list.map { it.name })
    }

    companion object { val NAMES = listOf("a.txt", "b.txt") }
}

/** URI の終わりを名前として返す、テスト用のファイルの置き場 */
class NamedProvider : android.content.ContentProvider() {
    companion object {
        const val AUTHORITY = "com.giracle.android.test.named"
        fun uri(name: String): android.net.Uri = android.net.Uri.parse("content://$AUTHORITY/$name")
    }
    override fun onCreate() = true
    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor {
        val cols = projection ?: arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        return android.database.MatrixCursor(cols).apply {
            addRow(cols.map<String, Any> { if (it == android.provider.OpenableColumns.SIZE) 3L else uri.lastPathSegment!! }.toTypedArray())
        }
    }
    override fun getType(uri: android.net.Uri) = "text/plain"
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
