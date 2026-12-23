package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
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
import org.robolectric.annotation.GraphicsMode

/**
 * 長い本文の畳み方 (D-160)。チャンネルの画面を、偽のサーバー (履歴だけに答える) で開いて、描いた高さと位置で確かめる。
 * 文字の幅と行の折り返しを本物の組版で出すため、描画は NATIVE にする
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class LongTextTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private val restoration by lazy { StateRestorationTester(rule) }
    /** 開けるまで、履歴の応答を止める (初めは止めない) */
    @Volatile private var gate = java.util.concurrent.CountDownLatch(0)
    /** 古い順 */
    @Volatile private var bodies = listOf<Pair<String, String>>()

    private fun time(i: Int) = java.time.Instant.parse("2026-12-22T00:00:00Z").plusSeconds(i * 10L).toString()
    private fun esc(s: String) = s.replace("\n", "\\n")

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                gate.await(30, java.util.concurrent.TimeUnit.SECONDS)
                val list = bodies.withIndex().reversed().joinToString(",") { (i, b) ->
                    """{"id":"${b.first}","channelId":"ch","userId":"u1","content":"${esc(b.second)}","createdAt":"${time(i)}"}"""
                }
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"message":"ok","data":{"history":[$list],"atTop":true,"atEnd":true}}""").build()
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
        gate.countDown()
        server.close()
        Drafts.clear(ctx)
        // アイコンの読み込みで作られた画像の部品は、同じプロセスの後のテストにも残る。残すと UiScreenshotTest.imageViewer の画像が読み込めずに落ちた
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun open(vararg m: Pair<String, String>, readUntil: Int? = null) {
        bodies = m.toList()
        if (readUntil != null) graph.store.readTimes.value = mapOf("ch" to time(readUntil))
        restoration.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) { ChannelScreen("ch", null) }
        }
        await("一覧が出る") { m.any { exists(TestTags.message(it.first)) } }
        settle()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { what }; step() }
    }

    private fun row(id: String) = rule.onNodeWithTag(TestTags.message(id)).fetchSemanticsNode()
    private fun rowText(id: String) = row(id).config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    private fun top(id: String) = row(id).positionInRoot.y
    private fun bottom(id: String) = top(id) + row(id).size.height
    private fun height(id: String) = row(id).size.height
    private fun folds(id: String) = runCatching { rule.onNodeWithTag(TestTags.expandLongText(id)).assertIsDisplayed() }.isSuccess
    private fun toggle(id: String) { rule.onNodeWithTag(TestTags.expandLongText(id)).performClick(); settle() }
    /** 本文の [line] 行目 (0 から) の上端の、画面の中の位置 */
    private fun lineTop(id: String, line: Int): Float {
        val n = rule.onNode(androidx.compose.ui.test.SemanticsMatcher("本文") { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text.startsWith("行1") } == true } and
            androidx.compose.ui.test.hasAnyAncestor(hasTestTag(TestTags.message(id))), useUnmergedTree = true).fetchSemanticsNode()
        val out = mutableListOf<TextLayoutResult>()
        n.config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return n.positionInRoot.y + out[0].getLineTop(line)
    }
    private fun lines(n: Int) = (1..n).joinToString("\n") { "行$it" }

    /** 7 行の買い物リストも、十数行の予定も、押さなくても全部読める */
    @Test fun ordinaryListIsShownWhole() {
        val list = "買うもの:\n・牛乳\n・卵\n・パン\n・りんご\n・米\n・洗剤"
        open("a" to list, "b" to lines(15))
        assertTrue(rowText("a"), rowText("a").contains(list))
        assertTrue(rowText("b"), rowText("b").contains(lines(15)))
        assertFalse(folds("a")); assertFalse(folds("b"))
    }

    /** メンションで始まる長文でも、名前で出る (ID が見えない) */
    @Test fun leadingMentionKeepsName() {
        open("a" to "@<$ME> 予定です\n" + lines(40))
        assertTrue(rowText("a"), rowText("a").contains("@me 予定です"))
        assertFalse(rowText("a"), rowText("a").contains(ME.take(8)))
    }

    /** とても長いものは畳まれ、その場で開いて、閉じられる。読み上げも見えているところまでで、開けることが分かる */
    @Test fun veryLongFoldsAndOpensInPlace() {
        open("y" to lines(20), "z" to lines(20), "a" to lines(60), "b" to "次の発言")
        assertTrue(folds("a"))
        assertTrue(rowText("a"), rowText("a").contains("行16"))
        assertFalse(rowText("a"), rowText("a").contains("行17"))
        val button = rule.onNodeWithTag(TestTags.expandLongText("a")).fetchSemanticsNode()
        assertTrue("開ける (折りたたみ) と読み上げに出す", button.config.getOrNull(SemanticsActions.Expand) != null)
        assertTrue("押せる高さ 48dp", button.size.height >= 48 * 2)
        val folded = height("a")
        val seen = lineTop("a", 15)

        toggle("a")
        // 読んでいた行がその場に残り、続きがすぐ下に出る
        assertEquals(seen, lineTop("a", 15), 2f)
        assertTrue(rowText("a"), rowText("a").contains("行60"))
        assertTrue(height("a") > folded * 2)

        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("b")))
        settle()
        val next = top("b")
        assertTrue(rule.onNodeWithTag(TestTags.expandLongText("a")).fetchSemanticsNode().config.getOrNull(SemanticsActions.Collapse) != null)
        toggle("a")
        // 閉じても、下のメッセージが動かない
        assertEquals(next, top("b"), 1f)
        assertEquals(folded, height("a"))
        assertTrue(folds("a"))
    }

    /** 一覧が画面に満たないときは、開くと上の空きが詰まる分だけ上がるが、読んでいた行は画面に残る */
    @Test fun openingInShortListKeepsLineOnScreen() {
        open("a" to lines(60))
        val seen = lineTop("a", 15)
        toggle("a")
        val list = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).fetchSemanticsNode()
        assertTrue(lineTop("a", 15) in list.positionInRoot.y..seen)
    }

    /** 畳んだものが、畳まない全文より高くなることが無い */
    @Test fun foldedIsNeverTallerThanWhole() {
        open(*(18..34).map { "m$it" to lines(it) }.toTypedArray())
        checkHeights()
    }

    @Test @Config(fontScale = 2f) fun foldedIsNeverTallerThanWholeFont2() {
        open(*(18..34).map { "m$it" to lines(it) }.toTypedArray())
        checkHeights()
    }

    private fun checkHeights() {
        val h = (34 downTo 18).associateWith { n ->
            rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("m$n"))); settle()
            // 一番古いものだけ、日付の線と名前の行が付く (同じ人が続けて送っているので、ほかは本文だけ)
            height("m$n") to folds("m$n")
        }
        println("LONGTEXT heights=$h")
        val line = h[21]!!.first - h[20]!!.first
        assertTrue(line > 0)
        for (n in 19..34) {
            val whole = h[20]!!.first + line * (n - 20)
            assertTrue("$n 行: 描いた高さ ${h[n]} が全文 $whole を超える", h[n]!!.first <= whole + 1)
        }
        assertFalse(h[24]!!.second); assertTrue(h[25]!!.second)
    }

    /** 開いたまま、スクロールして戻っても・作り直しても、開いている */
    @Test fun staysOpenAfterScrollAndRecreation() {
        open(*((1..12).map { "p$it" to lines(10) } + ("a" to lines(60)) + ("b" to "次")).toTypedArray())
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.expandLongText("a")))
        toggle("a")
        val opened = height("a")
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("p1"))); settle()
        assertFalse(exists(TestTags.message("a")))
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("a"))); settle()
        assertEquals(opened, height("a"))
        restoration.emulateSavedInstanceStateRestore(); settle()
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("a"))); settle()
        assertEquals(opened, height("a"))
    }

    /** 自分へのメンションが隠れた部分にあるときだけ、印が出る */
    @Test fun hiddenMentionIsMarked() {
        open("a" to lines(40) + "\n@<$ME> お願いします", "b" to "@<$ME> 頭にある\n" + lines(40))
        fun marked(id: String) = rule.onAllNodesWithText("@メンション", useUnmergedTree = true).fetchSemanticsNodes().any { n ->
            n.layoutInfo.isPlaced && n.positionInRoot.y in top(id)..bottom(id)
        }
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.expandLongText("a"))); settle()
        assertTrue(marked("a"))
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.expandLongText("b"))); settle()
        assertTrue(folds("b")); assertFalse(marked("b"))
    }

    /** リンクの多い長文: 隠れた部分のリンクは部品を作らず、開くと全部押せる。1 行にいくつも並んで見えていれば、見えている分は押せる */
    @Test fun hiddenLinksAreNotBuiltUntilOpened() {
        open("a" to (1..60).joinToString("\\n") { "https://e.co/$it" }, "b" to (1..90).joinToString(" ") { "f://$it".replace("f:", "ftp:") } + "\\n" + lines(30))
        fun links(id: String) = rule.onAllNodes(
            androidx.compose.ui.test.hasAnyAncestor(hasTestTag(TestTags.message(id))) and
                androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker), useUnmergedTree = true,
        ).fetchSemanticsNodes().size
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.expandLongText("a"))); settle()
        assertEquals(24, links("a"))
        val before = height("a")
        toggle("a")
        assertEquals(60, links("a")); assertTrue(height("a") > before)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.expandLongText("b"))); settle()
        assertEquals(90, links("b"))
    }

    /** 長いものが並んでも、開いたときに未読の始まりの頭が見える */
    @Test fun unreadStartIsVisibleWithTallMessages() {
        open("old" to "既読", "u1" to lines(22), "u2" to lines(22), "u3" to lines(22), readUntil = 0)
        val list = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).fetchSemanticsNode()
        assertTrue("u1 の上端 ${top("u1")} が画面の上 ${list.positionInRoot.y} より下", top("u1") >= list.positionInRoot.y)
        rule.onNodeWithTag(TestTags.CHANNEL_NEW_LINE, useUnmergedTree = true).assertIsDisplayed()
    }

    /**
     * 前回の内容 (既読 [old] 件と、既に入っている未読 [cachedUnread] 件) を出している間に、新しいものが [arrived] 件増えた最新が届く。
     * [before] は、届く前にすること
     */
    private fun refreshWhileShowingCache(old: Int, cachedUnread: Int = 0, arrived: Int = 30, before: () -> Unit = {}, after: () -> Unit = {}) {
        val all = (0 until old).map { "o$it" to "既読 $it" } + (0 until cachedUnread + arrived).map { "n$it" to "未読 $it\n二行目\n三行目\n四行目" }
        val cached = all.take(old + cachedUnread)
        val me = graph.store.me.value
        graph.store.me.value = null // 入っていると restore は何もしない
        graph.store.restore(
            com.giracle.android.data.Snapshot(
                userId = ME, me = me, channels = graph.store.channels.value, users = graph.store.users.value.values.toList(),
                readTimes = mapOf("ch" to time(old - 1)), hasNew = mapOf("ch" to true),
                histories = mapOf("ch" to cached.mapIndexed { i, b -> Message(id = b.first, channelId = "ch", userId = "u1", content = b.second, createdAt = time(i)) }.reversed()),
            ),
        )
        gate = java.util.concurrent.CountDownLatch(1)
        open(*all.toTypedArray())
        assertTrue("前回の内容が出ている", graph.store.history("ch").value.fromCache && exists(TestTags.message(cached.last().first)))
        before()
        gate.countDown()
        after()
        await("最新が届く") { graph.store.history("ch").value.let { it.loaded && !it.fromCache } }
        settle()
    }

    /** 未読の始まりが見えていて、まだ見ていない最新は既読になっていない */
    private fun assertUnreadStartShown() {
        assertEquals("見ていないのに既読になった", true, graph.store.hasNew.value["ch"])
        rule.onNodeWithTag(TestTags.message("n0")).assertIsDisplayed()
    }

    /**
     * 前回の内容に未読が入っていて、増えたのが 1 件だけのとき。一覧のずれが 1 なので、位置を合わせないと最下部へ追って既読にしてしまう
     * (2 件以上なら追わず、0 件ならずれない)
     */
    @Test fun refreshAfterCacheShowsUnreadStart() {
        refreshWhileShowingCache(old = 25, cachedUnread = 10, arrived = 1)
        assertUnreadStartShown()
    }

    /** 最新が届いて位置を合わせる間に新着が続いても、未読の始まりから見せる。合わせられないまま既読にしない */
    @Test fun arrivalsWhileAligningKeepUnreadStart() {
        refreshWhileShowingCache(old = 3, after = {
            rule.mainClock.autoAdvance = false
            await("最新が並び始める") { !graph.store.history("ch").value.fromCache }
            // 1 フレームに 1 件ずつ、2 秒ほど届き続ける
            repeat(120) { i ->
                graph.store.addMessage(Message(id = "x$i", channelId = "ch", userId = "u1", content = "新着 $i", createdAt = time(100 + i)))
                rule.mainClock.advanceTimeByFrame()
            }
            rule.mainClock.autoAdvance = true
        })
        rule.onNodeWithTag(TestTags.message("n0")).assertIsDisplayed()
        assertEquals(true, graph.store.hasNew.value["ch"])
    }

    /** 前回の内容を見ている間に利用者がスクロールしていたら、その位置を動かさない (D-047) */
    @Test fun refreshKeepsPositionScrolledInCache() {
        refreshWhileShowingCache(old = 60) {
            rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("o5"))); settle()
        }
        rule.onNodeWithTag(TestTags.message("o5")).assertIsDisplayed()
        assertEquals(true, graph.store.hasNew.value["ch"])
    }

    private fun arrive(id: String, i: Int, body: String = "新着") {
        rule.runOnIdle { graph.store.addMessage(Message(id = id, channelId = "ch", userId = "u1", content = body, createdAt = time(i))) }
        settle()
    }

    /** 開いた長文を読んでいる間に新着が届いても動かない。最下部にいれば追う */
    @Test fun arrivalDoesNotMoveReader() {
        open("z" to "前", "a" to lines(60))
        arrive("n1", 10)
        rule.onNodeWithTag(TestTags.message("n1")).assertIsDisplayed()
        toggle("a")
        val seen = lineTop("a", 15)
        arrive("n2", 11)
        assertEquals(seen, lineTop("a", 15), 1f)
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToNode(hasTestTag(TestTags.message("n2"))); settle()
        arrive("n3", 12, lines(20)); arrive("n4", 13)
        rule.onNodeWithTag(TestTags.message("n4")).assertIsDisplayed()
    }

    private companion object { const val ME = "0193a5b2-7c11-7d3e-9f00-aabbccddeeff" }
}
