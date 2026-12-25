package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Message
import com.giracle.android.ui.Root
import com.giracle.android.ui.common.TestTags
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 離れた所を読んでいる間につなぎ直しても、読んでいた所に留まる (D-196)。偽のサーバーで、アプリ全体 (Root) を操作する */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class KeepPlaceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val store get() = graph.store
    private val server = MockWebServer()
    private val open = mutableStateOf<Pair<String, String?>?>(null)
    /** c0 の発言 (古い順) */
    @Volatile private var stored = listOf<Message>()
    @Volatile private var readUntil = ""
    @Volatile private var socket: WebSocket? = null
    /** 履歴の応答を待たせる時間 */
    @Volatile private var historyDelayMs = 0L
    private val histories = java.util.concurrent.atomic.AtomicInteger()

    @After fun tearDown() { graph.ws.stop(); Thread.sleep(200); runCatching { server.close() } }

    private fun at(i: Int): String = java.time.Instant.parse("2026-12-01T00:00:00.000Z").plusSeconds(i * 60L).toString().replace("Z", ".000Z")
    private fun msg(i: Int) = Message(id = "m$i", channelId = "c0", userId = "u2", content = "発言 $i\n2 行目", createdAt = at(i))
    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private fun json(m: Message) = """{"id":"${m.id}","channelId":"c0","userId":"u2","content":"${m.content.replace("\n", "\\n")}","createdAt":"${m.createdAt}"}"""

    private fun history(request: RecordedRequest): MockResponse {
        histories.incrementAndGet()
        val q = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        fun str(k: String) = q[k]?.jsonPrimitive?.contentOrNull
        val n = str("fetchLength")!!.toInt()
        val all = stored
        val from = str("messageIdFrom")?.let { id -> all.firstOrNull { it.id == id }?.createdAt ?: return MockResponse.Builder().code(404).build() } ?: str("messageTimeFrom")
        val list = if (str("fetchDirection") == "newer") all.filter { from == null || it.createdAt >= from }.take(n)
        else all.filter { from == null || it.createdAt <= from }.takeLast(n)
        return ok("""{"history":[${list.reversed().joinToString(",", transform = ::json)}],"atTop":${list.firstOrNull() == all.firstOrNull()},"atEnd":${list.lastOrNull() == all.lastOrNull()}}""")
            .newBuilder().headersDelay(historyDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
    }

    /** [n] 件の発言があり [read] まで既読の c0 を開く */
    private fun start(n: Int = 300, read: Int = n - 1) {
        stored = (0 until n).map(::msg); readUntil = at(read)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val p = request.url.encodedPath) {
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
                }).build()
                "/api/user/sign-in" -> ok("""{"userId":"u1"}""")
                "/api/user/info/u1" -> ok("""{"id":"u1","name":"me","ChannelJoin":[{"userId":"u1","channelId":"c0"}]}""")
                "/api/user/info/u2" -> ok("""{"id":"u2","name":"alice"}""")
                "/api/server/config" -> ok("{}")
                "/api/message/get-new" -> ok("""{"c0":${stored.last().createdAt > readUntil}}""")
                "/api/channel/list" -> ok("""[{"id":"c0","name":"ch0"}]""")
                "/api/message/read-time/get" -> ok("""[{"channelId":"c0","readTime":"$readUntil"}]""")
                "/api/message/read-time/update" -> {
                    readUntil = Json.parseToJsonElement(request.body!!.utf8()).jsonObject["readTime"]!!.jsonPrimitive.contentOrNull!!; ok("{}")
                }
                else -> if ("get-history" in p) history(request) else ok("[]")
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        graph.prefs.lastChannelId = null
        graph.setForeground(true)
        kotlinx.coroutines.runBlocking { graph.signIn("me", "pass") }
        rule.setContent { Root(graph, open) }
        waitFor("ホーム") { exists(TestTags.homeChannel("c0")) }
        settle()
        rule.runOnIdle { open.value = "c0" to null }
        waitFor("c0 の一覧") { shown().isNotEmpty() }; settle()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what が出ない" }; step() }
    }
    private fun list() = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES)
    private fun scrollTo(id: String) {
        repeat(12) { if (loaded().none { it == id }) { list().performScrollToNode(hasTestTag(TestTags.message(loaded().last()))); settle() } }
        list().performScrollToNode(hasTestTag(TestTags.message(id))); settle()
    }
    private fun loaded() = store.history("c0").value.messages.map { it.id }
    /** 画面に出ている発言と、その上端の位置 */
    private fun shown(): Map<String, Float> = loaded().mapNotNull { id ->
        rule.onAllNodesWithTag(TestTags.message(id)).fetchSemanticsNodes().firstOrNull()?.let { id to it.positionInRoot.y }
    }.toMap()
    private fun latest() = rule.onAllNodesWithTag(TestTags.CHANNEL_JUMP_LATEST).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
    private fun fresh() = store.history("c0").value.let { it.loaded && !it.fromCache }

    /** 背面に回して戻す。[away] は離れている間に起きること */
    private fun awayAndBack(away: () -> Unit = {}) {
        graph.setForeground(false); graph.ws.stop(); settle(); away()
        val n = histories.get()
        graph.setForeground(true); graph.ws.start()
        waitFor("取り直しの始まり") { histories.get() != n }
    }
    private fun synced() { waitFor("取り直し") { fresh() }; repeat(3) { settle() } }
    private fun assertSame(before: Map<String, Float>, now: Map<String, Float> = shown()) {
        assertEquals(before.keys, now.keys)
        before.forEach { (id, y) -> assertEquals(id, y, now.getValue(id), 0.5f) }
    }

    /** 背面から戻っても同じ所。離れている間の新着は、既読にせず「新着」で知らせる。問い合わせは 3 回まで */
    @Test fun staysAfterBackground() {
        start(); scrollTo("m150")
        val before = shown(); val n = histories.get()
        awayAndBack { stored = stored + msg(300) }; synced()
        assertSame(before)
        assertTrue("履歴の問い合わせ ${histories.get() - n} 回", histories.get() - n <= 3)
        assertEquals("最新へ。新着があります", latest())
        assertEquals(at(299), store.readTimes.value["c0"])
        assertEquals(true, store.hasNew.value["c0"])
        assertEquals("m300", store.lastMessage("c0").value?.id)
        // 続きは上にも下にも読める
        scrollTo("m100"); assertTrue("m100" in shown())
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick(); repeat(4) { settle() }
        assertTrue("${shown().keys}", "m300" in shown())
    }

    /** 前面のまま電波だけが切れて戻ったときも同じ */
    @Test fun staysAfterDrop() {
        start(); scrollTo("m150")
        waitFor("接続") { socket != null }
        val before = shown(); val n = histories.get()
        socket!!.close(1001, null)
        waitFor("取り直しの始まり") { histories.get() != n }; synced()
        assertSame(before)
    }

    /** ずっと奥 (一覧が自分で行を探し当てられない所) でも、どのひとこまでも別の所が見えない。待つ間も動かない */
    @Test fun neverShowsAnotherPlace() {
        start(n = 400); scrollTo("m60")
        val before = shown()
        historyDelayMs = 1_000
        awayAndBack()
        assertFalse(fresh())
        val end = System.currentTimeMillis() + 15_000
        var after = 0
        while (after < 30) {
            check(System.currentTimeMillis() < end)
            rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
            assertSame(before)
            if (fresh()) after++ else Thread.sleep(5)
        }
    }

    /** 離れている間の編集と削除が、見えている所にも、後で読む所にも出る。残っている行の位置は変わらない */
    @Test fun editsAndDeletesAppear() {
        start(); scrollTo("m150")
        val before = shown()
        val bottom = before.maxBy { it.value }.key.drop(1).toInt()
        awayAndBack { stored = stored.filter { it.id != "m${bottom - 3}" && it.id != "m${bottom + 60}" }.map { if (it.id == "m${bottom - 1}") it.copy(content = "直した\n2 行目") else it } }
        synced()
        val now = shown()
        assertFalse("m${bottom - 3}" in now)
        assertEquals(before.getValue("m$bottom"), now.getValue("m$bottom"), 0.5f)
        assertEquals("直した\n2 行目", store.history("c0").value.messages.first { it.id == "m${bottom - 1}" }.content)
        repeat(4) { list().performScrollToNode(hasTestTag(TestTags.message(loaded().first()))); settle() }
        assertTrue("m${bottom + 61}" in loaded()); assertFalse("m${bottom + 60}" in loaded())
    }

    /** 一番下の行が消されていたら、残っている行が動かない。見えていたものが全部消されていたら、その次に古い発言が下端に出る */
    @Test fun deletedPlaceGoesToNeighbour() {
        start(); scrollTo("m150")
        var before = shown()
        var bottom = before.maxBy { it.value }.key
        awayAndBack { stored = stored.filter { it.id != bottom } }; synced()
        assertFalse(bottom in shown())
        val next = "m${bottom.drop(1).toInt() - 1}"
        assertEquals(before.getValue(next), shown().getValue(next), 0.5f)

        before = shown(); bottom = before.maxBy { it.value }.key
        val oldest = before.minBy { it.value }.key.drop(1).toInt()
        awayAndBack { stored = stored.filter { it.id !in before.keys } }; synced()
        assertEquals("${shown().keys}", "m${oldest - 1}", shown().maxBy { it.value }.key)
    }

    /** 取り直しを待つ間に別の所へ動いたら、動いた先に留まる */
    @Test fun followsTheReaderWhileWaiting() {
        start(); scrollTo("m100")
        historyDelayMs = 700
        awayAndBack()
        list().performScrollToNode(hasTestTag(TestTags.message("m200"))); step()
        val moved = shown()
        assertFalse(fresh())
        synced()
        assertSame(moved)
    }

    /** 待つ間に最新まで動いたら、最新に留まる */
    @Test fun followsTheReaderToLatest() {
        start(); scrollTo("m100")
        historyDelayMs = 700
        awayAndBack()
        list().performScrollToNode(hasTestTag(TestTags.message("m299"))); step()
        assertFalse(fresh())
        synced()
        assertTrue("${shown().keys}", "m299" in shown())
    }

    /** 最新を見ていた人には、今までどおり新着が見える */
    @Test fun latestStillFollows() {
        start()
        awayAndBack { stored = stored + msg(300) }; synced()
        assertTrue("${shown().keys}", "m300" in shown())
        assertEquals(at(300), store.readTimes.value["c0"])
    }

    /** 未読の途中を読んでいたら、位置も未読も残り、下に残っている件数も変わらない */
    @Test fun keepsUnreadHalfway() {
        start(n = 120, read = 100)
        val before = shown(); val label = latest()
        assertFalse("m119" in before); assertTrue("$label", label!!.contains("新着"))
        awayAndBack(); synced()
        assertSame(before)
        assertEquals(label, latest())
        assertEquals(at(100), store.readTimes.value["c0"])
    }
}
