package com.giracle.android

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.CustomEmoji
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonPrimitive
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
 * 本文の一部を選んでコピーする (#305、D-163)。チャンネルの画面を偽のサーバーで開き、指の動きで文字を選んで、クリップボードに入るものまで見る。
 * 選んだ文字に出る Android のメニューは別の窓 (端末の部品) でここでは描けないので、Compose がメニューに渡す項目を受け取って押す
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi", shadows = [NoMagnifier::class])
class SelectTextTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    @Volatile private var body = ""
    @Volatile private var files = "[]"

    /** 選んだ文字に出そうとしているメニュー。出ていなければ null */
    private var menu: TextContextMenuDataProvider? = null
    private val toolbar = object : TextContextMenuProvider {
        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            menu = dataProvider
            try { awaitCancellation() } finally { if (menu === dataProvider) menu = null }
        }
    }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                val m = """{"id":"a","channelId":"ch","userId":"u1","content":${JsonPrimitive(body)},"createdAt":"2026-12-22T00:00:00Z","MessageFileAttached":$files}"""
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"message":"ok","data":{"history":[$m],"atTop":true,"atEnd":true}}""").build()
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = ME, name = "me", channelJoin = listOf(ChannelRef("ch")))
        graph.store.channels.value = listOf(Channel("ch", "一つ目"), Channel(CH2, "general"))
        graph.store.users.value = mapOf("u1" to User(id = "u1", name = "alice"), ME to User(id = ME, name = "me"))
        graph.store.customEmoji.value = emptyList()
    }

    @After fun tearDown() {
        server.close()
        Drafts.clear(ctx)
        graph.store.customEmoji.value = emptyList()
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(8) { step() }
    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { what }; step() }
    }

    private fun openMenu(content: String) {
        body = content
        rule.setContent {
            CompositionLocalProvider(
                LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator(), LocalTextContextMenuToolbarProvider provides toolbar,
            ) { ChannelScreen("ch", null) }
        }
        await("一覧が出る") { exists(TestTags.message("a")) }
        settle()
        rule.onNodeWithTag(TestTags.message("a")).performSemanticsAction(SemanticsActions.OnLongClick)
        await("メニューが出る") { exists(TestTags.MESSAGE_ACTIONS) }
        settle()
    }

    private fun openSelect(content: String) {
        openMenu(content)
        rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_SELECT_TEXT, useUnmergedTree = true).performClick()
        await("選ぶ窓が出る") { exists(TestTags.SELECT_TEXT_BODY) }
        settle()
        assertFalse("メニューは閉じている", exists(TestTags.MESSAGE_ACTIONS))
    }

    private val bodyNode get() = rule.onNodeWithTag(TestTags.SELECT_TEXT_BODY)
    private fun shown() = bodyNode.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    private fun rowText() = rule.onAllNodes(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag(TestTags.message("a"))), useUnmergedTree = true,
    ).fetchSemanticsNodes().map { n -> n.config[SemanticsProperties.Text].joinToString("") { it.text } }

    /** 本文の [index] 文字目の真ん中の、窓の中の位置 (スクロールで隠れた分があると、指の位置は部品の見えている所から数えられるので、窓で数える) */
    private fun at(index: Int): Offset {
        val out = mutableListOf<TextLayoutResult>()
        bodyNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out[0].getBoundingBox(index).center + bodyNode.fetchSemanticsNode().positionInRoot
    }
    private fun longPress(index: Int) { val p = at(index); rule.onNodeWithTag(TestTags.SELECT_TEXT).performTouchInput { longClick(p) }; settle() }

    private fun items() = menu?.data()?.let(TextContextMenuData::components).orEmpty().filterIsInstance<TextContextMenuItem>()
    private fun press(key: Any) {
        val item = items().single { it.key === key }
        rule.runOnIdle { item.onClick(object : TextContextMenuSession { override fun close() {} }) }
        settle()
    }
    private fun clip() = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    /** 長押しした語だけがコピーされる。メニューにはコピーとすべて選択が出る */
    @Test fun copiesOnlyTheWordPressed() {
        openSelect("run npm-install now 0312345678 end")
        longPress(shown().indexOf("0312345678") + 3)
        assertTrue("${items()}", items().map { it.key }.containsAll(listOf(TextContextMenuKeys.CopyKey, TextContextMenuKeys.SelectAllKey)))
        press(TextContextMenuKeys.CopyKey)
        assertEquals("0312345678", clip())
    }

    /** 長押ししたまま動かした所までが選ばれる */
    @Test fun copiesDraggedRange() {
        val text = "alpha bravo charlie delta echo"
        openSelect(text)
        val from = at(text.indexOf("bravo") + 1); val to = at(text.indexOf("delta") + 3)
        rule.onNodeWithTag(TestTags.SELECT_TEXT).performTouchInput { down(from); advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100); moveTo(from + Offset(4f, 0f)); for (i in 1..10) moveTo(from + (to - from) * (i / 10f)); up() }
        settle()
        press(TextContextMenuKeys.CopyKey)
        assertEquals("bravo charlie delta", clip())
    }

    /** 窓に出る文字・コピーされる文字は、一覧で見えている文字と同じ (名前・チャンネル名・コードの中身) */
    @Test fun textIsWhatTheRowShows() {
        openSelect("@<$ME> は #<$CH2> で `ls @<$ME>` を &<$CH2:0193a5b2-0000-7d3e-9f00-000000000001> https://e.co/a @<0193ffff-7c11>")
        val want = "@me は #general で ls @<$ME> を #general のメッセージ https://e.co/a @0193ffff"
        assertEquals(want, shown())
        assertTrue("${rowText()}", want in rowText())
        longPress(0)
        press(TextContextMenuKeys.SelectAllKey)
        press(TextContextMenuKeys.CopyKey)
        assertEquals(want, clip())
    }

    /** カスタム絵文字は `:code:`。「本文をコピー」と同じ */
    @Test fun customEmojiIsItsCode() {
        graph.store.customEmoji.value = listOf(CustomEmoji(id = "e1", code = "cat"))
        openSelect("やあ :<CAT> :<nope_x>")
        assertEquals("やあ :cat: :<nope_x>", shown())
        assertEquals(graph.store.plainText(body), shown())
    }

    private fun longToTheEnd() {
        val text = (1..300).joinToString("\n") { "line%05d".format(it) } // 改行を含めて 2999 文字
        openSelect("$text!")
        assertEquals(3000, shown().length)
        // 端は窓の外にある。スクロールして出し、最後の行を長押しして選ぶ
        val dialog = rule.onNodeWithTag(TestTags.SELECT_TEXT)
        val close = rule.onNodeWithText("閉じる").fetchSemanticsNode().boundsInRoot
        assertTrue("「閉じる」が窓の中に残る", close.bottom <= dialog.fetchSemanticsNode().boundsInRoot.bottom)
        fun endY() = bodyNode.fetchSemanticsNode().let { it.positionInRoot.y + it.size.height }
        assertTrue(endY() > close.top)
        repeat(60) { if (endY() > close.top) { dialog.performTouchInput { down(center); repeat(5) { moveBy(Offset(0f, -height / 12f)) }; up() }; settle() } }
        assertTrue("端までスクロールできる", endY() <= close.top)
        longPress(text.length - 3)
        press(TextContextMenuKeys.CopyKey)
        assertEquals("line00300", clip())
        longPress(text.length - 3)
        press(TextContextMenuKeys.SelectAllKey)
        press(TextContextMenuKeys.CopyKey)
        assertEquals("$text!", clip())
    }

    /** サーバーの既定の最大 (3000 文字) でも、端まで選べる */
    @Test fun longBodyToTheEnd() = longToTheEnd()
    @Test @Config(fontScale = 2f) fun longBodyToTheEndFont2() = longToTheEnd()

    /** 添付だけの発言では、コピーも範囲選びも出さない */
    @Test fun noCopyWithoutBody() {
        files = """[{"id":"f1","actualFileName":"memo.txt","savedFileName":"x","type":"text/plain","size":3,"channelId":"ch","userId":"u1"}]"""
        openMenu("")
        assertTrue(rule.onAllNodesWithText("リンクをコピー").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("本文をコピー").fetchSemanticsNodes().isEmpty())
        assertFalse(exists(TestTags.MESSAGE_ACTIONS_SELECT_TEXT))
    }

    /** 「本文をコピー」は前と同じく全文をコピーし、メニューの行は増えていない */
    @Test fun copyAllStillWorksInOneTap() {
        openMenu("@<$ME> 住所は 1-2-3")
        val copy = rule.onNodeWithText("本文をコピー").fetchSemanticsNode()
        val link = rule.onNodeWithText("リンクをコピー").fetchSemanticsNode()
        // 右端のボタン (押せる高さ 48dp) の分だけ、ほかの項目 (56dp) より 4dp 高い
        assertTrue("${copy.size.height} と ${link.size.height}", copy.size.height <= link.size.height + 4 * 2)
        // 読み上げでは、右端のボタンだけで何をするか分かる
        val part = rule.onNodeWithTag(TestTags.MESSAGE_ACTIONS_SELECT_TEXT).fetchSemanticsNode()
        assertEquals(listOf("本文の一部だけをコピー"), part.config.getOrNull(SemanticsProperties.ContentDescription))
        rule.onNodeWithText("本文をコピー").performClick(); settle()
        assertEquals("@me 住所は 1-2-3", clip())
        assertFalse(exists(TestTags.MESSAGE_ACTIONS))
    }

    private companion object {
        const val ME = "0193a5b2-7c11-7d3e-9f00-aabbccddeeff"
        const val CH2 = "0193a5b2-7c11-7d3e-9f00-000000000002"
    }
}
