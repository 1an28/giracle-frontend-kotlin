package com.giracle.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.search.SearchScreen
import com.giracle.android.ui.search.searchSnippet
import com.giracle.android.ui.search.searchWords
import com.giracle.android.ui.theme.GiracleTheme
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 検索の結果の行に、当たった所を印を付けて見せる (D-184) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SearchSnippetTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    @Volatile private var contents = listOf<String>()
    @Volatile private var fail = false
    private var theme by mutableStateOf("light")
    private var fontScale by mutableStateOf(1f)

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (fail || !request.url.encodedPath.endsWith("message/search")) return MockResponse.Builder().code(500).build()
                val data = contents.mapIndexed { i, c -> """{"id":"m$i","channelId":"ch1","userId":"u1","content":${JsonPrimitive(c)},"createdAt":"2026-11-14T00:00:00.000Z"}""" }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
            }
        }
        server.start()
    }

    @After fun tearDown() { server.close() }

    private fun marked(text: String, word: String?) = searchSnippet(text, listOfNotNull(word)).let { s -> s.hits.map { s.text.substring(it) } }

    @Test fun matchesLikeServer() {
        assertEquals("語は空白で分けない", listOf("a b"), marked("b a a b", "a b"))
        assertEquals("英字は大文字と小文字を区別しない", listOf("NOTES", "notes"), marked("NOTES と notes", "Notes"))
        assertEquals("英字の外は区別する", listOf("é"), marked("É é", "é"))
        assertEquals("全角と半角は別", listOf("ＡＢ"), marked("AB ａｂ ＡＢ", "ＡＢ"))
        assertEquals("記号はそのまま", listOf("%"), marked("a_b 5%", "%"))
        assertEquals("続いた当たりは 1 つの印", listOf("ああああ"), marked("ああああ", "あ"))
        assertEquals("語の無い検索", emptyList<String>(), marked("a  b", null))
    }

    @Test fun cutsAroundTheWord() {
        val head = "頭の文。"
        assertEquals("近ければ先頭から", head + "目当て", searchSnippet(head + "目当て", listOf("目当て")).text)
        val far = searchSnippet("前".repeat(100) + "目当て" + "後".repeat(10), listOf("目当て"))
        assertEquals("…" + "前".repeat(20) + "目当て" + "後".repeat(10), far.text)
        assertEquals("短い行が続くときは直前の行から", "…行\nここに目当て", searchSnippet("行\n".repeat(10) + "ここに目当て", listOf("目当て")).text)
        assertEquals("空の行からは始めない", "…目当て", searchSnippet("行".repeat(50) + "\n\n\n\n目当て", listOf("目当て")).text)
        assertEquals("英文の単語の途中で切らない", "…more consectetur target", searchSnippet("lorem ipsum dolor sit amet and more consectetur target", listOf("target")).text)
        assertEquals("見えている文に語が無ければ先頭から", "行\n".repeat(10), searchSnippet("行\n".repeat(10), listOf("目当て")).text)
        assertEquals("長い残りは並べない", 403 + 1, searchSnippet("目当て" + "後".repeat(5000), listOf("目当て")).text.length)
    }

    /** 語が 2 つ以上なら語ごとに印を付け、近くに集まっている所を見せる (D-217) */
    @Test fun marksEachWord() {
        fun marks(text: String, vararg w: String) = searchSnippet(text, w.toList()).let { s -> s.text to s.hits.map { s.text.substring(it) } }
        assertEquals(listOf("箱根", "宿"), marks("箱根へ行く。宿は駅前", "宿", "箱根").second)
        assertEquals("重なる語は 1 つの印", listOf("箱根宿"), marks("箱根宿", "箱根", "根宿").second)
        val far = "箱根の話。" + "前".repeat(100) + "箱根で宿を取る" + "後".repeat(10)
        assertEquals("…" + "前".repeat(20) + "箱根で宿を取る" + "後".repeat(10) to listOf("箱根", "宿"), marks(far, "箱根", "宿"))
        assertEquals("離れていれば前のほうから", listOf("箱根", "宿"), marks("箱根" + "前".repeat(200) + "宿", "宿", "箱根").second)
        assertEquals("先頭から見せて後ろの語が切れるときは、語の近くから", "…" + "前".repeat(20) + "箱根" + "中".repeat(30) + "宿", marks("前".repeat(38) + "箱根" + "中".repeat(30) + "宿", "箱根", "宿").first)
    }

    @Test fun splitsWords() {
        assertEquals(listOf("箱根", "宿"), searchWords(" \u3000箱根\u3000 宿\t"))
        assertEquals(emptyList<String>(), searchWords(" \u3000\u00a0"))
        assertEquals("サーバーで同じ語は 1 つ", listOf("Notes", "É", "é"), searchWords("Notes NOTES É é"))
    }

    /** 絵文字 (つなげて 1 つに見えるもの) や、濁点を別に持つ文字の途中で切らない・印を付け始めない */
    @Test fun keepsCharactersWhole() {
        val family = "👨‍👩‍👧"
        for (pad in 0..12) {
            val s = searchSnippet(family.repeat(20) + "あ".repeat(pad) + "目当て" + "あ".repeat(pad) + family.repeat(200), listOf("目当て"))
            val rest = s.text.removePrefix("…").removeSuffix("…").replace("目当て", "").replace("あ", "")
            assertEquals("pad=$pad", "", rest.replace(family, ""))
        }
        assertEquals(listOf(family), marked("x$family", "👩"))
        assertEquals(listOf("か\u3099"), marked("か\u3099", "か"))
    }

    private fun show() {
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.setServer(server.url("/").toString(), true)
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) {
                GiracleTheme(theme, fontScale) { Surface(Modifier.width(360.dp)) { SearchScreen(null, null) } }
            }
        }
        rule.waitForIdle()
    }

    private fun await(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても条件が満たされない" }
            rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(20)
        }
    }

    private fun exists(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun body(i: Int): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        val node = rule.onNode(hasText("目当て", substring = true) and hasAnyAncestor(hasTestTag(TestTags.searchResult("m$i"))), useUnmergedTree = true)
        rule.runOnIdle { node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out) }
        return out.single()
    }

    /** 語がどこにあっても、文字が大きくても、描いた 4 行の中に語があり、太字と地の色が付く */
    @Test fun wordIsVisibleInRow() {
        contents = listOf(
            "あ".repeat(39) + "目当て", "あ".repeat(38) + "\n" + "目当て", "あ\n".repeat(11) + "目当て", "あ".repeat(500) + "目当て" + "い".repeat(500),
            "word ".repeat(100) + "目当て",
        )
        show()
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextInput("目当て")
        await { rule.onAllNodesWithTag(TestTags.searchResult("m0")).fetchSemanticsNodes().isNotEmpty() }
        for (scale in listOf(1f, 1.3f, 2f)) {
            fontScale = scale
            rule.waitForIdle()
            for (i in contents.indices) {
                rule.onNode(hasScrollToIndexAction()).performScrollToIndex(i + 1) // 先頭の 1 行は入力欄
                val l = body(i)
                val at = l.layoutInput.text.text.indexOf("目当て")
                val line = l.getLineForOffset(at + 2)
                assertTrue("倍率 $scale の $i: ${line + 1} 行目", line < 3 || line == 3 && (!l.hasVisualOverflow || at + 3 < l.getLineEnd(3, true)))
                val span = l.layoutInput.text.spanStyles.single()
                assertEquals(at to at + 3, span.start to span.end)
                assertEquals(FontWeight.Bold, span.item.fontWeight)
            }
            shot("light-$scale")
        }
        fontScale = 1f; theme = "dark"
        shot("dark")
    }

    /** 語を 2 つ並べても、近くにあれば、文字が大きくても両方が描いた 4 行の中に入る (D-217) */
    @Test fun bothWordsAreVisibleInRow() {
        contents = listOf(
            "あ".repeat(38) + "目当て" + "い".repeat(10) + "印", "あ".repeat(500) + "目当て" + "い".repeat(10) + "印" + "う".repeat(500),
            "目当て" + "あ".repeat(300) + "印と目当て", "あ\n".repeat(11) + "目当て\n印", "word ".repeat(100) + "目当て word 印",
        )
        show()
        rule.onNodeWithTag(TestTags.SEARCH_INPUT).performTextInput("印\u3000目当て")
        await { rule.onAllNodesWithTag(TestTags.searchResult("m0")).fetchSemanticsNodes().isNotEmpty() }
        for (scale in listOf(1f, 1.3f, 2f)) {
            fontScale = scale
            rule.waitForIdle()
            for (i in contents.indices) {
                rule.onNode(hasScrollToIndexAction()).performScrollToIndex(i + 1)
                val l = body(i)
                val text = l.layoutInput.text.text
                val at = if (i == 2) text.indexOf("印と") else text.indexOf("印")
                assertTrue("倍率 $scale の $i: $text", at >= 0 && text.lastIndexOf("目当て") >= 0)
                for (end in listOf(at + 1, text.lastIndexOf("目当て") + 3)) {
                    val line = l.getLineForOffset(end - 1)
                    assertTrue("倍率 $scale の $i: ${line + 1} 行目", line < 3 || line == 3 && (!l.hasVisualOverflow || end < l.getLineEnd(3, true)))
                }
            }
            rule.onNode(hasScrollToIndexAction()).performScrollToIndex(contents.size + 1)
            await { exists("続きを探す") }
            shot("words-$scale")
        }
    }

    /** 0 件のときだけ「見つかりませんでした」。検索の前・打ちかけ・失敗では出さない */
    @Test fun notFoundOnlyAfterEmptyResult() {
        val none = "見つかりませんでした"
        show()
        assertTrue("検索の前", !exists(none))
        val input = rule.onNodeWithTag(TestTags.SEARCH_INPUT)
        input.performTextInput("無い語")
        rule.waitForIdle()
        assertTrue("打った直後", !exists(none))
        await { exists(none) }
        shot("none")
        fail = true
        input.performTextReplacement("別の語")
        rule.waitForIdle()
        assertTrue("打ちかけ", !exists(none))
        rule.onNodeWithTag(TestTags.SEARCH_SUBMIT).performClick()
        await { rule.onAllNodes(hasText("500", substring = true)).fetchSemanticsNodes().isNotEmpty() || exists("サーバーエラー") }
        assertTrue("失敗", !exists(none))
    }

    private fun shot(name: String) {
        rule.waitForIdle()
        val f = File("build/search-snippet/$name.png").apply { parentFile!!.mkdirs() }
        f.outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
