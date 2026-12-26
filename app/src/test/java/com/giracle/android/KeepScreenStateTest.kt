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

private fun at(i: Int) = java.time.Instant.parse("2026-12-20T00:00:00Z").plusSeconds(i * 10L).toString()

/** 履歴から外れた画面だけを知らせる (残した状態を捨てるため。D-178) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NavigatorDropTest {
    private val dropped = mutableListOf<String>()
    private val nav = Navigator().apply { onDropped = { key, _ -> dropped += key } }

    @Test fun dropsWhatLeavesTheStack() {
        nav.openChannel("a")
        nav.push(Screen.ChannelSettings("a"))
        assertEquals(emptyList<String>(), dropped)
        nav.pop(); nav.openChannel("b")
        assertEquals(listOf("ChannelSettings(channelId=a)#0", "ch:a#0"), dropped)
    }

    @Test fun reopeningBelowDropsOldState() {
        nav.openChannel("a", "m1")
        nav.push(Screen.Search())
        // 同じ指定で開き直しても、下に残っていたほうは捨てて、履歴に 1 つだけにする
        nav.openChannel("a", "m1")
        assertEquals(listOf("ch:a#0"), dropped)
        assertEquals(listOf(Screen.Home, Screen.Search(), Screen.Channel("a", "m1")), nav.stack.toList())
    }

    @Test fun jumpInsideOpenChannelKeepsIt() {
        nav.openChannel("a"); nav.openChannel("a", "m1")
        assertEquals(emptyList<String>(), dropped)
        assertEquals("ch:a#0", nav.currentKey)
    }

    @Test fun sameScreenTwiceHasOwnKeys() {
        val s = Screen.Search(userId = "u")
        nav.push(s); nav.openChannel("a"); nav.push(s)
        assertEquals("$s#1", nav.currentKey)
        nav.reset()
        assertEquals(listOf("$s#1", "ch:a#0", "$s#0"), dropped)
    }
}

/** 上に別の画面を重ねて戻ったとき、離れる前の所から続く (D-178)。偽のサーバーで、アプリ全体 (Root) を操作する */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class KeepScreenStateTest {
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

    private fun msg(i: Int) = Message(id = "m$i", channelId = "c0", userId = "u2", content = "発言 $i\n2 行目", createdAt = at(i), replyingMessageId = quotes[i]?.let { "m$it" })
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
        stored = (0 until n).map(::msg); readUntil = at(read)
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

    private fun ws(json: String) = kotlinx.coroutines.runBlocking {
        store.handle(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.model.WsFrame.serializer(), json)); settle()
    }
    /** 画面にある文のうち、[word] を含むもの (続く数字は見ない) の数 */
    private fun count(word: String) = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("$word を含む") { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { Regex(Regex.escape(word) + "(?!\\d)").containsMatchIn(it.text) }
    }, useUnmergedTree = true).fetchSemanticsNodes().size

    /** 引用元を直す・消すと、開いたままの引用も変わる。手元の履歴に無い遠い発言 (m10) でも、開き直しても同じ (D-205) */
    @Test fun quoteFollowsEditAndDelete() {
        quotes = mapOf(118 to 10, 117 to 115)
        start(); openC0()
        assertEquals(1 to 2, count("発言 10") to count("発言 115"))
        for (n in listOf(10, 115)) ws("""{"signal":"message::UpdateMessage","data":{"id":"m$n","channelId":"c0","userId":"u2","content":"直した $n","isEdited":true,"createdAt":"${at(n)}"}}""")
        assertEquals("元の文は残らない", 0 to 0, count("発言 10") to count("発言 115"))
        assertEquals(1 to 2, count("直した 10") to count("直した 115"))
        stored = stored.filterNot { it.id == "m10" || it.id == "m115" }
        for (n in listOf(10, 115)) ws("""{"signal":"message::MessageDeleted","data":{"messageId":"m$n","channelId":"c0"}}""")
        assertEquals(0 to 0, count("直した 10") to count("直した 115"))
        assertEquals(2, count("(読み込み中または削除されたメッセージ)"))
        back(); openC0()
        assertEquals(0 to 0, count("直した 10") to count("直した 115"))
    }

    @Test fun homeKeepsPlace() {
        start()
        rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(hasTestTag(TestTags.homeChannel("c35"))); settle()
        val y = rule.onNodeWithTag(TestTags.homeChannel("c35")).fetchSemanticsNode().positionInRoot.y
        click(TestTags.homeChannel("c35"))
        assertTrue(exists(TestTags.SCREEN_CHANNEL))
        back()
        assertEquals(y, rule.onNodeWithTag(TestTags.homeChannel("c35")).fetchSemanticsNode().positionInRoot.y, 0.5f)
    }

    /** 60 件より奥 (離れたときに詰める範囲の外) を読んでいても、同じ所に戻る。チャンネルから出て開き直したら、最新から */
    @Test fun channelKeepsPlaceUntilClosed() {
        start()
        openC0(); scrollTo("m20")
        val before = shown()
        info(); back()
        assertEquals(before, shown())
        // 2 回続けても同じ
        info(); back()
        assertEquals(before, shown())
        back()
        assertTrue("離れたら詰める", store.history("c0").value.messages.size <= 60)
        openC0()
        assertTrue("${shown().keys}", "m119" in shown())
    }

    /** 上に重ねた画面から、同じチャンネルやほかのチャンネルを開き直したときは、前の位置を使わない */
    @Test fun reopenedFromAboveStartsFresh() {
        start()
        openC0(); scrollTo("m20"); info()
        openC0()
        assertTrue("${shown().keys}", "m119" in shown())
        assertTrue("上の画面が残っていない", store.history("c0").value.messages.size <= 90)
        scrollTo("m60"); rule.runOnIdle { open.value = "c1" to null }; settle()
        openC0()
        assertTrue("${shown().keys}", "m119" in shown())
    }

    /** 離れている間に届いた新着は、既読にせず、位置も動かさずに件数を出す */
    @Test fun arrivalsWhileAwayStayUnread() {
        start()
        openC0(); scrollTo("m90")
        val before = shown()
        info(); arrive(200, 201); back()
        assertEquals(before, shown())
        assertEquals("最新へ。新着 2 件", latest())
        assertEquals(at(119), store.readTimes.value["c0"])
    }

    /** 最新を見ていて離れ、間に画面より多く届いたら、未読の始まりから。見ていない最新は既読にしない */
    @Test fun arrivalsWhileAtBottomStartFromUnread() {
        start()
        openC0(); info()
        arrive(*(200..229).toList().toIntArray()); back()
        val s = shown().keys
        assertTrue("$s", "m200" in s && "m229" !in s)
        assertEquals(at(119), store.readTimes.value["c0"])
    }

    /** 未読を読んでいる途中の件数も続きから (読んだ分を数え直さない) */
    @Test fun unreadCountContinues() {
        start(read = 90)
        openC0()
        // 名前で探すと最新側から探して既読になるので、番号で動かす
        rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(6); settle()
        val n = latest()
        assertEquals("最新へ。新着 6 件", n)
        info(); back()
        assertEquals(n, latest())
        assertFalse(exists(TestTags.CHANNEL_JUMP_UNREAD))
    }

    /** 未読から開いて最新まで読んだ後は、離れて戻っても・閉じて開き直しても最新から。前に開いたときの未読の始まりへ戻らない */
    @Test fun afterReadingAllStaysAtLatest() {
        start(read = 70)
        openC0()
        assertTrue("${shown().keys}", "m71" in shown())
        click(TestTags.CHANNEL_JUMP_LATEST)
        assertEquals(at(119), store.readTimes.value["c0"])
        info(); back()
        assertTrue("${shown().keys}", "m119" in shown())
        back(); openC0()
        assertTrue("${shown().keys}", "m119" in shown())
    }

    /** 指定のメッセージへ跳んだ後に動いたら、戻っても跳び直さない。同じ指定で開き直したら跳ぶ */
    @Test fun jumpsOnceAndAgainWhenAsked() {
        start()
        openC0("m30")
        assertTrue("m30" in shown())
        val jumped = shown()
        info(); back()
        assertEquals("跳んだ所から動いていない", jumped, shown())
        click(TestTags.CHANNEL_JUMP_LATEST); repeat(3) { settle() }
        assertTrue("${shown().keys}", "m119" in shown())
        info(); back()
        assertTrue("${shown().keys}", "m119" in shown())
        info(); openC0("m30"); settle()
        assertTrue("${shown().keys}", "m30" in shown())
    }

    /** 引用で跳んだ先から別の画面へ行って戻っても、「元の位置へ」(D-182) が残り、跳ぶ前の所へ戻れる */
    @Test fun jumpBackSurvives() {
        quotes = mapOf(80 to 10)
        start()
        openC0(); scrollTo("m80")
        val before = shown()
        fun jump() {
            rule.onNode(androidx.compose.ui.test.hasText("発言 10", substring = true) and androidx.compose.ui.test.hasClickAction()).performClick()
            waitFor("引用の先") { "m10" in shown() }; settle()
        }
        jump()
        val there = shown()
        info(); back()
        assertEquals(there, shown())
        click(TestTags.CHANNEL_JUMP_BACK); settle()
        assertEquals(before, shown())
        info(); back()
        assertEquals(before, shown())
        assertFalse(exists(TestTags.CHANNEL_JUMP_BACK))
        // 跳んだままチャンネルを閉じたら、開き直したときには残さない
        jump()
        assertTrue(exists(TestTags.CHANNEL_JUMP_BACK))
        back(); openC0()
        assertFalse(exists(TestTags.CHANNEL_JUMP_BACK))
    }

    /** 引用で跳んだ先を読んでいる間につなぎ直しても、跳んだ先に留まり、「元の位置へ」で戻れる (D-196) */
    @Test fun jumpBackSurvivesResync() {
        quotes = mapOf(80 to 10)
        start()
        openC0(); scrollTo("m80")
        val before = shown()
        rule.onNode(androidx.compose.ui.test.hasText("発言 10", substring = true) and androidx.compose.ui.test.hasClickAction()).performClick()
        waitFor("引用の先") { "m10" in shown() }; repeat(3) { settle() }
        val there = shown()
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.resync() } }
        repeat(3) { settle() }
        assertEquals(there, shown())
        click(TestTags.CHANNEL_JUMP_BACK); repeat(3) { settle() }
        assertEquals(before, shown())
        assertFalse(exists(TestTags.CHANNEL_JUMP_BACK))
        assertEquals(at(119), store.readTimes.value["c0"])
    }

    /** 離れている間につなぎ直して、読んでいた範囲が手元から消えても、取り直して同じ所へ戻る */
    @Test fun returnsAfterResync() {
        start()
        openC0(); scrollTo("m20")
        val before = shown()
        info()
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.resync() } }
        settle(); assertTrue(store.history("c0").value.messages.none { it.id == "m20" })
        back(); repeat(4) { settle() }
        assertEquals(before.keys, shown().keys)
        assertEquals(before.getValue("m20"), shown().getValue("m20"), 0.5f)
        assertEquals(at(119), store.readTimes.value["c0"])
    }

    /** 読んでいた発言が消されていて戻れないときは、ふつうに開いたときと同じ所から */
    @Test fun fallsBackWhenPlaceIsGone() {
        start()
        openC0(); scrollTo("m20"); info()
        stored = stored.filter { it.id !in shownIds(0..40) }
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.resync() } }
        back(); repeat(4) { settle() }
        assertTrue("${shown().keys}", "m119" in shown())
    }
    private fun shownIds(r: IntRange) = r.map { "m$it" }.toSet()

    /** 戻った最初のひとこまから、離れる前の所が出る (先に別の所が見えてから動くことはない)。間に新着が届いていても同じ */
    @Test fun firstFrameIsAlreadyInPlace() {
        start()
        openC0(); scrollTo("m90")
        val before = shown()
        info(); arrive(200)
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        val frames = (1..5).map { rule.mainClock.advanceTimeByFrame(); org.robolectric.shadows.ShadowLooper.idleMainLooper(); shown() }.filter { it.isNotEmpty() }
        rule.mainClock.autoAdvance = true
        assertTrue("一覧が出たこま: ${frames.size}", frames.size >= 3)
        frames.forEach { assertEquals(before, it) }
    }

    /** 検索: 結果を開いて戻ると、語・読み足した結果・位置が残り、問い合わせ直さない。検索を閉じて開き直したら空から (D-179) */
    @Test fun searchKeepsWordAndResults() {
        start()
        openSearch("発言")
        waitFor("結果") { exists(TestTags.searchResult("m119")) }
        list().performScrollToNode(androidx.compose.ui.test.hasText("さらに読み込む")); settle()
        rule.onNodeWithText("さらに読み込む").performClick(); settle()
        list().performScrollToNode(hasTestTag(TestTags.searchResult("m70"))); settle()
        fun y() = rule.onNodeWithTag(TestTags.searchResult("m70")).fetchSemanticsNode().positionInRoot.y
        val y = y()
        click(TestTags.searchResult("m70"))
        waitFor("跳んだ先") { exists(TestTags.message("m70")) }
        back()
        assertEquals(y, y(), 0.5f)
        assertEquals(listOf<Pair<String?, String?>>("発言" to "1", "発言" to "2"), searches.toList())
        list().performScrollToIndex(0); settle()
        assertEquals("発言", word())
        // 続きも読める
        list().performScrollToNode(androidx.compose.ui.test.hasText("さらに読み込む")); settle()
        rule.onNodeWithText("さらに読み込む").performClick(); settle()
        assertEquals("発言" to "3", searches.last())
        back()
        click(TestTags.HOME_SEARCH)
        assertEquals("", word())
        assertFalse(exists(TestTags.searchResult("m119")))
    }

    /** アプリで絞った結果も残り、続きは止まった所から探す (D-217) */
    @Test fun filteredSearchKeepsResults() {
        start()
        openSearch("発言 行目")
        waitFor("結果") { exists(TestTags.searchResult("m119")) }
        list().performScrollToNode(androidx.compose.ui.test.hasText("続きを探す")); settle()
        click(TestTags.searchResult("m92"))
        waitFor("跳んだ先") { exists(TestTags.message("m92")) }
        back()
        assertEquals(listOf<Pair<String?, String?>>("発言" to "1"), searches.toList())
        assertTrue(exists(TestTags.searchResult("m92")))
        list().performScrollToNode(androidx.compose.ui.test.hasText("続きを探す")); settle()
        rule.onNodeWithText("続きを探す").performClick(); settle()
        waitFor("続き") { searches.size == 2 }
        assertEquals("発言" to "2", searches.last())
    }

    /** 検索が終わる前に離れたら、戻ったときに検索し直す (読み込み中のまま止まらない) */
    @Test fun unfinishedSearchRunsAgain() {
        start()
        searchDelayMs = 60_000
        openSearch("発言 11")
        waitFor("検索の問い合わせ") { searches.isNotEmpty() }
        openC0()
        searchDelayMs = 0
        back()
        waitFor("結果") { exists(TestTags.searchResult("m119")) }
        assertEquals(2, searches.size)
    }

    /** 画面が作り直されたら、語は残り、結果は取り直す */
    @Test fun searchSurvivesRecreation() {
        val t = StateRestorationTester(rule)
        start(content = { t.setContent(it) })
        openSearch("発言 11")
        waitFor("結果") { exists(TestTags.searchResult("m119")) }
        t.emulateSavedInstanceStateRestore()
        waitFor("結果") { exists(TestTags.searchResult("m119")) }
        assertEquals("発言 11", word())
        assertEquals(2, searches.size)
    }

    /** 通知は、並べ方 (チャンネル別) と位置の両方が残る */
    @Test fun inboxKeepsModeAndPlace() {
        inbox = (0 until 40).joinToString(",", "[", "]") { """{"type":"mention","userId":"u1","messageId":"i$it","happendAt":"${at(it)}","Message":{"id":"i$it","channelId":"c1","userId":"u2","content":"宛 $it","createdAt":"${at(it)}"}}""" }
        start()
        click(TestTags.HOME_INBOX)
        rule.onNodeWithText("チャンネル別").performClick(); settle()
        rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(hasTestTag(TestTags.inboxItem("i10"))); settle()
        fun y() = rule.onNodeWithTag(TestTags.inboxItem("i10")).fetchSemanticsNode().positionInRoot.y
        val y = y()
        click(TestTags.inboxItem("i10"))
        assertTrue(exists(TestTags.SCREEN_CHANNEL))
        back()
        assertEquals(y, y(), 0.5f)
        assertEquals(true, rule.onNodeWithText("チャンネル別").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
    }

    /** チャンネル一覧: 絞り込まない一覧の位置 */
    @Test fun channelBrowserKeepsPlace() {
        start()
        rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(hasTestTag(TestTags.HOME_CHANNEL_BROWSER)); settle()
        click(TestTags.HOME_CHANNEL_BROWSER)
        rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(androidx.compose.ui.test.hasText("ch30")); settle()
        val y = rule.onNodeWithText("ch30").fetchSemanticsNode().positionInRoot.y
        rule.onNodeWithText("ch30").performClick(); settle()
        assertTrue(exists(TestTags.SCREEN_CHANNEL))
        back()
        assertEquals(y, rule.onNodeWithText("ch30").fetchSemanticsNode().positionInRoot.y, 0.5f)
    }

    /** 画面が作り直されても (プロセスの終了など)、上に重ねた画面の下の位置まで残る */
    @Test fun survivesRecreation() {
        val t = StateRestorationTester(rule)
        start(content = { t.setContent(it) })
        openC0(); scrollTo("m20")
        val before = shown()
        info(); t.emulateSavedInstanceStateRestore(); settle(); back()
        assertEquals(before, shown())
        t.emulateSavedInstanceStateRestore(); settle()
        assertEquals(before, shown())
    }

    /** 2 ペイン: 左のホームも、右のチャンネルも、チャンネル情報から戻ったときと幅が変わったときに残る */
    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi") fun twoPane() {
        val size = mutableStateOf(DpSize(1024.dp, 760.dp))
        start(size = size)
        rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(hasTestTag(TestTags.homeChannel("c35"))); settle()
        fun home() = rule.onNodeWithTag(TestTags.homeChannel("c35")).fetchSemanticsNode().positionInRoot.y
        val y = home()
        openC0(); scrollTo("m20")
        val before = shown()
        info(); back()
        assertEquals(y, home(), 0.5f)
        assertEquals(before, shown())
        size.value = DpSize(400.dp, 760.dp); settle()
        assertFalse(exists(TestTags.SCREEN_HOME))
        assertEquals(before.keys, shown().keys)
        info(); back()
        assertEquals(before.keys, shown().keys)
        size.value = DpSize(1024.dp, 760.dp); settle()
        assertEquals(y, home(), 0.5f)
        back()
        assertNull(latest())
        assertEquals(y, home(), 0.5f)
        size.value = DpSize(400.dp, 760.dp); settle()
        assertEquals(y, home(), 0.5f)
    }
}
