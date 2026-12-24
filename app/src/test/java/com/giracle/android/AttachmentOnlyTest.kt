package com.giracle.android

import android.Manifest
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.InboxItem
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.PushServiceImpl
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.inbox.InboxScreen
import com.giracle.android.ui.search.SearchScreen
import com.giracle.android.ui.theme.GiracleTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.unifiedpush.android.connector.data.PushMessage
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 写真・ファイルだけの発言を、本文だけを見せる所で空白にしない (D-170)。偽のサーバーで画面を開き、通知は出たものの中身を見る。
 * 画面の画像を app/build/screenshots/ に出す
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi", shadows = [NoMagnifier::class])
class AttachmentOnlyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val graph get() = app.graph
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val server = MockWebServer()

    private fun img(i: Int) = FileAttached(id = "f$i", actualFileName = "$i.jpg", type = "image/jpeg", size = 1000)
    private fun msg(id: String, n: Int, content: String = "", files: List<FileAttached> = emptyList(), user: String = "u1", reply: String? = null) =
        Message(id = id, channelId = CH, userId = user, content = content, files = files, replyingMessageId = reply, createdAt = "2026-12-22T00:0$n:00.000Z")

    private val photo = msg("a1", 1, files = listOf(img(1)))
    private val pdf = msg("a2", 2, files = listOf(FileAttached(id = "f9", actualFileName = "資料.pdf", type = "application/pdf")), user = ME)
    /** 添付が消されて、本文も添付も無くなった発言 */
    private val gone = msg("a3", 3)
    /** 古い順 */
    private val all = listOf(
        photo, pdf, gone,
        msg("b1", 4, "写真への返信", user = ME, reply = "a1"),
        msg("b2", 5, "資料への返信", reply = "a2"),
        msg("b3", 6, "消えた添付への返信", reply = "a3"),
        msg("b4", 7, "&<$CH:a1>"),
    )

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val single = all.firstOrNull { path.endsWith("message/${it.id}") }
                val list = { l: List<Message> -> AppJson.encodeToString(ListSerializer(Message.serializer()), l) }
                val data = when {
                    path.endsWith("get-history/$CH") -> """{"history":${list(all.reversed())},"atTop":true,"atEnd":true}"""
                    path.endsWith("message/search") -> list(listOf(photo))
                    single != null -> AppJson.encodeToString(Message.serializer(), single)
                    else -> return MockResponse.Builder().code(404).build()
                }
                return MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
            }
        }
        server.start()
        Drafts.clear(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        graph.setServer(server.url("/").toString(), true)
        val me = User(id = ME, name = "me", channelJoin = listOf(ChannelRef(CH)))
        graph.store.restore(Snapshot(userId = ME, me = me))
        graph.store.me.value = me
        graph.store.channels.value = listOf(Channel(CH, "一つ目"))
        graph.store.users.value = mapOf("u1" to User(id = "u1", name = "alice"), ME to me)
        Notifier.cancelChannel(app, CH)
    }

    @After fun tearDown() {
        Notifier.cancelChannel(app, CH)
        server.close()
        Drafts.clear(app)
        graph.store.appInForeground = true
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what。今の文: ${texts()}" }; step() }
    }
    private fun texts(within: SemanticsMatcher? = null): List<String> {
        val m = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        return rule.onAllNodes(if (within == null) m else m and hasAnyAncestor(within), useUnmergedTree = true).fetchSemanticsNodes()
            .map { n -> n.config[SemanticsProperties.Text].joinToString("") { it.text } }
    }

    private fun show(dark: Boolean = false, font: Float = 1f, content: @Composable () -> Unit) {
        rule.setContent {
            CompositionLocalProvider(
                LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator(),
            ) { GiracleTheme(if (dark) "dark" else "light", fontScale = font) { Surface { Box(Modifier.fillMaxSize()) { content() } } } }
        }
    }
    private fun shot(name: String) {
        repeat(5) { step() }
        val bmp = rule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "attachment-only-$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 引用・リンクの埋め込み。本文も添付も無いものは、添付とは言わない */
    private fun channel(name: String, dark: Boolean = false, font: Float = 1f) {
        show(dark, font) { ChannelScreen(CH, null) }
        await("引用が出る") { "写真への返信" in texts() }
        await("写真") { "[画像]" in texts() }
        shot(name)
        val t = texts()
        assertTrue("$t", "[ファイル] 資料.pdf" in t)
        assertTrue("$t", "(本文なし)" in t)
        assertEquals("引用とリンクの埋め込みの 2 か所", 2, t.count { it == "[画像]" })
        assertFalse("空の文が残っている: $t", "" in t)
    }

    @Test fun quotesAndLinks() = channel("light")
    @Test fun quotesAndLinksDark() = channel("dark", dark = true)
    @Test fun quotesAndLinksLargeFont() = channel("font2", font = 2f)

    private fun longPress(id: String) {
        rule.onNodeWithTag(TestTags.message(id)).performSemanticsAction(SemanticsActions.OnLongClick)
        await("メニューが出る") { exists(TestTags.MESSAGE_ACTIONS) }
    }

    @Test fun replyBannerAndDeleteDialog() {
        show { ChannelScreen(CH, null) }
        await("一覧が出る") { exists(TestTags.message("a2")) }
        longPress("a1")
        rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_REPLY).performSemanticsAction(SemanticsActions.OnClick)
        await("返信の帯") { "alice へ返信: [画像]" in texts() }
        await("メニューが閉じる") { !exists(TestTags.MESSAGE_ACTIONS) }
        shot("reply-banner")
        longPress("a2")
        rule.onNodeWithText("削除").performSemanticsAction(SemanticsActions.OnClick)
        await("削除の確かめ") { "メッセージを削除しますか？" in texts() }
        assertTrue("${texts(isDialog())}", "[ファイル] 資料.pdf" in texts(isDialog()))
    }

    /** サーバーの受信箱 (添付の情報が無い) から読み込んだものも、取り直して出す。リアルタイムに届いたものはそのまま */
    @Test fun inboxList() {
        graph.store.inbox.value = listOf(
            InboxItem(type = "reply", messageId = "a1", message = photo.copy(files = emptyList())),
            InboxItem(type = "mention", messageId = "live", message = msg("live", 8, files = listOf(img(1), img(2)))),
            InboxItem(type = "reply", messageId = "a3", message = gone),
            InboxItem(type = "reply", messageId = "none", message = msg("none", 9)),
        )
        show { InboxScreen() }
        fun row(id: String) = texts(hasTestTag(TestTags.inboxItem(id)))
        await("取り直した添付") { "[画像]" in row("a1") }
        await("本文も添付も無い") { "(本文なし)" in row("a3") }
        assertTrue("[画像 2 件]" in row("live"))
        assertTrue("取れなければ、分からないまま: ${row("none")}", "…" in row("none") && "(本文なし)" !in row("none"))
        shot("inbox")
    }

    @Test fun searchHasNoBlankLine() {
        show { SearchScreen(CH, null) }
        await("結果が出る") { "添付 1 件" in texts() }
        assertFalse("${texts()}", "" in texts(hasTestTag(TestTags.searchResult("a1"))))
    }

    private fun lines() = shadowOf(nm).getNotification("ch:$CH", 0)
        ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)!!.messages.map { m -> m.text.toString() } }.orEmpty()

    /** 常時接続・画面内の知らせの元 (どちらも [ChatStore.notices] から出す) */
    @Test fun realtimeNotices() {
        val store = graph.store
        store.notificationConfig.value = store.notificationConfig.value.copy(enabled = true, mode = "all")
        store.appInForeground = false
        val got = CopyOnWriteArrayList<InAppNotice>()
        val job = graph.scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { store.notices.collect { got += it } }
        try {
            fun json(m: Message) = AppJson.encodeToJsonElement(Message.serializer(), m)
            runBlocking {
                store.handle(WsFrame("message::SendMessage", json(msg("n1", 1, files = listOf(img(1))))))
                store.handle(WsFrame("inbox::Added", buildJsonObject { put("type", "reply"); put("message", json(msg("n2", 2, files = listOf(img(1), img(2))))) }))
                store.handle(WsFrame("message::SendMessage", json(msg("n3", 3, content = "本文", files = listOf(img(1))))))
            }
            await("知らせ") { got.size == 3 }
            assertEquals(listOf("[画像]", "[画像 2 件]", "本文"), got.map { it.body })
        } finally { job.cancel() }
    }

    /** プッシュは本文が空で届く。取り直したメッセージの添付から作り、取れなければ「添付」とは言わない */
    @Test fun push() {
        val service = Robolectric.buildService(PushServiceImpl::class.java).create().get()
        graph.store.appInForeground = false
        fun push(id: String, body: String) = service.onMessage(
            PushMessage("""{"title":"alice さんからの返信","body":"$body","data":{"channelId":"$CH","messageId":"$id","type":"reply"}}""".toByteArray(), true), "default",
        )
        push("a1", "")
        await("1 件目") { lines().size == 1 }
        push("none", "")
        await("2 件目") { lines().size == 2 }
        push("b1", "写真への返信")
        await("3 件目") { lines().size == 3 }
        assertEquals(setOf("[画像]", "(本文なし)", "写真への返信"), lines().toSet())
    }

    private companion object {
        const val CH = "c1"
        const val ME = "me"
    }
}
