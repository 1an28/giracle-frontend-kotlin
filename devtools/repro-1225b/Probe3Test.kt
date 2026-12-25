package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Message
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.Root
import com.giracle.android.ui.Screen
import com.giracle.android.ui.common.TestTags
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private fun at3(i: Int) = java.time.Instant.parse("2026-12-20T00:00:00Z").plusSeconds(i * 10L).toString()

/** 上に別の画面を重ねて戻ったとき、離れる前の所から続く (D-178)。偽のサーバーで、アプリ全体 (Root) を操作する */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class Probe3Test {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val store get() = graph.store
    private val server = MockWebServer()
    private val open = mutableStateOf<Pair<String, String?>?>(null)
    /** チャンネル c0 の発言 (古い順) */
    @Volatile private var stored = listOf<Message>()
    @Volatile private var readUntil = ""
    @Volatile private var inbox = "[]"
    /** 届いた検索の (語, ページ) */
    private val searches = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String?>>()
    @Volatile private var searchDelayMs = 0L

    private fun search(request: RecordedRequest): MockResponse {
        val word = request.url.queryParameter("content"); val page = request.url.queryParameter("loadIndex")
        searches += word to page
        val hits = stored.reversed().filter { word == null || word in it.content }.drop((page!!.toInt() - 1) * 30).take(30)
        return ok(hits.joinToString(",", "[", "]") { """{"id":"${it.id}","channelId":"c0","userId":"u2","content":"${it.content.replace("\n", " ")}","createdAt":"${it.createdAt}"}""" })
            .newBuilder().headersDelay(searchDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
    }
    private fun openSearch(word: String) {
        click(TestTags.HOME_SEARCH)
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextInput(word); settle()
    }
    private fun word() = rule.onNodeWithTag(TestTags.SEARCH_INPUT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
    private fun list() = rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(TestTags.SCREEN_SEARCH)))
    /** 返信 (番号 → 返信先の番号) */
    private var quotes = emptyMap<Int, Int>()

    @After fun tearDown() = server.close()

    private fun msg(i: Int) = Message(id = "m$i", channelId = "c0", userId = "u2", content = "発言 $i\n2 行目", createdAt = at3(i), replyingMessageId = quotes[i]?.let { "m$it" })
    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private fun json(m: Message) =
        """{"id":"${m.id}","channelId":"c0","userId":"u2","content":"${m.content.replace("\n", "\\n")}","replyingMessageId":${m.replyingMessageId?.let { "\"$it\"" }},"createdAt":"${m.createdAt}"}"""

    private fun history(request: RecordedRequest): MockResponse {
        val all = if (request.url.encodedPath.endsWith("/c0")) stored else emptyList()
        val q = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        fun str(k: String) = q[k]?.jsonPrimitive?.contentOrNull
        val from = str("messageIdFrom")?.let { id -> all.firstOrNull { it.id == id }?.createdAt ?: return MockResponse.Builder().code(404).build() } ?: str("messageTimeFrom")
        val list = if (str("fetchDirection") == "newer") all.filter { from == null || it.createdAt >= from }.take(30)
        else all.filter { from == null || it.createdAt <= from }.takeLast(30)
        val json = list.reversed().joinToString(",", transform = ::json)
        return ok("""{"history":[$json],"atTop":${list.firstOrNull() == all.firstOrNull()},"atEnd":${list.lastOrNull() == all.lastOrNull()}}""")
    }

    /** [n] 件の発言があり [read] まで既読の c0 と、ほか 39 個のチャンネルがあるアプリを始める */
    private fun start(n: Int = 120, read: Int = n - 1, content: (@androidx.compose.runtime.Composable () -> Unit) -> Unit = { rule.setContent(it) }, size: androidx.compose.runtime.State<DpSize>? = null) {
        stored = (0 until n).map(::msg); readUntil = at3(read)
        val chs = (0 until 40).joinToString(",") { """{"id":"c$it","name":"ch${"%02d".format(it)}"}""" }
        val joins = (0 until 40).joinToString(",") { """{"userId":"u1","channelId":"c$it"}""" }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val p = request.url.encodedPath) {
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
                "/api/user/sign-in" -> ok("""{"userId":"u1"}""")
                "/api/user/info/u1" -> ok("""{"id":"u1","name":"me","ChannelJoin":[$joins]}""")
                "/api/user/info/u2" -> ok("""{"id":"u2","name":"alice"}""")
                "/api/message/inbox" -> ok(inbox)
                "/api/message/search" -> search(request)
                "/api/server/config", "/api/message/get-new" -> ok("{}")
                "/api/channel/list" -> ok("[$chs]")
                "/api/message/read-time/get" -> ok("""[{"channelId":"c0","readTime":"$readUntil"}]""")
                else -> stored.firstOrNull { p == "/api/message/${it.id}" }?.let { ok(json(it)) } ?: if ("get-history" in p) history(request) else ok("[]")
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        graph.prefs.lastChannelId = null
        graph.setForeground(true)
        kotlinx.coroutines.runBlocking { graph.signIn("me", "pass") }
        content {
            if (size == null) Root(graph, open) else DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) { Root(graph, open) }
        }
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        settle()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what が出ない" }; step() }
    }
    private fun click(tag: String) { rule.onNodeWithTag(tag).performClick(); settle() }
    private fun press(label: String) { rule.onNodeWithContentDescription(label).performClick(); settle() }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle() }
    private fun openC0(messageId: String? = null) { rule.runOnIdle { open.value = "c0" to messageId }; waitFor("c0 の一覧") { shown().isNotEmpty() }; settle() }
    private fun info() { press("チャンネル情報"); assertTrue(exists(TestTags.SCREEN_CHANNEL_SETTINGS)) }
    private fun scrollTo(id: String) {
        repeat(6) { if (store.history("c0").value.messages.none { it.id == id }) { rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(store.history("c0").value.messages.last().id))); settle() } }
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message(id))); settle()
    }
    /** 画面に出ている発言と、その上端の位置 */
    private fun shown(): Map<String, Float> = (stored.map { it.id }).mapNotNull { id ->
        rule.onAllNodesWithTag(TestTags.message(id)).fetchSemanticsNodes().firstOrNull()?.let { id to it.positionInRoot.y }
    }.toMap()
    private fun arrive(vararg i: Int) = rule.runOnIdle { i.forEach { stored = stored + msg(it); store.addMessage(msg(it)) } }
    private fun latest() = rule.onAllNodesWithTag(TestTags.CHANNEL_JUMP_LATEST).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")


    private fun ws(j: String) = kotlinx.coroutines.runBlocking { store.handle(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.model.WsFrame.serializer(), j)) }
    private fun row(id: String): String = buildString {
        fun go(n: androidx.compose.ui.semantics.SemanticsNode) { n.config.getOrNull(SemanticsProperties.Text)?.forEach { t -> val x = t.text.replace('\n', ' '); if (Regex("発言 (10|115) |直した|読み込み中").containsMatchIn(x)) append("[$x] ") }; n.children.forEach(::go) }
        if (id == "m118") go(rule.onAllNodes(androidx.compose.ui.test.isRoot(), useUnmergedTree = true).fetchSemanticsNodes().first())
    }
    @Test fun quote() {
        quotes = mapOf(118 to 10, 117 to 115)
        start(); openC0()
        println("QUOTE 初め 遠い=${row("m118")} 近い=${row("m117")}")
        for (n in listOf(10, 115)) ws("""{"signal":"message::UpdateMessage","data":{"id":"m$n","channelId":"c0","userId":"u2","content":"直した $n","isEdited":true,"createdAt":"${at3(n)}"}}""")
        stored = stored.map { if (it.id == "m10" || it.id == "m115") it.copy(content = "直した") else it }
        settle(); println("QUOTE 編集後 遠い=${row("m118")} 近い=${row("m117")}")
        stored = stored.filterNot { it.id == "m10" || it.id == "m115" }
        for (n in listOf(10, 115)) ws("""{"signal":"message::MessageDeleted","data":{"messageId":"m$n","channelId":"c0"}}""")
        settle(); println("QUOTE 削除後 遠い=${row("m118")} 近い=${row("m117")}")
        back(); openC0(); println("QUOTE 開き直し 遠い=${row("m118")} 近い=${row("m117")}")
    }
}
