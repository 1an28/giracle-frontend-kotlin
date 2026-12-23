package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.HistoryState
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.channel.NewBelow
import com.giracle.android.ui.channel.SeenUntil
import com.giracle.android.ui.channel.newBelowOf
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val ME = "me"
private fun time(i: Int) = java.time.Instant.parse("2026-12-22T00:00:00Z").plusSeconds(i * 10L).toString()
private fun msg(i: Int, user: String = "u1", id: String = "m$i", system: Boolean = false, pending: Boolean = false) =
    Message(id = id, channelId = "ch", userId = user, content = "発言 $i", isSystemMessage = system, createdAt = time(i), pending = pending)

/** 下に新着があるかの数え方 (D-164) */
class NewBelowCountTest {
    private fun history(vararg m: Message, atEnd: Boolean = true) = HistoryState(messages = m.toList().reversed(), atTop = true, atEnd = atEnd, loaded = true)
    private fun of(h: HistoryState, seen: SeenUntil = SeenUntil(time(1), "m1"), latest: Message? = null) = newBelowOf(h, seen, latest, ME)

    @Test fun countsOthersNewerThanSeen() {
        assertEquals(NewBelow(2), of(history(msg(1), msg(2), msg(3))))
        assertNull(of(history(msg(0), msg(1))))
        // 見たものが消されていても・時刻しか分からなくても、時刻で数える
        assertEquals(NewBelow(2), of(history(msg(0), msg(2), msg(3))))
        assertEquals(NewBelow(2), of(history(msg(1), msg(2), msg(3)), SeenUntil(time(1), null)))
    }

    @Test fun skipsOwnPendingAndSystem() {
        assertNull(of(history(msg(1), msg(2, ME), msg(3, system = true), msg(4, ME, pending = true))))
        assertEquals(NewBelow(1), of(history(msg(1), msg(2, ME), msg(3), msg(4, system = true))))
    }

    @Test fun hidesCountUntilLatestIsLoaded() {
        assertEquals(NewBelow(null), of(history(msg(1), msg(2), atEnd = false)))
        assertEquals(NewBelow(null), of(history(msg(0), msg(1), atEnd = false), latest = msg(50)))
        assertNull(of(history(msg(0), msg(1), atEnd = false), latest = msg(50, ME)))
        assertNull(of(history(msg(0), atEnd = false), latest = msg(1)))
        assertNull(of(history(msg(0), atEnd = false)))
    }

    @Test fun labels() {
        assertEquals("新着 99" to "最新へ。新着 99 件", NewBelow(99).let { it.label to it.spoken })
        assertEquals("新着 99+" to "最新へ。新着 100 件", NewBelow(100).let { it.label to it.spoken })
        assertEquals("新着" to "最新へ。新着があります", NewBelow(null).let { it.label to it.spoken })
    }
}

/** 上を読んでいる間に届いた新着が、「最新へ」のボタンに出る (D-164)。偽のサーバー (履歴だけに答える) で画面を開く */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class NewBelowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    /** サーバーが持つ発言 (古い順) */
    @Volatile private var stored = listOf<Message>()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                val q = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                fun str(k: String) = q[k]?.jsonPrimitive?.contentOrNull
                val all = stored
                val from = str("messageIdFrom")?.let { id -> all.first { it.id == id }.createdAt } ?: str("messageTimeFrom")
                val list = if (str("fetchDirection") == "newer") all.filter { from == null || it.createdAt >= from }.take(30)
                else all.filter { from == null || it.createdAt <= from }.takeLast(30)
                val json = list.reversed().joinToString(",") { """{"id":"${it.id}","channelId":"ch","userId":"${it.userId}","content":"${it.content}","createdAt":"${it.createdAt}"}""" }
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"message":"ok","data":{"history":[$json],"atTop":${list.firstOrNull() == all.first()},"atEnd":${list.lastOrNull() == all.last()}}}""").build()
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = ME, name = "me", channelJoin = listOf(ChannelRef("ch")))
        graph.store.channels.value = listOf(Channel("ch", "一つ目"))
        graph.store.users.value = mapOf("u1" to User(id = "u1", name = "alice"), ME to User(id = ME, name = "me"))
    }

    @After fun tearDown() {
        server.close()
        Drafts.clear(ctx)
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    /** [n] 件のチャンネルを開く。[readUntil] まで既読 */
    private fun open(n: Int, readUntil: Int = n - 1, jumpTo: String? = null) {
        stored = (0 until n).map { msg(it) }
        graph.store.readTimes.value = mapOf("ch" to time(readUntil))
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) { ChannelScreen("ch", jumpTo) }
        }
        val end = System.currentTimeMillis() + 10_000
        while (stored.none { exists(TestTags.message(it.id)) }) { check(System.currentTimeMillis() < end) { "一覧が出ない" }; step() }
        settle()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    /** 「最新へ」のボタンの読み上げ。ボタンが無ければ null */
    private fun button() = rule.onAllNodesWithTag(TestTags.CHANNEL_JUMP_LATEST).fetchSemanticsNodes().singleOrNull()
        ?.config?.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
    private fun scrollTo(index: Int) { rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(index); settle() }
    private fun top(id: String) = rule.onNodeWithTag(TestTags.message(id)).fetchSemanticsNode().positionInRoot.y
    private fun arrive(m: Message) { rule.runOnIdle { stored = stored + m; graph.store.addMessage(m) }; settle() }

    /** 少し上を読んでいる間 (ボタンがまだ出ない近さ) に届くと、見ている場所を動かさずに件数が出て、押すと最新へ動いて消える */
    @Test fun arrivalWhileReadingAboveShowsCount() {
        open(40)
        scrollTo(5)
        assertNull(button())
        val y = top("m30")
        arrive(msg(100))
        assertEquals("最新へ。新着 1 件", button())
        arrive(msg(101)); arrive(msg(102, ME, system = true))
        assertEquals("最新へ。新着 2 件", button())
        assertEquals("見ている場所が動いた", y, top("m30"), 0.5f)
        // 消された発言は減る
        rule.runOnIdle { graph.store.history("ch").value.let { h -> (graph.store.history("ch") as kotlinx.coroutines.flow.MutableStateFlow).value = h.copy(messages = h.messages.filterNot { it.id == "m101" }, version = h.version + 1) } }
        settle()
        assertEquals("最新へ。新着 1 件", button())
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick(); settle()
        rule.onNodeWithTag(TestTags.message("m100")).assertIsDisplayed()
        assertNull(button())
        // 見た後に上へ戻っても、もう数えない
        scrollTo(20)
        assertEquals("最新へ", button())
    }

    /** 未読から開いて読んでいる途中 (「未読の始まりへ」が出ない) に届いても、件数が増える。前は何も変わらなかった */
    @Test fun arrivalWhileReadingUnreadShowsCount() {
        open(60, readUntil = 31)
        scrollTo(5)
        val before = button()!!.filter { it.isDigit() }.toInt()
        arrive(msg(100))
        assertEquals("最新へ。新着 ${before + 1} 件", button())
        assertFalse(exists(TestTags.CHANNEL_JUMP_UNREAD))
    }

    /** 下へ読み進めると、見えた分だけ減る。未読の始まりから開いたときも、まだ下にある未読を数える */
    @Test fun countGoesDownWhileReading() {
        open(60, readUntil = 31) // 未読 28 件 (m32〜m59)
        val first = button()!!.filter { it.isDigit() }.toInt()
        assertTrue("$first", first in 5..27)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("m56"))); settle()
        val left = (57..59).count { !exists(TestTags.message("m$it")) }
        assertEquals(if (left == 0) null else "最新へ。新着 $left 件", button())
        scrollTo(0)
        assertNull(button())
    }

    /** 最下部にいるときの新着は、そのまま追うので、一瞬も出さない */
    @Test fun neverFlashesAtBottom() {
        open(40)
        rule.mainClock.autoAdvance = false
        repeat(4) { i ->
            graph.store.addMessage(msg(100 + i))
            repeat(12 + i * 20) { rule.mainClock.advanceTimeByFrame(); org.robolectric.shadows.ShadowLooper.idleMainLooper(); assertNull("$i: ${it}こま目", button()) }
        }
        rule.mainClock.autoAdvance = true
        settle()
        rule.onNodeWithTag(TestTags.message("m103")).assertIsDisplayed()
        assertNull(button())
    }

    /** 途中へ飛んで最新まで読み込んでいないときは、件数を出さずに有ることだけを出す。最新へ動けば消える */
    @Test fun outOfLoadedRangeShowsWithoutCount() {
        open(200, jumpTo = "m60")
        assertFalse(graph.store.history("ch").value.atEnd)
        assertEquals("既読のものだけなら、ただの「最新へ」", "最新へ", button())
        arrive(msg(300))
        assertEquals("最新へ。新着があります", button())
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick()
        repeat(4) { settle() }
        rule.onNodeWithTag(TestTags.message("m300")).assertIsDisplayed()
        assertNull(button())
    }

    /** 上を読んだまま、自分が別の端末で送る・読むと消える */
    @Test fun clearsWhenReadElsewhere() {
        open(40)
        scrollTo(5)
        arrive(msg(100))
        assertEquals("最新へ。新着 1 件", button())
        rule.runOnIdle { graph.store.advanceReadTime("ch", time(100)) }; settle()
        assertNull(button())
    }

    /** つなぎ直しの間に届いた分も、取り直した後に数える */
    @Test fun countsWhatArrivedWhileDisconnected() {
        open(40)
        scrollTo(8)
        stored = stored + msg(100) + msg(101)
        rule.runOnIdle { (graph.store.history("ch") as kotlinx.coroutines.flow.MutableStateFlow).let { it.value = it.value.copy(fromCache = true) } }
        kotlinx.coroutines.runBlocking { graph.store.openChannel("ch") }
        settle()
        assertEquals("最新へ。新着 2 件", button())
    }
}
