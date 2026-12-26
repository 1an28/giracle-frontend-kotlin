package com.giracle.android

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Prefs
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.UploadFile
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.ui.Root
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.common.LocalUpdateNoticePreview
import com.giracle.android.ui.common.UpdateNoticeBar
import com.giracle.android.data.NewVersion
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.ForcedSize

/**
 * 実サーバーにつないだ実際の画面を描画し、PNG に保存する (目視確認用)。
 * GIRACLE_TEST_SERVER を指定したときだけ動く。管理者 (GIRACLE_TEST_ADMIN_USER / GIRACLE_TEST_ADMIN_PASS、
 * 既定 admin / password123) が居ればよく、デモデータ (seed-demo.sh) には頼らない。
 * テストごとに専用のチャンネルを作り、終わったら消す。要素は文言ではなく testTag (ui/common/TestTags.kt) で探す。
 * 出力先: app/build/screenshots/
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi", shadows = [NoMagnifier::class])
class UiScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = System.getenv("GIRACLE_TEST_SERVER")
    private val adminUser = System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin"
    private val adminPass = System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123"
    private val out = File("build/screenshots").apply { mkdirs() }
    private val createdChannels = mutableListOf<String>()

    /** 画面の外 (テストの準備・後片付け) からサーバーを操作する、アプリとは別の管理者セッション */
    private val fixture: GiracleApi by lazy {
        val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-fixture").apply { clearSession() }
        GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
            runBlocking { api.signIn(adminUser, adminPass) }
        }
    }

    private val recorders = mutableListOf<WsRecorder>()

    @After fun tearDown() {
        recorders.forEach { it.close() }
        // アプリを止める。同じ JVM に残ると、次のテストの準備で送ったものを「自分の発言」として途中まで既読にし、
        // 開いたときに未読の始まりへ合わせて最新が画面の外になる (#312)
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.let { it.scope.cancel(); it.ws.stop() }
        if (createdChannels.isEmpty()) return
        runBlocking {
            // 未読の通知が残っているとチャンネル削除がサーバー側で失敗するため先に消す (docs/SERVER_CHANGES.md)
            runCatching { fixture.inboxClear() }
            createdChannels.forEach { runCatching { fixture.deleteChannel(it) } }
        }
    }

    private fun newChannel(purpose: String): String = runBlocking {
        val name = "ui-$purpose-${System.currentTimeMillis().toString().takeLast(6)}"
        val id = fixture.createChannel(name, "画面確認テスト用 (自動で消す)").channelId
        createdChannels += id
        runCatching { fixture.joinChannel(id) } // 作成者が自動で参加する版もあるので、失敗は無視する
        id
    }

    private fun send(channelId: String, text: String): String = runBlocking { fixture.send(channelId, text, emptyList(), null).id }

    /** 160x90 のグラデーション画像を添付して送る */
    private fun sendImage(channelId: String, text: String): String {
        val bmp = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        for (x in 0 until 160) for (y in 0 until 90) bmp.setPixel(x, y, Color.rgb(255 * x / 160, 255 * y / 90, 200))
        val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return runBlocking {
            val fileId = fixture.uploadFile(channelId, UploadFile("grad.png", "image/png", png.toRequestBody("image/png".toMediaType())))
            fixture.send(channelId, text, listOf(fileId), null).id
        }
    }

    /** [updateNotice] を渡すと、新しい版の知らせをその版で出す (debug では確認そのものが無効なので、外から入れる。D-146) */
    private fun startApp(
        size: androidx.compose.runtime.State<androidx.compose.ui.unit.DpSize>? = null,
        updateNotice: NewVersion? = null,
        pendingOpen: androidx.compose.runtime.MutableState<Pair<String, String?>?> = mutableStateOf(null),
    ) {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server!!, false)
        graph.prefs.lastChannelId = null // 前回のチャンネルを自動で開かないようにする
        graph.setForeground(true) // Robolectric では前面への切り替えが届かないことがあるので、明示する
        runBlocking { graph.signIn(adminUser, adminPass) }
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalUpdateNoticePreview provides updateNotice) {
                if (size == null) Root(graph, pendingOpen)
                else androidx.compose.ui.test.DeviceConfigurationOverride(androidx.compose.ui.test.DeviceConfigurationOverride.ForcedSize(size.value)) {
                    Root(graph, pendingOpen)
                }
            }
        }
    }

    private fun shot(name: String) {
        rule.waitForIdle()
        val bmp = rule.onRoot().captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // 押せる範囲が 48dp に足りない要素を、CI のログに出す (D-045 の P-4)。CI の live-test は TOUCH-TARGET が 1 件でもあれば失敗にする (#68)。
        // Issue にした既知の不足は TOUCH-TARGET-KNOWN として出し、失敗にはしない
        rule.smallTouchTargets(rule.density).forEach {
            if (it.startsWith(KNOWN_PREFIX)) println("TOUCH-TARGET-KNOWN $name: $it") else println("TOUCH-TARGET $name: $it")
        }
    }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(m: SemanticsMatcher, ms: Long = 10_000) = rule.waitUntil(ms) { exists(m) }
    private fun waitTag(tag: String, ms: Long = 10_000) = waitFor(hasTestTag(tag), ms)
    private fun waitGone(tag: String, ms: Long = 10_000) = rule.waitUntil(ms) { !exists(hasTestTag(tag)) }
    private fun click(tag: String) { waitTag(tag); rule.onNodeWithTag(tag).performClick() }

    private fun back(expectTag: String) {
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitTag(expectTag)
    }

    /** 履歴の一覧に (どれかのメッセージとして) 指定の文言が出ているか */
    private fun messageWithText(text: String) =
        hasText(text, substring = true) and hasAnyAncestor(hasTestTag(TestTags.CHANNEL_MESSAGES)) and
            SemanticsMatcher("メッセージの行") { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("channel.message:") == true }

    @Test fun walkThrough() {
        assumeTrue(server != null)
        val ch = newChannel("walk")
        val greeting = send(ch, "おはようございます！今日もよろしくお願いします")
        send(ch, "おはよう〜 `./gradlew assembleRelease` が通りました")
        send(ch, "資料はこちら https://example.com")
        sendImage(ch, "新しいアイコン案です")
        // メッセージリンクの埋め込み (本文と同じ文言が画面に 2 回出る。文言で探すと取り違える例)
        val latest = send(ch, "さっきの話はこちら &<$ch:$greeting>")
        runBlocking { fixture.react(greeting, ch, "thumbsup"); fixture.react(greeting, ch, "heart") }

        startApp()
        waitTag(TestTags.homeChannel(ch)); shot("01_home")

        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(latest)); shot("02_channel")

        // 入力欄から送ると、履歴に出る (WebSocket 経由で反映)
        val typed = "画面確認テストからの送信"
        click(TestTags.COMPOSER_INPUT)
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(typed)
        click(TestTags.COMPOSER_SEND)
        waitFor(messageWithText(typed)); shot("02b_sent")

        // メンションの候補を選ぶと、入力欄には `@名前` が見え、送った本文は `@<id>` になる (#143)
        val admin = runBlocking { fixture.userList(length = 5, username = adminUser) }.first { it.name == adminUser }
        click(TestTags.COMPOSER_INPUT)
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("@" + adminUser.take(3))
        click(TestTags.composerMention(admin.id))
        rule.waitUntil(5_000) {
            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text == "@${admin.name} "
        }
        shot("02c_mention_input")
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("確認です")
        click(TestTags.COMPOSER_SEND)
        waitFor(messageWithText("@${admin.name} 確認です"))
        val bodies = runBlocking { fixture.history(ch) }.history.map { it.content }
        assertTrue(bodies.toString(), "@<${admin.id}> 確認です" in bodies)

        // 長押しで操作シート
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(greeting)))
        waitTag(TestTags.reaction(greeting, "heart"))
        rule.onNodeWithTag(TestTags.message(greeting)).performSemanticsAction(SemanticsActions.OnLongClick)
        waitTag(TestTags.MESSAGE_ACTIONS); shot("03_message_actions")

        // 絵文字ピッカーで 🥳 (hooray) を選ぶとリアクションが付く (WebSocket 経由で反映)
        click(TestTags.MESSAGE_ACTIONS_EMOJI_PICKER)
        waitTag(TestTags.EMOJI_PICKER); shot("04_emoji_picker")
        rule.onNodeWithTag(TestTags.EMOJI_PICKER_SEARCH).performTextInput("hooray")
        click(TestTags.emojiPickerItem("hooray"))
        waitGone(TestTags.EMOJI_PICKER)
        waitTag(TestTags.reaction(greeting, "hooray")); shot("04b_reacted")

        back(TestTags.SCREEN_HOME); shot("04c_after_back")
        click(TestTags.HOME_INBOX); waitTag(TestTags.SCREEN_INBOX); shot("05_inbox")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_MANAGE_SERVER); waitTag(TestTags.SCREEN_MANAGE_SERVER); shot("06_manage")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_SETTINGS); waitTag(TestTags.SCREEN_SETTINGS); shot("07_settings")
        back(TestTags.SCREEN_HOME)
    }

    /** 入力欄で `#` はチャンネル、`:` は絵文字 (カスタム・標準) の候補を出す。選ぶと `#名前`・`:code:` と見える (Web 版 PR #252・#255、D-088・D-095) */
    @Test fun composerSuggestChannelAndEmoji() {
        assumeTrue(server != null)
        val ch = newChannel("suggest")
        val name = runBlocking { fixture.channelInfo(ch) }.name
        val code = "uit_" + System.currentTimeMillis().toString().takeLast(6)
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 160, 0)) }
        val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        runBlocking { fixture.uploadCustomEmoji(code, UploadFile("e.png", "image/png", png.toRequestBody("image/png".toMediaType()))) }
        try {
            startApp()
            click(TestTags.homeChannel(ch))
            waitTag(TestTags.COMPOSER_INPUT)
            fun shown() = rule.onNodeWithTag(TestTags.COMPOSER_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

            click(TestTags.COMPOSER_INPUT)
            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("見て #" + name.take(9))
            waitTag(TestTags.composerChannel(ch)); shot("08a_suggest_channel")
            click(TestTags.composerChannel(ch))
            rule.waitUntil(5_000) { shown() == "見て #$name " }

            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(":" + code.take(6))
            waitTag(TestTags.composerEmoji(code)); shot("08b_suggest_emoji")
            click(TestTags.composerEmoji(code))
            // 入力欄では `:code:` と見せ、送るのは `:<code>` (Web 版 PR #254、D-095)
            rule.waitUntil(5_000) { shown() == "見て #$name :$code: " }
            // 標準絵文字も候補に出る (Web 版 PR #255、D-095)。打った文字 `smil` に合うショートコード (smile。最初のものは grinning_face_with_closed_eyes。D-121)
            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(":smil")
            waitTag(TestTags.composerEmoji("smile")); shot("08b2_suggest_standard_emoji")
            click(TestTags.composerEmoji("smile"))
            rule.waitUntil(5_000) { shown() == "見て #$name :$code: :smile: " }
            shot("08c_suggest_done")

            click(TestTags.COMPOSER_SEND)
            rule.waitUntil(10_000) {
                runBlocking { fixture.history(ch) }.history.any { it.content.startsWith("見て #<$ch> :<$code> :<smile>") }
            }
            // 送ったものは本文の中で絵文字になる (カスタムは画像)
            waitInlineEmoji(code)
        } finally {
            runBlocking { runCatching { fixture.deleteCustomEmoji(code) } }
        }
    }

    /** 候補を選ばずに `:code:` と打っても、絵文字として送る (#231、D-118)。閉じの `:` でその場で変わり、残りは送るときに変わる */
    @Test fun composerTypedShortcode() {
        assumeTrue(server != null)
        val ch = newChannel("shortcode")
        val code = "uis_" + System.currentTimeMillis().toString().takeLast(6)
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(160, 0, 255)) }
        val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        runBlocking { fixture.uploadCustomEmoji(code, UploadFile("e.png", "image/png", png.toRequestBody("image/png".toMediaType()))) }
        try {
            startApp()
            click(TestTags.homeChannel(ch))
            waitTag(TestTags.COMPOSER_INPUT)
            fun shown() = rule.onNodeWithTag(TestTags.COMPOSER_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
            click(TestTags.COMPOSER_INPUT)
            // 1 文字ずつ打つ。打ちかけの間は候補が出ている (持ち主が候補に気づかなかった場合も、閉じの `:` で絵文字になる)
            for (c in "やった :$code") rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(c.toString())
            waitTag(TestTags.composerEmoji(code))
            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(":")
            waitGone(TestTags.composerEmoji(code))
            // 見た目は打ったとおりで、絵文字のまとまりになる
            rule.waitUntil(5_000) { shown() == "やった :$code:" }
            shot("08d_typed_shortcode")
            // 貼り付けたもの・知らないコード・時刻・コードの中 (送るときに変わるのは、知っているコードの `:smile:` だけ)
            rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(" :smile: :no_such_emoji_x: 12:30: `:smile:` 終わり")
            click(TestTags.COMPOSER_SEND)
            val want = "やった :<$code> :<smile> :no_such_emoji_x: 12:30: `:smile:` 終わり"
            rule.waitUntil(10_000) { runBlocking { fixture.history(ch) }.history.any { it.content == want } }
            waitInlineEmoji(code)
        } finally {
            runBlocking { runCatching { fixture.deleteCustomEmoji(code) } }
        }
    }

    /** 本文の `:<code>` (D-095): カスタム絵文字は画像、標準絵文字は文字、解決できないものは素の文字 */
    @Test fun inlineEmojiInBody() {
        assumeTrue(server != null)
        val ch = newChannel("emoji")
        val code = "uie_" + System.currentTimeMillis().toString().takeLast(6)
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(0, 160, 255)) }
        val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        runBlocking { fixture.uploadCustomEmoji(code, UploadFile("e.png", "image/png", png.toRequestBody("image/png".toMediaType()))) }
        try {
            val id = send(ch, "カスタム :<$code> 標準 :<smile>:<+1> 不明 :<no_such_emoji_x> コード `:<smile>`\n2 行目も同じ高さ :<$code>")
            startApp()
            click(TestTags.homeChannel(ch))
            waitTag(TestTags.message(id))
            waitInlineEmoji(code)
            rule.waitForIdle()
            shot("17_inline_emoji")
        } finally {
            runBlocking { runCatching { fixture.deleteCustomEmoji(code) } }
        }
    }

    private fun waitInlineEmoji(code: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasTestTag(TestTags.inlineEmoji(code)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    /** 使っている途中でリアルタイム接続が切れたら、チャンネルの題名の下に出し、つながったら消す (D-073) */
    @Test fun connectionLostInChannel() {
        assumeTrue(server != null)
        val ch = newChannel("conn")
        val latest = send(ch, "接続の知らせの確認")
        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(latest))
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        rule.waitUntil(10_000) { graph.ws.state.value == com.giracle.android.data.net.WsClient.State.Connected }
        assertTrue(!exists(hasTestTag(TestTags.CONNECTION_NOTICE)))
        // 切る (stop は自分からはつなぎ直さない)。少し続いたら知らせが出る
        rule.runOnUiThread { graph.ws.stop() }
        // 3 秒たつまでは出さない (ちらつかせない)
        advance(2_500)
        assertTrue(!exists(hasTestTag(TestTags.CONNECTION_NOTICE)))
        awaitAdvancing { exists(hasText("オフライン", substring = true)) }; shot("09_connection_lost")
        rule.runOnUiThread { graph.ws.start() }
        awaitAdvancing { exists(hasText("つながりました")) }; shot("09b_reconnected")
        awaitAdvancing { !exists(hasTestTag(TestTags.CONNECTION_NOTICE)) }
    }

    /**
     * 画面の時計を進めながら待つ。画面側の待ち (delay) は画面の時計で進むので、`waitUntil` だけでは進まない
     * (ComposerDraftTest の await と同じ)
     */
    private fun awaitAdvancing(ms: Long = 15_000, diag: (() -> String)? = null, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) {
                // 手がかり (#183): 失敗のメッセージに載せる。CI の live-test のログには失敗のメッセージが全文出る (testLogging の FULL)
                val extra = diag?.let { d -> runCatching { d() }.getOrElse { "手がかりの取得に失敗: $it" } }
                "${ms}ms 待っても条件が満たされない" + (extra?.let { "\n$it" } ?: "")
            }
            advance(100)
            Thread.sleep(20)
        }
    }

    private fun advance(ms: Long) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }

    /**
     * テストの間に WebSocket で受けたシグナルと、接続の状態の移り変わりを、時刻つきで控える (#183)。
     * 1 回だけ起きて再現しない失敗の手がかりにする。失敗したときに [dump] を失敗のメッセージに載せる
     */
    private class WsRecorder(private val graph: AppGraph) {
        private val t0 = System.currentTimeMillis()
        private val log = java.util.concurrent.ConcurrentLinkedQueue<String>()
        private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

        init {
            // UNDISPATCHED: launch から戻る時点で購読が始まっている (この後に送った分を取りこぼさない)
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                graph.ws.frames.collect { f -> note("signal ${f.signal} ${summary(f.data)}") }
            }
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                graph.ws.state.collect { note("ws.state=$it") }
            }
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                graph.ws.reconnects.collect { note("ws.reconnects=$it") }
            }
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                graph.storeFlow.collect { note("store=${System.identityHashCode(it)}") }
            }
        }

        fun note(s: String) { log += "+${System.currentTimeMillis() - t0}ms $s" }

        private fun summary(d: kotlinx.serialization.json.JsonElement?): String {
            val o = d as? kotlinx.serialization.json.JsonObject ?: return d?.toString()?.take(80) ?: ""
            return listOf("id", "channelId", "userId", "messageId").mapNotNull { k ->
                (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { "$k=$it" }
            }.joinToString(" ")
        }

        fun dump(): String = log.joinToString("\n", prefix = "--- 受けたシグナルと接続の状態 (テストの始めから) ---\n")

        fun close() = scope.cancel()
    }

    @Test fun imageViewer() {
        assumeTrue(server != null)
        val ch = newChannel("image")
        sendImage(ch, "画像の全画面表示")

        startApp()
        click(TestTags.homeChannel(ch))
        val img = SemanticsMatcher("画像") { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("channel.image") == true }
        waitFor(img)
        rule.onAllNodes(img)[0].performClick()
        waitTag(TestTags.IMAGE_VIEWER); shot("10_image_viewer")
        // 右上の「閉じる」で閉じる
        rule.onNodeWithContentDescription("閉じる").performClick()
        waitGone(TestTags.IMAGE_VIEWER)
    }

    /**
     * 管理者が古い添付を消した後に、端末に残った一覧から画像を開くと、全画面表示に「ファイルがサーバーにありません」を出す
     * (サーバーは 404 を返す。出し直しの印は出さない。#129、D-076)
     */
    @Test fun imageGoneFromServer() {
        assumeTrue(server != null)
        val ch = newChannel("gone")
        sendImage(ch, "サーバーから消される画像")
        // Coil の読み込み役は JVM の中で 1 つだけで、前のテストのアプリ (の OkHttp の保存) を握ったままなので、作り直させる
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()

        startApp()
        click(TestTags.homeChannel(ch))
        val img = SemanticsMatcher("画像") { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("channel.image") == true }
        waitFor(img)
        // 今より古い添付をサーバーからすべて消す (管理者の操作。このテストのチャンネルの画像も消える)
        runBlocking { fixture.deleteOldFiles(java.time.Instant.now().plusSeconds(1)) }
        // 端末の画像の保存 (Coil と OkHttp の両方) も消して、全画面表示でサーバーに取りに行かせる
        coil3.SingletonImageLoader.get(ApplicationProvider.getApplicationContext()).let { it.memoryCache?.clear(); it.diskCache?.clear() }
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.http.cache?.evictAll()
        rule.onAllNodes(img)[0].performClick()
        waitTag(TestTags.IMAGE_VIEWER)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(TestTags.IMAGE_GONE), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodes(hasTestTag(TestTags.IMAGE_RETRY), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        shot("10b_image_gone")
    }

    /** メッセージを右へすべらせると返信になる (D-043) */
    /**
     * 同じ人が続けて送った 1 行のメッセージが、1 画面に何行入るか (#75、D-131)。行の高さを変える案と比べるため、
     * 一覧の中に全体が見えている行の数と、行の高さの内訳を ROWS-PER-SCREEN としてログに出す。
     * 長押しのメニューには、選んだ行の本文が出る
     */
    @Test fun consecutiveShortMessages() {
        assumeTrue(server != null)
        val ch = newChannel("short")
        val ids = (1..40).map { send(ch, "短い行 $it") }

        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(ids.last()))
        shot("14_short_rows")
        val d = rule.density.density
        val list = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).fetchSemanticsNode().boundsInRoot
        val rows = rule.onAllNodes(SemanticsMatcher("メッセージの行") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("channel.message:") == true })
            .fetchSemanticsNodes()
            .filter { val b = it.boundsInRoot; !b.isEmpty && b.top >= list.top - 0.5f && b.bottom <= list.bottom + 0.5f && b.height + 0.5f >= it.size.height }
        val heights = rows.groupingBy { Math.round(it.size.height / d) }.eachCount().toSortedMap()
        println("ROWS-PER-SCREEN short: whole=${rows.size} list=${Math.round(list.height / d)}dp heights(dp=count)=$heights")
        assertTrue("1 行のメッセージが 1 画面に 10 行も入らない (${rows.size})", rows.size >= 10)

        // 長押しのメニューの先頭に、選んだメッセージの本文が出る (押し間違いに、操作する前に気づけるように)
        val target = ids[ids.size - 25] // シートに隠れない上の方の行 (色が変わるのも撮る)
        rule.onNodeWithTag(TestTags.message(target)).performSemanticsAction(SemanticsActions.OnLongClick)
        waitTag(TestTags.MESSAGE_ACTIONS_PREVIEW)
        val preview = rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_PREVIEW).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        assertEquals("短い行 16", preview)
        shot("15_short_row_actions")
    }

    @Test fun swipeToReply() {
        assumeTrue(server != null)
        val ch = newChannel("swipe")
        val target = send(ch, "すべらせて返信するメッセージ")

        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(target))
        // 指を離さずに右へ 120dp 動かし、離す
        rule.onNodeWithTag(TestTags.message(target)).performTouchInput {
            down(centerLeft + androidx.compose.ui.geometry.Offset(20f, 0f))
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(36f, 0f)) }
            up()
        }
        waitTag(TestTags.COMPOSER_REPLY); shot("11_swipe_reply")
    }

    /**
     * ピン留め (D-091): 長押しメニューからピン留めすると行に印が出る。上のバーから一覧を開き、押すとその位置へ跳ぶ。
     * 上のバーのアイコンが 1 つ増えるので、題名が狭くなる幅の狭い端末 (360dp) で見る
     */
    @Test @Config(qualifiers = "w360dp-h740dp-xhdpi") fun pinMessages() {
        assumeTrue(server != null)
        val ch = newChannel("pin")
        val old = send(ch, "前にピン留めした古いメッセージ")
        repeat(30) { send(ch, "つなぎのメッセージ $it") }
        val latest = send(ch, "これからピン留めするメッセージ")

        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(latest))
        // ピン留めが無いチャンネルでは、上のバーに一覧のアイコンを出さない (題名を狭めない)
        rule.waitUntil(5_000) { graphPinChecked(ch) }
        rule.waitForIdle()
        assertTrue(!exists(hasTestTag(TestTags.CHANNEL_PINS)))
        rule.onNodeWithTag(TestTags.message(latest)).performSemanticsAction(SemanticsActions.OnLongClick)
        waitTag(TestTags.MESSAGE_ACTIONS); shot("13_pin_action")
        click(TestTags.MESSAGE_ACTIONS_PIN)
        waitGone(TestTags.MESSAGE_ACTIONS)
        // 印は行 (押せる要素) の中にまとめられるので、まとめる前の木で探す
        waitPinMark(latest); shot("14_pin_mark")
        assertTrue(runBlocking { fixture.history(ch) }.history.first { it.id == latest }.pinned)
        // 別の人 (別のセッション) が古いものを先にピン留めしていた形にする。一覧はピン留めした順なので、こちらが下になる
        runBlocking { fixture.unpin(latest); fixture.pin(old); fixture.pin(latest) }

        click(TestTags.CHANNEL_PINS)
        waitTag(TestTags.pinnedItem(old)); waitTag(TestTags.pinnedItem(latest)); shot("15_pins_sheet")
        // ピン留めした順 (新しい順) に並ぶ
        val top = rule.onNodeWithTag(TestTags.pinnedItem(latest)).fetchSemanticsNode().boundsInRoot.top
        val below = rule.onNodeWithTag(TestTags.pinnedItem(old)).fetchSemanticsNode().boundsInRoot.top
        assertTrue("新しいピン留めが上: $top < $below", top < below)

        // 押すと、読み込んでいなかった古い位置へ跳ぶ
        assertTrue(!exists(hasTestTag(TestTags.message(old))))
        click(TestTags.pinnedItem(old))
        waitGone(TestTags.PINS_SHEET)
        waitTag(TestTags.message(old)); waitPinMark(old); shot("16_pin_jump")

        // 一覧から外せる (Web 版 PR #253、D-095)
        click(TestTags.CHANNEL_PINS)
        waitTag(TestTags.pinnedItem(old))
        click(TestTags.unpinItem(old))
        waitGone(TestTags.pinnedItem(old)); shot("16b_pin_unpinned")
        assertTrue(exists(hasTestTag(TestTags.pinnedItem(latest))))
        assertTrue(runBlocking { fixture.pinned(ch) }.none { it.message.id == old })
    }

    /** チャンネルを開いたときのピン留めの有無の問い合わせが終わったか */
    private fun graphPinChecked(channelId: String) =
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.store.hasPins.value.containsKey(channelId)

    private fun waitPinMark(messageId: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasTestTag(TestTags.pinMark(messageId)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    /** ホームの並べ替え: つまみを下へ引くと 1 つ下と入れ替わる (D-044) */
    @Test fun dragToReorder() {
        assumeTrue(server != null)
        // 名前で並ぶとき先頭に来るよう、数字で始める
        val a = newChannel("0drag-a")
        val b = newChannel("0drag-b")
        startApp()
        waitTag(TestTags.homeChannel(a))
        click(TestTags.HOME_REORDER)
        // つまみは行 (押せる要素) の中にまとめられるので、まとめる前の木で探す
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(TestTags.homeChannelDrag(a)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val h = rule.onNodeWithTag(TestTags.homeChannel(a)).fetchSemanticsNode().size.height.toFloat()
        // つまみの反応する範囲は 48dp (H-4)。見た目のアイコン (内側の 24dp) の外、左上の角から 4dp の所を押して引く
        val handle = rule.onNodeWithTag(TestTags.homeChannelDrag(a), useUnmergedTree = true)
        val size = handle.fetchSemanticsNode().size
        val dp = rule.density.density
        assertTrue("つまみが 48dp 四方ある: $size", size.width >= 48 * dp - 1 && size.height >= 48 * dp - 1)
        handle.performTouchInput {
            down(androidx.compose.ui.geometry.Offset(4 * dp, 4 * dp))
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, h / 8f)) }
            up()
        }
        rule.waitForIdle(); shot("12_reorder_drag")
        val order = ApplicationProvider.getApplicationContext<GiracleApp>().graph.prefs.channelOrder
        assertTrue("b が a より上に来る: $order", order.indexOf(b) in 0 until order.indexOf(a))
    }

    /**
     * ホームの行に、最後の発言 (送信者・本文 1 行) と時刻を出す (H-2、D-105)。開いたときの履歴・WebSocket の新着・編集・削除で変わり、
     * 手元に何も無いチャンネルは 2 段目が空 (行の高さは同じ)。WebSocket の新着 1 件で、その行だけが組み直される
     */
    @Test fun homeLastMessage() {
        assumeTrue(server != null)
        // 名前で並ぶとき先頭に来るよう、数字で始める
        val a = newChannel("0last-a")
        val b = newChannel("0last-b")
        val c = newChannel("0last-c")
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val otherName = "hl$suffix"
        val other = runBlocking {
            fixture.createInvite(otherName, 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp(otherName, "pass1234", otherName)
                api.signIn(otherName, "pass1234")
                listOf(a, b, c).forEach { api.joinChannel(it) }
            }
        }
        // 参加するとシステムメッセージが入るので、自分の発言はその後に送る
        send(a, "自分の発言です")
        val admin = runBlocking { fixture.userList(length = 5, username = adminUser) }.first { it.name == adminUser }
        startApp()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        fun lastText(ch: String) = rule.onAllNodes(hasTestTag(TestTags.homeChannelLast(ch)), useUnmergedTree = true).fetchSemanticsNodes()
            .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        // a は一度開いて履歴を取る (取った履歴の最新が、最後の発言になる)
        click(TestTags.homeChannel(a))
        waitTag(TestTags.SCREEN_CHANNEL)
        rule.waitUntil(10_000) { graph.store.history(a).value.loaded }
        rule.waitUntil(10_000) { graph.ws.state.value == com.giracle.android.data.net.WsClient.State.Connected }
        back(TestTags.SCREEN_HOME)
        awaitAdvancing(diag = { "a: ${lastText(a)} / ${graph.store.lastMessage(a).value}" }) { lastText(a) == "あなた: 自分の発言です" }

        // ホームにいる間に、別の人が b に送る (b は開いていないので履歴を持たない。WebSocket の新着で出る)。
        // 新着 1 件で組み直されるのは b の行だけ (b は未読になり、ホーム全体は組み直されるが、ほかの行は飛ばされる)
        rule.waitForIdle()
        val composed = java.util.concurrent.ConcurrentHashMap<String, Int>()
        com.giracle.android.ui.home.HomeRowProbe.onCompose = { id -> composed.merge(id, 1, Int::plus) }
        try {
            val first = runBlocking { other.send(b, "@<${admin.id}> さん、明日の資料です :<smile>\n2 行目は出ない", emptyList(), null).id }
            awaitAdvancing { lastText(b) == "$otherName: @${admin.name} さん、明日の資料です 😄 2 行目は出ない" && graph.store.hasNew.value[b] == true }
            rule.waitForIdle()
            println("HOME-RECOMPOSE 新着 1 件: $composed")
            assertTrue("b の行は組み直される: $composed", (composed[b] ?: 0) >= 1)
            assertTrue("a・c の行は組み直されない: $composed", composed[a] == null && composed[c] == null)
            com.giracle.android.ui.home.HomeRowProbe.onCompose = null
            // ミュートの印は名前の後ろに出る (見た目の確認用)
            runBlocking { graph.store.setMuted(c, true) }
            waitFor(hasContentDescription("ミュート中"))
            shot("18_home_last_message")

            // 行の高さは、手元に何も無い c も同じ (1dp 未満の差は許す。日本語の字形の行の高さが、空の行とわずかに違う。
            // 2026-12-02 に手元で 121px / 120px (xhdpi) だった)
            val ha = rule.onNodeWithTag(TestTags.homeChannel(a)).fetchSemanticsNode().size.height
            val hc = rule.onNodeWithTag(TestTags.homeChannel(c)).fetchSemanticsNode().size.height
            assertTrue("a と c の行の高さが同じ: $ha / $hc", kotlin.math.abs(ha - hc) < rule.density.density)
            assertTrue("c は 2 段目が空: ${lastText(c)}", lastText(c).isNullOrEmpty())

            // 編集で変わり、削除で 1 つ前に戻る (b は履歴を持たないので、1 つ前が分からず空になる)
            runBlocking { other.edit(first, "直した本文") }
            awaitAdvancing { lastText(b) == "$otherName: 直した本文" }
            runBlocking { other.delete(first) }
            awaitAdvancing { lastText(b).isNullOrEmpty() }
            // a (履歴を持つ) に別の人が送ってから消すと、1 つ前 (自分の発言) に戻る
            val tmp = runBlocking { other.send(a, "すぐ消す", emptyList(), null).id }
            awaitAdvancing { lastText(a) == "$otherName: すぐ消す" }
            runBlocking { other.delete(tmp) }
            awaitAdvancing { lastText(a) == "あなた: 自分の発言です" }
        } finally {
            com.giracle.android.ui.home.HomeRowProbe.onCompose = null
        }
    }

    /** ホームの行に出る、下書きと、止まっている発言 (D-211)。見た目の確認用 */
    @Test fun homeDraftMark() = homeDraftMarkShot("20_home_draft_mark", "light")
    @Test fun homeDraftMarkDark() = homeDraftMarkShot("20_home_draft_mark_dark", "dark")

    private fun homeDraftMarkShot(name: String, theme: String) {
        assumeTrue(server != null)
        val (a, b, c, d) = listOf("a", "b", "c", "d").map { newChannel("0draft-$it") }
        val app = ApplicationProvider.getApplicationContext<GiracleApp>()
        com.giracle.android.ui.channel.Drafts.clear(app)
        app.graph.outbox.clear()
        app.graph.prefs.updateSettings { it.copy(theme = theme) }
        startApp()
        fun lastText(ch: String) = rule.onAllNodes(hasTestTag(TestTags.homeChannelLast(ch)), useUnmergedTree = true).fetchSemanticsNodes()
            .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        try {
            fun draft(ch: String, text: String) { com.giracle.android.ui.channel.Drafts.set(ch, text); com.giracle.android.ui.channel.Drafts.persist(app, ch) }
            val me = app.graph.prefs.userId
            fun stopped(ch: String, text: String, error: String) =
                runBlocking { app.graph.outbox.add(com.giracle.android.data.OutboxItem("s-$ch", ch, text, createdAt = System.currentTimeMillis(), error = error, userId = me)) }
            draft(a, "@<$me> 明日の集合は 10 時で")
            stopped(b, "資料を送りました。確認をお願いします", "本文が長すぎます")
            stopped(c, "今から行きます", com.giracle.android.data.Outbox.HELD_OLD)
            awaitAdvancing { lastText(a) == "下書き: @$adminUser 明日の集合は 10 時で" }
            awaitAdvancing { lastText(b)?.startsWith("送れませんでした: ") == true && lastText(c)?.startsWith("まだ送っていません: ") == true }
            waitTag(TestTags.homeChannel(d)); shot(name)
        } finally {
            com.giracle.android.ui.channel.Drafts.clear(app)
            app.graph.outbox.clear()
            app.graph.prefs.updateSettings { it.copy(theme = "system") }
        }
    }

    /**
     * ホームの行の、自分宛て (受信箱) の数のバッジ (D-107)。チャンネルごとに数が出て、ミュート中でも出て、既読にすると消える。
     * 受信箱の変化 1 回で、数の変わった行だけが組み直される (`HomeRowProbe` で数える)
     */
    @Test fun homeMentionBadge() {
        assumeTrue(server != null)
        val a = newChannel("0men-a")
        val b = newChannel("0men-b")
        val c = newChannel("0men-c")
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val otherName = "hm$suffix"
        val other = runBlocking {
            fixture.createInvite(otherName, 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp(otherName, "pass1234", otherName)
                api.signIn(otherName, "pass1234")
                listOf(a, b, c).forEach { api.joinChannel(it) }
            }
        }
        val admin = runBlocking { fixture.userList(length = 5, username = adminUser) }.first { it.name == adminUser }
        startApp()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        waitTag(TestTags.homeChannel(c))
        rule.waitUntil(10_000) { graph.ws.state.value == com.giracle.android.data.net.WsClient.State.Connected }
        // b はミュートする (ミュート中でも、自分宛ての数は出す)
        runBlocking { graph.store.setMuted(b, true) }
        waitFor(hasContentDescription("ミュート中"))
        val mine = "@<${admin.id}> "
        fun mentionsOf(ch: String) = graph.store.inbox.value.count { it.message.channelId == ch }
        fun badge(ch: String) = rule.onAllNodes(hasTestTag(TestTags.homeChannelMention(ch)), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.config
        fun badgeText(ch: String) = badge(ch)?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        fun badgeDesc(ch: String) = badge(ch)?.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("")

        runBlocking { other.send(a, mine + "1 件目", emptyList(), null) }
        awaitAdvancing(diag = { "inbox: ${graph.store.inbox.value.map { it.message.channelId }}" }) { mentionsOf(a) == 1 && badgeText(a) == "1" }
        // 受信箱の変化 1 回 (a に 2 件目) で、数の変わった a の行だけが組み直される
        val composed = java.util.concurrent.ConcurrentHashMap<String, Int>()
        com.giracle.android.ui.home.HomeRowProbe.onCompose = { id -> composed.merge(id, 1, Int::plus) }
        try {
            runBlocking { other.send(a, mine + "2 件目", emptyList(), null) }
            awaitAdvancing { mentionsOf(a) == 2 && badgeText(a) == "2" }
            rule.waitForIdle()
            println("HOME-RECOMPOSE 受信箱 +1: $composed")
            assertTrue("a の行は組み直される: $composed", (composed[a] ?: 0) >= 1)
            assertTrue("b・c の行は組み直されない: $composed", composed[b] == null && composed[c] == null)
        } finally {
            com.giracle.android.ui.home.HomeRowProbe.onCompose = null
        }
        assertEquals("自分宛て 2 件", badgeDesc(a))

        // ミュート中の b にも出る。c は何も無いので、バッジ (と点) が無い
        runBlocking { other.send(b, mine + "ミュート中", emptyList(), null) }
        awaitAdvancing { mentionsOf(b) == 1 && badgeText(b) == "1" }
        assertNull("c にはバッジが出ない", badge(c))
        shot("19_home_mention_badge")

        // 受信箱から 1 件を既読にすると、数が減る。全部消すとバッジが消える
        val first = graph.store.inbox.value.last { it.message.channelId == a }.message.id
        runBlocking { graph.store.readInbox(first) }
        awaitAdvancing { badgeText(a) == "1" }
        runBlocking { graph.store.clearInbox() }
        awaitAdvancing { badge(a) == null && badge(b) == null }
    }

    /** ふつうの長さの一覧はそのまま、とても長いものだけ畳み、その場で開く (D-160)。[p] は画像の名前の頭 */
    private fun longTextShots(p: String) {
        assumeTrue(server != null)
        val ch = newChannel("long")
        val admin = runBlocking { fixture.userList(length = 5, username = adminUser) }.first { it.name == adminUser }
        val list = "買うもの:\n・牛乳\n・卵\n・パン\n・りんご\n・米\n・洗剤"
        val shopping = send(ch, list)
        val long = send(ch, "@<${admin.id}> 長文の頭です\n" + (1..40).joinToString("\n") { "長文テスト $it 行目" } + "\n@<${admin.id}> 終わりのメンション")
        send(ch, "下の発言")

        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.expandLongText(long)); shot("08_long_text$p")
        rule.onNodeWithTag(TestTags.expandLongText(long)).performClick()
        rule.waitUntil(5_000) { exists(messageWithText("長文テスト 40 行目")) }
        shot("09_long_text_open$p")
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(shopping)))
        assertTrue(exists(messageWithText(list))); shot("09b_long_text_list$p")
    }

    @Test fun longText() = longTextShots("")
    @Test fun longTextFont2() { org.robolectric.RuntimeEnvironment.setFontScale(2f); longTextShots("_font2") }
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun longTextTwoPane() = longTextShots("_two_pane")

    /** 上を読んでいる間に届いた新着 (D-164)。「未読の始まりへ」と並ぶとき・単独のとき */
    private fun newBelowShots(p: String, theme: String = "light") {
        assumeTrue(server != null)
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.prefs.updateSettings { it.copy(theme = theme) }
        val ch = newChannel("below")
        // 60 件: 少ないと、動かした後に名前の行 (24dp) が一覧の上端に来て、上のバーの題名と押せる範囲が重なる (スクロール中の一時の位置)
        repeat(60) { send(ch, "既読 %02d".format(it)) }
        val suffix = System.nanoTime().toString().takeLast(8)
        val other = runBlocking {
            fixture.createInvite("nb$suffix", 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other4").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp("nb$suffix", "pass1234", "nb$suffix")
                api.signIn("nb$suffix", "pass1234")
                api.joinChannel(ch)
            }
        }
        fun arrive(n: Int) = runBlocking { (1..n).map { other.send(ch, "新着 %02d の本文".format(it), emptyList(), null).id }.last() }
        // 全部既読で開く (既読の時刻がサーバーに無いと、未読の始まりが分からず、並んだところを見られない)
        runBlocking { fixture.updateReadTime(ch, fixture.history(ch, fetchLength = 1).history.first().createdAt) }
        fun said(text: String) = hasTestTag(TestTags.CHANNEL_JUMP_LATEST) and androidx.compose.ui.test.hasContentDescription(text)
        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.SCREEN_CHANNEL)
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        awaitAdvancing { graph.store.history(ch).value.let { it.loaded && !it.fromCache } }
        advance(1_000)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(15)
        advance(500); shot("23_new_below_before$p")
        val last = arrive(12)
        awaitAdvancing { exists(said("最新へ。新着 12 件")) }
        shot("24_new_below_with_unread$p")
        // 最下部へ動くと消え、そこにいる間に届いても出ない
        click(TestTags.CHANNEL_JUMP_LATEST)
        waitTag(TestTags.message(last)); waitGone(TestTags.CHANNEL_JUMP_LATEST)
        repeat(3) {
            val id = arrive(1)
            waitTag(TestTags.message(id)); advance(1_000)
        }
        assertTrue("最下部にいるのに出ている", !exists(hasTestTag(TestTags.CHANNEL_JUMP_LATEST)))
    }

    @Test fun newBelow() = newBelowShots("")
    @Test fun newBelowDark() = newBelowShots("_dark", "dark")
    @Test fun newBelowFont2() { org.robolectric.RuntimeEnvironment.setFontScale(2f); newBelowShots("_font2") }
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun newBelowTwoPane() = newBelowShots("_two_pane")

    /** 本文の一部を選ぶ窓 (D-163)。長押しのメニューと、短い本文・選んだところ・長い本文 */
    private fun selectTextShots(p: String, theme: String = "light") {
        assumeTrue(server != null)
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.prefs.updateSettings { it.copy(theme = theme) }
        val ch = newChannel("select")
        val admin = runBlocking { fixture.userList(length = 5, username = adminUser) }.first { it.name == adminUser }
        val long = send(ch, (1..60).joinToString("\n") { "長文テスト $it 行目" })
        val short = send(ch, "@<${admin.id}> 集合は 渋谷区神南1-2-3、電話は 03-1234-5678 です。`npm install` も先に")

        startApp()
        click(TestTags.homeChannel(ch))
        fun open(id: String) {
            waitTag(TestTags.message(id))
            rule.onNodeWithTag(TestTags.message(id)).performSemanticsAction(SemanticsActions.OnLongClick)
            waitTag(TestTags.MESSAGE_ACTIONS)
        }
        open(short); shot("20_select_menu$p")
        click(TestTags.MESSAGE_ACTIONS_SELECT_TEXT)
        waitTag(TestTags.SELECT_TEXT_BODY)
        rule.onNodeWithTag(TestTags.SELECT_TEXT_BODY).performTouchInput { longClick(center) }
        shot("21_select_short$p")
        rule.onNodeWithText("閉じる").performClick()
        waitGone(TestTags.SELECT_TEXT)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(long)))
        open(long); click(TestTags.MESSAGE_ACTIONS_SELECT_TEXT)
        waitTag(TestTags.SELECT_TEXT_BODY); shot("22_select_long$p")
    }

    @Test fun selectText() = selectTextShots("")
    @Test fun selectTextDark() = selectTextShots("_dark", "dark")
    @Test fun selectTextFont2() { org.robolectric.RuntimeEnvironment.setFontScale(2f); selectTextShots("_font2") }
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun selectTextTwoPane() = selectTextShots("_two_pane")

    /** 入室の知らせ (システムメッセージ) の行。名前と本文が 1 つの流れで読めること。端末の文字が 1.0 と 2.0 の両方で描く (D-106) */
    private fun systemMessageShot(fontScale: Float, name: String) {
        assumeTrue(server != null)
        org.robolectric.RuntimeEnvironment.setFontScale(fontScale)
        val ch = newChannel("sysmsg")
        val m = send(ch, "入室の知らせの下の本文です")

        startApp()
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(m)); shot(name)
        // 名前のリンクを押すと、その利用者のシートが開く (onUserClick が対象の id で呼ばれる)
        val sys = runBlocking { fixture.history(ch) }.history.first { it.isSystemMessage }
        waitTag(TestTags.systemMessage(sys.id))
        rule.onNodeWithTag(TestTags.systemMessage(sys.id)).performFirstLinkClick()
        waitTag(TestTags.USER_SHEET)
    }

    @Test fun systemMessageFont1() = systemMessageShot(1f, "12_sysmsg_font1")
    @Test fun systemMessageFont2() = systemMessageShot(2f, "13_sysmsg_font2")

    /**
     * 大きい文字・暗い配色で、主な画面を一通り描く (D-149)。e2e の accessibilityScan (ATF) は切れ・重なりを見ないので、ここで画面を目で見る。
     * 端末の文字の大きさ [fontScale]、アプリの配色 [theme]
     */
    private fun a11yWalk(fontScale: Float, theme: String, prefix: String) {
        assumeTrue(server != null)
        org.robolectric.RuntimeEnvironment.setFontScale(fontScale)
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.prefs.updateSettings { it.copy(theme = theme) }
        val ch = newChannel("a11y")
        val m = send(ch, "大きい文字の確認です。長めの本文が折り返しても切れないか見ます")
        send(ch, "続けて送った短い行")
        runBlocking { fixture.react(m, ch, "thumbsup") }

        startApp()
        waitTag(TestTags.homeChannel(ch)); shot("${prefix}_01_home")
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(m)); shot("${prefix}_02_channel")
        rule.onNodeWithTag(TestTags.message(m)).performSemanticsAction(SemanticsActions.OnLongClick)
        waitTag(TestTags.MESSAGE_ACTIONS); shot("${prefix}_03_actions")
        click(TestTags.MESSAGE_ACTIONS_EMOJI_PICKER)
        waitTag(TestTags.EMOJI_PICKER); shot("${prefix}_04_emoji")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_INBOX); waitTag(TestTags.SCREEN_INBOX); shot("${prefix}_05_inbox")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_MANAGE_SERVER); waitTag(TestTags.SCREEN_MANAGE_SERVER); shot("${prefix}_06_manage")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_SETTINGS); waitTag(TestTags.SCREEN_SETTINGS); shot("${prefix}_07_settings")
        listOf("表示", "チャット", "通知", "セッション", "Bot", "このアプリ").forEachIndexed { i, tab ->
            runCatching {
                rule.onNode(hasText(tab) and hasClickAction()).performScrollTo().performClick()
                rule.waitForIdle(); shot("${prefix}_08_settings_$i")
            }.onFailure { println("A11Y-WALK $prefix: タブ $tab を押せない: ${it.message?.take(120)}") }
        }
    }

    @Test fun a11yWalkFont2() = a11yWalk(2f, "light", "a11y_font2")
    @Test fun a11yWalkDark() = a11yWalk(1f, "dark", "a11y_dark")

    /** 端末の文字の大きさを 2.0 にしても、アプリの設定が 100% なら端末と同じ (非線形の) 拡大で、はみ出し・切れが無いか (#202、D-104) */
    @Test fun deviceFontScale() {
        assumeTrue(server != null)
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        val ch = newChannel("fontscale")
        val m = send(ch, "端末の文字の大きさを 2.0 にした表示です。長めの本文が折り返しても切れないか確かめます")
        runBlocking { fixture.react(m, ch, "thumbsup") }

        startApp()
        waitTag(TestTags.homeChannel(ch)); shot("10_font2_home")
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(m)); shot("11_font2_channel")
    }

    /**
     * 新しい版の知らせ (#282、D-146)。Root がどの画面でも一番上 (上の帯よりも上) に 1 つだけ出す。
     * ホーム・チャンネル・設定で、明るい・暗いの両方で撮る
     */
    private fun updateNoticeShot(theme: String, suffix: String) {
        assumeTrue(server != null)
        val ch = newChannel("update")
        val m = send(ch, "新しい版の知らせの位置の確認")
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.prefs.updateSettings { it.copy(theme = theme) }

        startApp(updateNotice = NewVersion("9.9.9", "https://github.com/1an28/giracle-frontend-kotlin/releases/tag/v9.9.9"))
        waitTag(TestTags.homeChannel(ch))
        fun assertNoticeOnTop(screenTag: String) {
            val notice = rule.onNodeWithTag(TestTags.HOME_UPDATE_NOTICE).fetchSemanticsNode().boundsInRoot
            val screen = rule.onNodeWithTag(screenTag).fetchSemanticsNode().boundsInRoot
            assertTrue("知らせ $notice が画面 $screen より上にある", notice.bottom <= screen.top + 0.5f)
            assertTrue("知らせの高さが 48dp 以上 ($notice)", notice.height >= with(rule.density) { 48.dp.toPx() } - 0.5f)
            assertEquals("知らせは 1 つだけ", 1, rule.onAllNodes(hasTestTag(TestTags.HOME_UPDATE_NOTICE)).fetchSemanticsNodes().size)
        }
        waitTag(TestTags.HOME_UPDATE_NOTICE); assertNoticeOnTop(TestTags.SCREEN_HOME); shot("15_update_home_$suffix")
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(m)); assertNoticeOnTop(TestTags.SCREEN_CHANNEL); shot("16_update_channel_$suffix")
        back(TestTags.SCREEN_HOME)
        click(TestTags.HOME_SETTINGS); waitTag(TestTags.SCREEN_SETTINGS); assertNoticeOnTop(TestTags.SCREEN_SETTINGS)
        shot("16b_update_settings_$suffix")
    }

    @Test fun updateNoticeLight() = updateNoticeShot("light", "light")
    @Test fun updateNoticeDark() = updateNoticeShot("dark", "dark")

    /** 知らせの Composable そのもの (リンクあり・なし) を、明るい・暗いで並べて撮る (#282、D-146)。サーバーは要らない */
    @Test fun updateNoticeBarVariants() {
        val link = NewVersion("9.9.9", "https://github.com/1an28/giracle-frontend-kotlin/releases/tag/v9.9.9")
        val noLink = NewVersion("10.0.0", null)
        rule.setContent {
            androidx.compose.foundation.layout.Column {
                for (theme in listOf("light", "dark")) {
                    com.giracle.android.ui.theme.GiracleTheme(theme = theme) {
                        androidx.compose.material3.Surface {
                            androidx.compose.foundation.layout.Column(Modifier.padding(vertical = 8.dp)) {
                                UpdateNoticeBar(link, "bar.link.$theme", "bar.link.dismiss.$theme", {}, {})
                                androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                                UpdateNoticeBar(noLink, "bar.nolink.$theme", "bar.nolink.dismiss.$theme", {}, {})
                            }
                        }
                    }
                }
            }
        }
        waitTag("bar.nolink.dark")
        // リンクの無いときは 2 行目 (押すと開く案内) を出さない
        // (押せる行は中の文字をまとめて持つので、まとめる前の木で探す)
        fun hint(tag: String) = rule.onAllNodes(hasText("押すとリリースのページを開きます") and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
        assertTrue(hint("bar.link.light") && hint("bar.link.dark"))
        assertTrue(!hint("bar.nolink.light") && !hint("bar.nolink.dark"))
        shot("17_update_bar_variants")
    }

    /** 幅の広い画面では、ホームとチャンネルを左右に並べる (#29) */
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun tabletTwoPane() {
        assumeTrue(server != null)
        val ch = newChannel("tablet")
        val msg = send(ch, "タブレットの 2 ペイン表示の確認")

        // 新しい版の知らせは、2 ペインでも画面の一番上に 1 つだけ出す (D-146)
        startApp(updateNotice = NewVersion("9.9.9", "https://github.com/1an28/giracle-frontend-kotlin/releases/tag/v9.9.9"))
        waitTag(TestTags.TWO_PANE_EMPTY)
        waitTag(TestTags.homeChannel(ch)); shot("10_tablet_home")
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(msg))
        // チャンネルを開いても、左のホームは出たまま
        assertTrue(exists(hasTestTag(TestTags.SCREEN_HOME)))
        assertEquals(1, rule.onAllNodes(hasTestTag(TestTags.HOME_UPDATE_NOTICE)).fetchSemanticsNodes().size)
        val notice = rule.onNodeWithTag(TestTags.HOME_UPDATE_NOTICE).fetchSemanticsNode().boundsInRoot
        val home = rule.onNodeWithTag(TestTags.SCREEN_HOME).fetchSemanticsNode().boundsInRoot
        assertTrue("知らせ $notice が左右の両方にまたがる (画面の幅いっぱい)", notice.bottom <= home.top + 0.5f && notice.width > home.width * 2)
        shot("11_tablet_channel")
        back(TestTags.TWO_PANE_EMPTY)
    }

    /**
     * 1 ペインと 2 ペインが切り替わっても (回転・折りたたみの開閉)、チャンネルの表示位置が保たれる (#39、D-032)。
     * 画面の幅だけを変えて、同じ画面のまま切り替える。
     */
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun twoPaneKeepsScrollPosition() {
        assumeTrue(server != null)
        val ch = newChannel("pane")
        // 3 行にして 1 件の高さを増やす。1 行だと、読み込んだ 30 件のほとんどが開いた直後の画面に収まり、
        // 下の old が描かれてしまう (#111 の live で確かめた)
        val ids = (1..40).map { send(ch, "表示位置の確認 $it\n2 行目\n3 行目") }
        // 古いほう。開いた直後 (最新が見える位置) には描かれないが、最初に読み込む 30 件 (ids[10]〜) には入っている。
        // 30 件より古いもの (以前は ids[4]) を使うと、古い側の続きの読み込みが間に合わずに端に着き、
        // performScrollToNode が見つけられずに落ちることがあった (#88)。そのため、続きの読み込みを待つのは、ここまで動かした後にする
        val old = ids[12]
        val size = mutableStateOf(androidx.compose.ui.unit.DpSize(1024.dp, 768.dp))

        startApp(size)
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(ids.last()))
        assertTrue("開いた直後に古いメッセージが描かれている (確認の前提が崩れた)", !exists(hasTestTag(TestTags.message(old))))
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(old)))
        // 古い側の続きが届くまで待ってから撮る。届く前は、読み込んだ中でいちばん古い行に見出し (送信者の名前) が付いて上のバーのすぐ下に来て、
        // 押せる範囲の検査がたまに落ちた (#298)
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        awaitAdvancing { graph.store.history(ch).value.messages.any { it.id == ids.first() } }
        waitTag(TestTags.message(old)); shot("12_pane_wide_scrolled")

        // 狭くする (1 ペイン): チャンネルだけが出て、表示位置はそのまま
        // 高さは画面 (768dp) に収める。はみ出すと DeviceConfigurationOverride.ForcedSize が密度を下げて縮めるため、
        // 押せる範囲の検査で 40dp のボタンが 38dp に見えてしまう (#68)
        size.value = androidx.compose.ui.unit.DpSize(400.dp, 760.dp)
        rule.waitForIdle()
        assertTrue("1 ペインに切り替えるとホームが出たまま", !exists(hasTestTag(TestTags.SCREEN_HOME)))
        assertTrue("1 ペインに切り替えると表示位置が戻った", exists(hasTestTag(TestTags.message(old))))
        shot("13_pane_narrow_kept")

        // 広げ直す (2 ペイン): ホームが並び、表示位置はそのまま
        size.value = androidx.compose.ui.unit.DpSize(1024.dp, 768.dp)
        rule.waitForIdle()
        waitTag(TestTags.SCREEN_HOME)
        assertTrue("2 ペインに戻すと表示位置が戻った", exists(hasTestTag(TestTags.message(old))))
        shot("14_pane_wide_kept")
    }

    /**
     * 新着を受け取った後につなぎ直し (履歴が「キャッシュから」になる)、そのチャンネルを開くと未読の丸が消える (#153)。
     * キャッシュに新着が既に入っていると、取り直しても一覧の先頭が変わらない。そのとき既読にし損ねて丸が残っていた
     */
    @Test fun unreadClearsAfterReconnect() {
        assumeTrue(server != null)
        val ch = newChannel("unread")
        send(ch, "自分のメッセージ")
        // 別の人を用意する (アプリと同じ管理者が送ると、自分の送信なので未読にならない)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val other = runBlocking {
            fixture.createInvite("ur$suffix", 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp("ur$suffix", "pass1234", "ur$suffix")
                api.signIn("ur$suffix", "pass1234")
                api.joinChannel(ch)
            }
        }
        startApp()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        val rec = WsRecorder(graph).also { recorders += it }
        // 一度開いて履歴を読み込み、ホームへ戻る
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.SCREEN_CHANNEL)
        rule.waitUntil(10_000) { graph.store.history(ch).value.loaded }
        rule.waitUntil(10_000) { graph.ws.state.value == com.giracle.android.data.net.WsClient.State.Connected }
        // 開いたので既読の時刻がサーバーに届く (届かないと、サーバーは未読と判定しない)
        awaitAdvancing { runBlocking { graph.api.readTimes() }.any { it.channelId == ch } }
        back(TestTags.SCREEN_HOME)
        // ホームにいる間に、別の人が送る (WebSocket で届き、履歴にも入り、未読になる)
        val latest = runBlocking { other.send(ch, "ホームにいる間の新着", emptyList(), null).id }
        rec.note("other が送った id=$latest ch=$ch")
        awaitAdvancing(diag = { unreadDiag(graph, rec, other, ch, latest) }) {
            graph.store.hasNew.value[ch] == true && graph.store.history(ch).value.messages.any { it.id == latest }
        }
        // つなぎ直す (背面から戻ったときなど)。開いていないチャンネルの履歴は「キャッシュから」になる
        runBlocking { graph.store.resync() }
        assertTrue(graph.store.history(ch).value.fromCache)
        assertTrue(graph.store.hasNew.value[ch] == true)
        // 開くと、取り直した後に既読になり、丸が消える
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.message(latest))
        awaitAdvancing { !graph.store.history(ch).value.fromCache }
        awaitAdvancing { graph.store.hasNew.value[ch] != true }
        back(TestTags.SCREEN_HOME)
        // サーバーでも既読になっている (次につなぎ直したときに丸が戻らない)
        awaitAdvancing { runBlocking { graph.api.hasNew()[ch] } != true }
    }

    /** [unreadClearsAfterReconnect] が新着を待ちきれなかったときの手がかり (#183) */
    private fun unreadDiag(graph: AppGraph, rec: WsRecorder, other: GiracleApi, ch: String, latest: String): String {
        val store = graph.store
        val h = store.history(ch).value
        val onServer = runCatching {
            runBlocking { other.history(ch, fetchLength = 5, direction = "older") }.history.map { it.id }
        }.getOrElse { "取得に失敗: $it" }
        return listOf(
            "待っていた id=$latest ch=$ch",
            "ws.state=${graph.ws.state.value} reconnects=${graph.ws.reconnects.value} store=${System.identityHashCode(store)}",
            "currentChannelId=${store.currentChannelId} appInForeground=${store.appInForeground}",
            "hasNew[ch]=${store.hasNew.value[ch]} hasNew=${store.hasNew.value}",
            "history: loaded=${h.loaded} atEnd=${h.atEnd} fromCache=${h.fromCache} version=${h.version} ids(新しい順 10 件)=${h.messages.take(10).map { it.id }}",
            "サーバーの履歴 (other から、新しい順 5 件)=$onServer",
            rec.dump(),
        ).joinToString("\n")
    }

    /**
     * 未読が多いチャンネルを開くと、未読の始まりへ位置を合わせる。最新を見ていないので、既読にしない (#153 のレビュー)
     */
    @Test fun manyUnreadStaysUnreadUntilBottom() {
        assumeTrue(server != null)
        val ch = newChannel("many")
        send(ch, "自分のメッセージ")
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val other = runBlocking {
            fixture.createInvite("um$suffix", 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other2").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp("um$suffix", "pass1234", "um$suffix")
                api.signIn("um$suffix", "pass1234")
                api.joinChannel(ch)
            }
        }
        startApp()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        // 既読の時刻をサーバーに作る (開いて最新を見る)
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.SCREEN_CHANNEL)
        awaitAdvancing { runBlocking { graph.api.readTimes() }.any { it.channelId == ch } }
        back(TestTags.SCREEN_HOME)
        // 未読を画面より多く送り、つなぎ直す (履歴は「キャッシュから」になり、開くと取り直してから未読の始まりへ位置を合わせる)
        // 28 件: 20 件だと一覧の全部 (24 行) が画面に入り、最新が見えて既読になることがある。1 回に取る 30 件は超えないようにする (D-162)
        val newest = runBlocking { (1..28).map { other.send(ch, "未読 ${'$'}it", emptyList(), null).id }.last() }
        awaitAdvancing { graph.store.hasNew.value[ch] == true }
        runBlocking { graph.store.resync() }
        click(TestTags.homeChannel(ch))
        waitTag(TestTags.SCREEN_CHANNEL)
        awaitAdvancing { graph.store.history(ch).value.let { it.loaded && !it.fromCache } }
        advance(2_000)
        rule.onNodeWithTag(TestTags.message(newest)).assertIsNotDisplayed() // 前提: 最新は画面の外 (崩れたら件数を増やす)
        assertTrue("最新を見ていないのに既読になった", graph.store.hasNew.value[ch] == true)
        assertTrue("最新を見ていないのにサーバーで既読になった", runBlocking { graph.api.hasNew()[ch] } == true)
        // 最新まで動かすと既読になる
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(0)
        awaitAdvancing { graph.store.hasNew.value[ch] != true }
        awaitAdvancing { runBlocking { graph.api.hasNew()[ch] } != true }
    }

    /**
     * 「未読の始まりへ」のボタン (C-5、D-049・D-150)。出る・出ない・押すと跳ぶを、未読の始まりが読み込んだ範囲の外にあるとき
     * (通知から最新のメッセージへ飛んだ後) と、範囲の中にあるとき (上へ読み進めた後) で確かめる
     */
    @Test fun jumpToUnreadButton() {
        assumeTrue(server != null)
        val ch = newChannel("unread")
        repeat(40) { send(ch, "既読 %02d".format(it)) }
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val other = runBlocking {
            fixture.createInvite("ju$suffix", 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other3").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp("ju$suffix", "pass1234", "ju$suffix")
                api.signIn("ju$suffix", "pass1234")
                api.joinChannel(ch)
            }
        }
        // 既読の時刻をサーバーに作り、一度に読み込む数 (30 件) の 3 倍より多い未読を送ってから起動する
        // (飛んだ先の周りと、画面の高さで続けて読み込む古い側を足しても、未読の始まりに届かないように)
        // (先に画面で開くと、届いた未読がすべて手元の一覧に足され、範囲の外が生まれない)
        runBlocking { fixture.updateReadTime(ch, fixture.history(ch, fetchLength = 1).history.first().createdAt) }
        val unread = runBlocking { (0 until 100).map { other.send(ch, "未読 %03d".format(it), emptyList(), null).id } }
        val open = mutableStateOf<Pair<String, String?>?>(null)
        startApp(pendingOpen = open)
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        waitTag(TestTags.homeChannel(ch))
        // 通知から最新の未読へ飛ぶ: 読み込むのは最新の周りだけで、未読の始まりは範囲の外 (古い側) にある。
        // 先に既読の時刻の前後を読み込んでおき、飛ぶ前にそれが一瞬出る順 (CI で起きた順) にする。そこで見えた未読の始まりは、見たことに数えない
        runBlocking { graph.store.openChannel(ch) }
        rule.runOnIdle { open.value = ch to unread.last() }
        waitTag(TestTags.message(unread.last()))
        awaitAdvancing(diag = {
            val h = graph.store.history(ch).value
            "history: atTop=${h.atTop} atEnd=${h.atEnd} fromCache=${h.fromCache} size=${h.messages.size} 古い端=${h.messages.lastOrNull()?.content} " +
                "未読の始まりを含む=${h.messages.any { it.id == unread.first() }} before=${graph.store.readTimesBefore.value[ch]} 古い端の時刻=${h.messages.lastOrNull()?.createdAt}\n" +
                "GiracleUnread=${org.robolectric.shadows.ShadowLog.getLogsForTag("GiracleUnread").map { it.msg }}"
        }) { graph.store.history(ch).value.messages.none { it.id == unread.first() } && exists(hasTestTag(TestTags.CHANNEL_JUMP_UNREAD)) }
        shot("16_jump_unread_out_of_window")
        // 押すと、既読の時刻の前後を読み込み直して、未読の始まりへ跳ぶ。見えたらボタンは消える
        click(TestTags.CHANNEL_JUMP_UNREAD)
        awaitAdvancing { exists(hasTestTag(TestTags.message(unread.first()))) }
        rule.onNodeWithTag(TestTags.message(unread.first())).assertIsDisplayed()
        waitGone(TestTags.CHANNEL_JUMP_UNREAD)
        // 跳んだ先には新着線がある (最新側を読み込んでいなくても。#287)
        rule.onNodeWithTag(TestTags.CHANNEL_NEW_LINE).assertIsDisplayed()
        shot("16b_jump_unread_landed")
        // 上 (古い側) へ読み進めて未読の始まりを下に隠すと出る。押すと戻る
        val msgs = graph.store.history(ch).value
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(msgs.messages.size + (if (msgs.atEnd) 0 else 1))
        awaitAdvancing { exists(hasTestTag(TestTags.CHANNEL_JUMP_UNREAD)) }
        click(TestTags.CHANNEL_JUMP_UNREAD)
        awaitAdvancing { exists(hasTestTag(TestTags.message(unread.first()))) }
        rule.onNodeWithTag(TestTags.message(unread.first())).assertIsDisplayed()
        waitGone(TestTags.CHANNEL_JUMP_UNREAD)
        // 見た後に下 (新しい側) へ読み進めて未読の始まりが上に隠れても、出さない (D-049)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(0)
        advance(500)
        assertTrue("見た後に下へ読み進めたのに「未読の始まりへ」が出ている", !exists(hasTestTag(TestTags.CHANNEL_JUMP_UNREAD)))
    }

    /**
     * 未読が一度に読み込む数 (新しい側 30 件) より多いチャンネルを開いた直後も、未読の始まりの上に新着線が出る (#287)。
     * 最新側をまだ読み込んでいない (atEnd が false) と、線を引いていなかった
     */
    @Test fun newLineWithManyUnread() {
        assumeTrue(server != null)
        val ch = newChannel("newline")
        repeat(5) { send(ch, "既読 %02d".format(it)) }
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val other = runBlocking {
            fixture.createInvite("nl$suffix", 1)
            val prefs = Prefs(ApplicationProvider.getApplicationContext(), "ui-other4").apply { clearSession() }
            GiracleApi(buildOkHttp(prefs, null), Endpoint.parse(server!!)!!).also { api ->
                api.signUp("nl$suffix", "pass1234", "nl$suffix")
                api.signIn("nl$suffix", "pass1234")
                api.joinChannel(ch)
            }
        }
        // 既読の時刻をサーバーに作り、30 件より多い未読を送ってから起動する (jumpToUnreadButton と同じ理由)
        runBlocking { fixture.updateReadTime(ch, fixture.history(ch, fetchLength = 1).history.first().createdAt) }
        val unread = runBlocking { (0 until 40).map { other.send(ch, "未読 %02d".format(it), emptyList(), null).id } }
        startApp()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        click(TestTags.homeChannel(ch))
        awaitAdvancing { exists(hasTestTag(TestTags.message(unread.first()))) }
        assertTrue("最新側まで読み込んでいる (この確かめの前提が崩れた)", !graph.store.history(ch).value.atEnd)
        awaitAdvancing { exists(hasTestTag(TestTags.CHANNEL_NEW_LINE)) }
        rule.onNodeWithTag(TestTags.CHANNEL_NEW_LINE).assertIsDisplayed()
        rule.onNodeWithTag(TestTags.message(unread.first())).assertIsDisplayed()
        shot("17_new_line_many_unread")
        // 自分が送ると既読になり、線は消える (自分の発言の上に移らない)
        val typed = "新着線の確かめからの送信"
        click(TestTags.COMPOSER_INPUT)
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput(typed)
        click(TestTags.COMPOSER_SEND)
        awaitAdvancing { exists(messageWithText(typed)) }
        assertTrue("送った後に新着線が残っている", !exists(hasTestTag(TestTags.CHANNEL_NEW_LINE)))
    }

    @Test fun login() {
        assumeTrue(server != null)
        val app = ApplicationProvider.getApplicationContext<GiracleApp>()
        app.graph.prefs.serverUrl = server
        rule.setContent { Root(app.graph, mutableStateOf(null)) }
        waitTag(TestTags.LOGIN_SUBMIT); shot("00_login")
        // パスワードは伏せ字で出る (#167 で入力欄の作りを替えた。伏せ方が変わっていないかを画面で見る)
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performTextInput("secret")
        rule.waitUntil(5_000) { rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text?.length == 6 }
        // パスワードマネージャの自動入力が、この欄をパスワードとして扱えるか
        val pw = rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).fetchSemanticsNode().config
        assertTrue("Password の意味付けが無い", SemanticsProperties.Password in pw)
        assertTrue("ContentType が Password でない: ${pw.getOrNull(SemanticsProperties.ContentType)}", pw.getOrNull(SemanticsProperties.ContentType) == androidx.compose.ui.autofill.ContentType.Password)
        shot("00b_login_password")
    }

    /** 設定の「表示」のスライダー (#167 で非推奨の API から移した所) */
    @Test fun settingsDisplaySliders() {
        assumeTrue(server != null)
        startApp()
        click(TestTags.HOME_SETTINGS); waitTag(TestTags.SCREEN_SETTINGS)
        rule.onNode(hasText("表示") and hasClickAction()).performClick()
        waitFor(hasText("メッセージの間隔", substring = true)); shot("15_settings_display")
        // パスワード変更のダイアログは、Robolectric では開くと待ち合わせが終わらず撮れない (#167 で試した)。同じ部品はログイン画面 (00b) で見る
    }
}
