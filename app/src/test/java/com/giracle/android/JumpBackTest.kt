package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 引用から跳んだ後、読んでいた所へ戻れる (D-182)。偽のサーバー (履歴だけに答える) で画面を開き、リンクを押したときと同じ道で跳ぶ */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class JumpBackTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    @Volatile private var stored = listOf<Message>()
    @Volatile private var offline = false
    private fun time(i: Int) = java.time.Instant.parse("2026-12-22T00:00:00Z").plusSeconds(i * 10L).toString()
    /** [quotes] の番号の発言は、値の番号の発言を引用している */
    private fun msg(i: Int, quotes: Map<Int, Int> = emptyMap()) =
        Message(id = "m$i", channelId = "ch", userId = "u1", content = "発言 $i", replyingMessageId = quotes[i]?.let { "m$it" }, createdAt = time(i))

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (offline) return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                val path = request.url.encodedPath
                stored.firstOrNull { path.endsWith("message/${it.id}") }?.let { return ok(json(it)) }
                if (!path.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                val q = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                fun str(k: String) = q[k]?.jsonPrimitive?.contentOrNull
                val all = stored
                val from = str("messageIdFrom")?.let { id -> (all.firstOrNull { it.id == id } ?: return MockResponse.Builder().code(404).build()).createdAt } ?: str("messageTimeFrom")
                val list = if (str("fetchDirection") == "newer") all.filter { from == null || it.createdAt >= from }.take(30)
                else all.filter { from == null || it.createdAt <= from }.takeLast(30)
                return ok("""{"history":[${list.reversed().joinToString(",") { json(it) }}],"atTop":${list.firstOrNull() == all.first()},"atEnd":${list.lastOrNull() == all.last()}}""")
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = "me", name = "me", channelJoin = listOf(ChannelRef("ch")))
        graph.store.channels.value = listOf(Channel("ch", "一つ目"))
        graph.store.users.value = mapOf("u1" to User(id = "u1", name = "alice"), "me" to User(id = "me", name = "me"))
    }

    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private fun json(m: Message) =
        """{"id":"${m.id}","channelId":"ch","userId":"${m.userId}","content":"${m.content}","replyingMessageId":${m.replyingMessageId?.let { "\"$it\"" }},"createdAt":"${m.createdAt}"}"""

    @After fun tearDown() {
        server.close()
        Drafts.clear(ctx)
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun open(n: Int = 120, quotes: Map<Int, Int> = emptyMap(), readUntil: Int = n - 1, jumpTo: String? = null, font: Float = 1f) {
        stored = (0 until n).map { msg(it, quotes) }
        graph.store.readTimes.value = mapOf("ch" to time(readUntil))
        graph.store.addMessage(stored.last()) // チャンネルの最後の発言 (アプリでは起動時に取る)
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator(), LocalDensity provides Density(d.density, font)) { ChannelScreen("ch", jumpTo) }
        }
        await { stored.any { exists(TestTags.message(it.id)) } }
        settle()
    }

    private fun await(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "条件が満たされない" }; step() }
    }
    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun shown(i: Int) = exists(TestTags.message("m$i"))
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun back() = exists(TestTags.CHANNEL_JUMP_BACK)
    private fun scrollTo(i: Int) {
        // 履歴の続きは端に近づくと読まれるので、出るまで少しずつ上へ
        await {
            graph.store.history("ch").value.messages.any { it.id == "m$i" }.also { if (!it) drag(1200f) }
        }
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("m$i"))); settle()
    }
    private fun drag(dy: Float) = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performTouchInput { swipe(center, center.copy(y = center.y + dy / 2), 300) }
    /** 見えている発言と、その位置 */
    private fun view() = stored.indices.filter(::shown).associateWith { rule.onNodeWithTag(TestTags.message("m$it")).fetchSemanticsNode().positionInRoot.y }
    /** [target] の引用を押す */
    private fun tapQuote(target: Int) {
        rule.onNode(hasText("発言 $target") and hasClickAction()).performClick()
        await { shown(target) }
        settle()
    }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); settle(); settle() }

    /** 読み込んだ範囲の外へ跳び、押すと、画面の中の位置まで同じ所に戻る。戻ったら消える */
    @Test fun returnsToSamePlaceFromOutsideTheWindow() {
        open(n = 200, quotes = mapOf(120 to 5))
        scrollTo(120)
        drag(-37f); settle()
        val before = view()
        assertFalse(back())
        tapQuote(5)
        assertTrue(back())
        assertFalse(graph.store.history("ch").value.messages.any { it.id == "m120" })
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(before, view())
        assertFalse(back())
    }

    @Test fun returnsWithinTheWindow() {
        open(quotes = mapOf(80 to 50))
        scrollTo(80)
        val before = view()
        tapQuote(50)
        assertTrue(back())
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(before, view())
        assertFalse(back())
    }

    /** 続けて跳んだら、1 つずつ戻る */
    @Test fun chainedJumpsReturnOneByOne() {
        open(quotes = mapOf(70 to 40, 40 to 5))
        scrollTo(70)
        val first = view()
        tapQuote(40)
        val second = view()
        tapQuote(5)
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(second, view())
        assertTrue(back())
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(first, view())
        assertFalse(back())
    }

    /** 自分で読み進めて元の所まで来たら消える */
    @Test fun disappearsWhenReadBackToThePlace() {
        open(quotes = mapOf(80 to 50))
        scrollTo(80)
        val lowest = view().keys.max()
        tapQuote(50)
        assertTrue(back())
        await { drag(-300f); settle(); shown(lowest) }
        assertFalse(back())
        scrollTo(50)
        assertFalse("また上へ戻っても出ない", back())
    }

    @Test fun disappearsWhenGoingToLatest() {
        open(n = 200, quotes = mapOf(120 to 5))
        scrollTo(120)
        tapQuote(5)
        assertTrue(back())
        tap(TestTags.CHANNEL_JUMP_LATEST)
        await { shown(199) }
        assertFalse(back())
    }

    /** 最新を見ていたら「最新へ」で戻れるので出さない。通知から開いたときの跳びも、読んでいた所が無いので出さない */
    @Test fun notShownFromLatestOrOnOpening() {
        open(quotes = mapOf(118 to 100))
        tapQuote(100)
        assertFalse(back())
    }

    @Test fun notShownWhenOpenedByNotification() {
        open(jumpTo = "m20")
        assertTrue(shown(20))
        assertFalse(back())
    }

    /** 元の発言が消されていたら、知らせて忘れる。つながらないときは覚えたままで、つながれば戻れる */
    @Test fun offlineKeepsAndDeletedForgets() {
        open(n = 200, quotes = mapOf(120 to 5))
        scrollTo(120)
        val before = view()
        tapQuote(5)
        offline = true
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertTrue(back())
        offline = false
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(before, view())
        tapQuote(5)
        val at = view()
        stored = stored.filterNot { it.id == "m${before.keys.max()}" }
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals("跳べなければ動かない", at.keys, view().keys)
        assertFalse(back())
    }

    /** 未読の途中から跳んで戻っても、見ていない新着を見たことにしない (既読・「新着 N」)。戻った範囲に最新まで入る形 */
    @Test fun doesNotCountUnseenAsSeen() {
        open(n = 125, quotes = mapOf(102 to 5), readUntil = 99)
        assertTrue(shown(100))
        val before = view()
        val read = graph.store.readTimes.value["ch"]
        val label = latest()
        assertEquals("最新へ。新着 ${124 - before.keys.max()} 件", label?.single())
        tapQuote(5)
        assertTrue(exists(TestTags.CHANNEL_JUMP_UNREAD))
        assertFalse(graph.store.history("ch").value.messages.any { it.id == "m${before.keys.max()}" })
        tap(TestTags.CHANNEL_JUMP_BACK)
        assertEquals(before, view())
        assertEquals(read, graph.store.readTimes.value["ch"])
        assertEquals(label, latest())
    }
    private fun latest() = rule.onAllNodesWithTag(TestTags.CHANNEL_JUMP_LATEST).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)

    /** 3 つ並んでも、下の 2 つの場所は動かず、どれも 48dp 以上で、画面に収まる */
    private fun threeButtons(font: Float, name: String) {
        open(n = 160, quotes = mapOf(61 to 5), readUntil = 59, font = font)
        val y = rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).fetchSemanticsNode().positionInRoot.y
        tapQuote(5)
        val view = rule.activity.window.decorView
        val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(android.graphics.Canvas(bmp)) }
        java.io.File("build/screenshots").also { it.mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val nodes = listOf(TestTags.CHANNEL_JUMP_BACK, TestTags.CHANNEL_JUMP_UNREAD, TestTags.CHANNEL_JUMP_LATEST).map { rule.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode() }
        assertEquals(y, nodes[2].positionInRoot.y, 0.5f)
        nodes.forEach { assertTrue("${it.size}", it.size.height >= 96 && it.size.width >= 96) }
        assertTrue(nodes[0].positionInRoot.y + nodes[0].size.height <= nodes[1].positionInRoot.y)
    }

    @Test fun threeButtonsFit() = threeButtons(1f, "jump_back")
    @Test @Config(qualifiers = "w320dp-h480dp-xhdpi") fun threeButtonsFitOnSmallScreenWithLargeFont() = threeButtons(2f, "jump_back_small_font2")
}
