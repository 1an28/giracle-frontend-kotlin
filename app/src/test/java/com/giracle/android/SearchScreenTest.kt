package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onAllNodesWithText
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.search.SEARCH_DEBOUNCE_MS
import com.giracle.android.ui.search.SEARCH_SCAN_PAGES
import com.giracle.android.ui.search.SearchQuery
import com.giracle.android.ui.search.SearchScreen
import com.giracle.android.ui.search.searchWords
import com.giracle.android.ui.search.shouldAutoSearch
import androidx.test.core.app.ApplicationProvider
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 検索の手数を減らす動き (D-098)。開いたら入力欄にフォーカスがあり、打つのを止めたら検索が走る。
 * 語を並べた検索と、添付・URL の有無での絞り込み (D-217) も見る。
 * サーバーは要らない (検索だけに答える偽のサーバーを使う)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class SearchScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    /** 届いた検索の content (語)。語の無い検索は "" */
    private val searched = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("message/search")) return MockResponse.Builder().code(404).build()
                val q = request.url.queryParameter("content") ?: ""
                searched += q
                val body = """{"message":"ok","data":[{"id":"m-$q","channelId":"ch1","userId":"u1","content":"$q を含む","createdAt":"2026-11-14T00:00:00.000Z"}]}"""
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
    }

    @After fun tearDown() { server.close() }

    /** サーバーと同じく、新しい順に先頭から数えて 30 件ずつ返す。[messages] は新しい順 */
    private fun servePages(messages: List<Int>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("message/search")) return MockResponse.Builder().code(404).build()
                val page = request.url.queryParameter("loadIndex")!!.toInt()
                val body = messages.drop((page - 1) * 30).take(30).joinToString(",") {
                    """{"id":"p$it","channelId":"ch1","userId":"u1","content":"語 $it","createdAt":"2026-11-14T00:00:00.000Z"}"""
                }
                searched += "page$page"
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":[$body]}""").build()
            }
        }
    }

    /** 1 ページ目の後に発言が 1 件増え、30 件目がもう一度届いても、落ちずに続きが 1 回ずつ出る (D-177) */
    private fun loadsMoreAfterArrival() {
        await { rule.onAllNodesWithTag(TestTags.searchResult("p34")).fetchSemanticsNodes().isNotEmpty() }
        servePages((35 downTo 0).toList())
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("さらに読み込む"))
        rule.onNodeWithText("さらに読み込む").performClick()
        await { "page2" in searched }
        // 一覧の先頭の 1 行は入力欄。その後ろに p34 から p0 までが 1 回ずつ並ぶ
        await { runCatching { list.performScrollToNode(hasTestTag(TestTags.searchResult("p0"))) }.isSuccess }
        for ((i, id) in (34 downTo 0).withIndex()) {
            list.performScrollToIndex(i + 1)
            rule.onNodeWithTag(TestTags.searchResult("p$id")).assertIsDisplayed()
        }
        rule.onNodeWithTag(TestTags.searchResult("p35")).assertDoesNotExist()
    }

    @Test fun loadMoreAfterArrivalByWord() {
        servePages((34 downTo 0).toList())
        show()
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextInput("語")
        loadsMoreAfterArrival()
    }

    /** 「このチャンネルを検索」。語が無いので、どの発言が増えてもページがずれる */
    @Test fun loadMoreAfterArrivalByChannel() {
        servePages((34 downTo 0).toList())
        show(initialChannel = "ch1")
        loadsMoreAfterArrival()
    }

    /** 画面の時計を進めながら、別のスレッド (偽のサーバー) の処理も待つ (ComposerDraftTest と同じ) */
    private fun await(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても条件が満たされない" }
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(20)
        }
    }

    /** 偽のサーバーへの問い合わせが無いまま、時計を [ms] 進める */
    private fun idleFor(ms: Long) {
        var t = 0L
        while (t < ms) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(20); t += 100 }
    }

    private fun show(initialChannel: String? = null) {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) {
                SearchScreen(initialChannel, null)
            }
        }
        rule.waitForIdle()
    }

    /** ホームから開くと、入力欄を押さずに打てる (フォーカスがある) */
    @Test fun inputIsFocusedWhenOpened() {
        show()
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).assertIsFocused()
        idleFor(SEARCH_DEBOUNCE_MS + 200)
        assertTrue("開いただけでは検索しない", searched.isEmpty())
    }

    /** チャンネルを指定して開いたときは、結果を先に出し、キーボードで隠さない */
    @Test fun openedWithChannelSearchesWithoutFocus() {
        show(initialChannel = "ch1")
        await { searched.size == 1 }
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).assertIsNotFocused()
        idleFor(SEARCH_DEBOUNCE_MS + 200)
        assertEquals("開いたときの 1 回だけ", 1, searched.size)
    }

    /** 打つのを止めたら、検索を押さなくても結果が出る。続けて打った途中の語では問い合わせない */
    @Test fun searchesAfterTypingStops() {
        show()
        val input = rule.onNodeWithTag(TestTags.SEARCH_INPUT)
        input.performTextInput("ho")
        rule.mainClock.advanceTimeBy(SEARCH_DEBOUNCE_MS / 2)
        input.performTextInput("ge")
        await { rule.onAllNodesWithTag(TestTags.searchResult("m-hoge")).fetchSemanticsNodes().isNotEmpty() }
        idleFor(SEARCH_DEBOUNCE_MS + 200)
        assertEquals(listOf("hoge"), searched.toList())
    }

    /** 検索を押した後に、同じ語でもう一度問い合わせない */
    @Test fun submitDoesNotDoubleWithDebounce() {
        show()
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextInput("fuga")
        rule.onNodeWithTag(TestTags.SEARCH_SUBMIT).performClick()
        await { searched.size == 1 }
        idleFor(SEARCH_DEBOUNCE_MS + 300)
        assertEquals(listOf("fuga"), searched.toList())
    }

    @Test fun autoSearchConditions() {
        fun auto(text: String, composing: Boolean = false, channelId: String? = null, hasFile: Boolean = false) =
            shouldAutoSearch(SearchQuery(searchWords(text), channelId, null, false, hasFile, false), composing)
        assertFalse("語も条件も無い", auto(" \u3000"))
        assertFalse("変換中", auto("ほげ", composing = true))
        assertTrue(auto("ほげ"))
        assertTrue("チャンネルの指定だけ", auto("", channelId = "c"))
        assertTrue("添付ありだけ", auto("", hasFile = true))
    }

    // ---- 語を並べた検索と、添付・URL の有無 (D-217)。偽のサーバーは backend `1bf0ee6` と同じく、content をまるごと 1 つの語として探し、
    // hasFileAttachment・hasUrlPreview が付いていれば 500 を返す

    private class Msg(val id: String, val content: String, val file: Boolean = false)
    /** 新しい順 */
    @Volatile private var stored = listOf<Msg>()
    @Volatile private var failFrom = Int.MAX_VALUE
    @Volatile private var delayMs = 0L

    private fun serve(messages: List<Msg>) {
        stored = messages
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("message/search")) return MockResponse.Builder().code(404).build()
                val word = request.url.queryParameter("content")
                val page = request.url.queryParameter("loadIndex")!!.toInt()
                searched += "${word ?: ""}:$page"
                val broken = request.url.queryParameter("hasFileAttachment") != null || request.url.queryParameter("hasUrlPreview") != null
                if (broken || page >= failFrom) return MockResponse.Builder().code(500).body("somethin went wrong :(").build()
                val body = stored.filter { word == null || word in it.content }.drop((page - 1) * 30).take(30).joinToString(",") {
                    val files = if (it.file) """{"id":"f","channelId":"ch1","userId":"u1","actualFileName":"a.txt","savedFileName":"f.txt","size":1,"type":"text/plain"}""" else ""
                    """{"id":"${it.id}","channelId":"ch1","userId":"u1","content":"${it.content}","createdAt":"2026-11-14T00:00:00.000Z","MessageFileAttached":[$files],"MessageUrlPreview":[]}"""
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":[$body]}""")
                    .headersDelay(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
            }
        }
    }

    private fun type(text: String) = rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextReplacement(text)
    private fun exists(id: String) = rule.onAllNodesWithTag(TestTags.searchResult(id)).fetchSemanticsNodes().isNotEmpty()
    private fun says(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    /** 語を並べると、順によらず全部を含むものだけが出る。空白を足しただけでは検索し直さない */
    @Test fun findsAllWords() {
        serve(listOf(Msg("both", "来週の土曜に箱根へ旅行。宿は駅前"), Msg("one", "箱根はやめた"), Msg("other", "宿の話")))
        show()
        for (text in listOf("箱根 宿", "宿\u3000箱根")) {
            type(text)
            await { exists("both") && says("見つかりませんでした").not() && rule.onAllNodesWithText("続きを探す").fetchSemanticsNodes().isEmpty() }
            assertFalse(exists("one") || exists("other"))
            type("無い語"); await { says("見つかりませんでした") }
        }
        type("箱根"); await { exists("one") }
        val n = searched.size
        type("箱根\u3000"); idleFor(SEARCH_DEBOUNCE_MS + 300)
        type(" 箱根  "); idleFor(SEARCH_DEBOUNCE_MS + 300)
        assertEquals("$searched", n, searched.size)
        assertTrue(exists("both") && exists("one"))
    }

    /** 添付ありは、後ろのページにあっても見つかる。語や場所の指定が無くても、押せば探す */
    @Test fun findsAttachmentsOnLaterPages() {
        serve(List(100) { Msg("m$it", "発言 $it", file = it == 70) })
        show()
        rule.onNodeWithText("添付あり").performClick()
        await { exists("m70") }
        await { searched.size == 5 } // 100 件は 4 ページ。5 ページ目が空で、終わりと分かる
        assertFalse(exists("m69"))
        idleFor(500)
        assertFalse(says("続きを探す"))
    }

    /** URL ありだけなら、URL に必ず入る文字で探す。プレビューが付いていなくても見つかる */
    @Test fun findsUrlWithoutPreview() {
        serve(List(300) { Msg("m$it", if (it == 250) "資料はhttps://example.invalid/a です" else "発言 $it") } + Msg("no", ":// だけ"))
        show(initialChannel = "ch1")
        await { exists("m0") }
        rule.onNodeWithText("URL あり").performClick()
        await { exists("m250") && !exists("m0") }
        assertFalse(exists("no"))
        assertEquals("://:1", searched[1])
    }

    /** 上限で止めたときは「無い」と言わず、どこまで探したかと続きを出す。最後まで探したら「見つかりませんでした」 */
    @Test fun stopsAtLimitAndContinues() {
        serve(List(700) { Msg("m$it", "発言 $it") })
        show(initialChannel = "ch1")
        await { exists("m0") }
        searched.clear()
        rule.onNodeWithText("添付あり").performClick()
        await { says("まだ見つかっていません") }
        assertEquals(SEARCH_SCAN_PAGES, searched.size)
        assertFalse(says("見つかりませんでした") || exists("m0"))
        rule.onNodeWithText("続きを探す").performClick()
        await { says("見つかりませんでした") }
        assertEquals("同じページを取り直さない", (1..25).map { ":$it" }, searched.toList())
    }

    /** 探している途中で条件を変えたら、前の検索は止まる */
    @Test fun changingConditionStopsScan() {
        delayMs = 150
        serve(List(3000) { Msg("m$it", "発言 $it") })
        show()
        rule.onNodeWithText("添付あり").performClick()
        await { ":3" in searched }
        type("発言 5"); rule.onNodeWithText("添付あり").performClick()
        await { exists("m5") }
        val n = searched.count { it.startsWith(":") }
        idleFor(1_000)
        assertEquals(n, searched.count { it.startsWith(":") })
        assertTrue("$n", n < SEARCH_SCAN_PAGES)
    }

    /** 続けて取る間に発言が増えて、同じ発言がもう一度届いても落ちない (D-177) */
    @Test fun scanSkipsOverlap() {
        serve(List(65) { Msg("m$it", "発言 $it", file = it == 29 || it == 64) })
        delayMs = 200
        show()
        rule.onNodeWithText("添付あり").performClick()
        await { ":1" in searched }
        await { exists("m29") }
        stored = listOf(Msg("new", "増えた")) + stored
        await { exists("m64") }
        assertEquals(1, rule.onAllNodesWithTag(TestTags.searchResult("m29")).fetchSemanticsNodes().size)
    }

    /** 失敗したら、違う条件の前の結果は消す。続きの失敗では、出ている結果を残す */
    @Test fun failureDoesNotKeepOtherResults() {
        serve(List(40) { Msg("m$it", "発言 $it") })
        show()
        type("発言"); await { exists("m0") }
        failFrom = 2
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("さらに読み込む"))
        rule.onNodeWithText("さらに読み込む").performClick()
        await { says("500") }
        assertTrue("続きの失敗", exists("m29"))
        rule.onNodeWithText("さらに読み込む").assertIsDisplayed()
        failFrom = 1
        list.performScrollToIndex(0)
        type("発言 1"); await { says("500") && !exists("m0") }
        assertFalse(exists("m1") || says("見つかりませんでした") || says("さらに読み込む"))
    }
}
