package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.search.SEARCH_DEBOUNCE_MS
import com.giracle.android.ui.search.SearchScreen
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
        assertFalse("語も条件も無い", shouldAutoSearch("  ", composing = false, channelId = null, userId = null))
        assertFalse("変換中", shouldAutoSearch("ほげ", composing = true, channelId = null, userId = null))
        assertTrue(shouldAutoSearch("ほげ", composing = false, channelId = null, userId = null))
        assertTrue("チャンネルの指定だけ", shouldAutoSearch("", composing = false, channelId = "c", userId = null))
    }
}
