package com.giracle.android

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.ui.channel.MessageCallbacks
import com.giracle.android.ui.channel.MessageItem
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class MessageA11yTest {
    @get:Rule val rule = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    @After fun tearDown() { scope.cancel(); server.close() }

    private fun store(): ChatStore {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(404).build()
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-msg-a11y")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
    }

    private var longPressed = 0
    private var replied = 0
    private var picked = 0

    private fun show(m: Message, swipe: Boolean = true, pick: Boolean = true) {
        val st = store()
        val cb = MessageCallbacks(
            onLongPress = { longPressed++ }, onUserClick = {}, onChannelClick = {}, onMessageLink = { _, _ -> },
            onToggleReaction = { _, _ -> }, onReactionLongPress = { _, _ -> }, onImageClick = {}, onFileOpen = {}, onFileDownload = {}, onExpand = { _, _, _ -> },
            onSwipeReply = if (swipe) { _ -> replied++ } else null,
            onPickReaction = if (pick) { _ -> picked++ } else null,
        )
        rule.setContent {
            CompositionLocalProvider(LocalStore provides st, LocalGraph provides ApplicationProvider.getApplicationContext<GiracleApp>().graph) {
                MaterialTheme { MessageItem(m, true, false, false, false, 0, cb) }
            }
        }
    }

    private fun msg(pending: Boolean = false) =
        Message(id = "m1", channelId = "c", userId = "u", content = "こんにちは", createdAt = "2026-12-02T00:00:00.000Z", pending = pending)

    private fun row() = rule.onNodeWithTag(TestTags.message("m1"))
    private fun cfg() = row().fetchSemanticsNode().config

    /** 何もしない「押す」を読み上げに出さず、長押しには名前を付ける */
    @Test fun noEmptyClickAndLongClickHasLabel() {
        show(msg())
        val c = cfg()
        assertNull("何もしない押す", c.getOrNull(SemanticsActions.OnClick))
        assertEquals("メッセージの操作を開く", c.getOrNull(SemanticsActions.OnLongClick)?.label)
        // 本文は 1 つに束ねて読み上げる (行ごとに 1 項目)
        assertTrue(c[SemanticsProperties.Text].joinToString { it.text }.contains("こんにちは"))
    }

    /** 返信とリアクションを、読み上げの操作一覧から使える */
    @Test fun customActionsReplyAndReact() {
        show(msg())
        val actions = cfg()[SemanticsActions.CustomActions]
        assertEquals(listOf("返信", "リアクションを付ける"), actions.map { it.label })
        rule.runOnUiThread { actions.forEach { assertTrue(it.action()) } }
        row().performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf(1, 1, 1), listOf(replied, picked, longPressed))
    }

    /** 参加していないチャンネル (すべらせて返信できない) では「返信」を出さない */
    @Test fun noReplyActionWhenNotJoined() {
        show(msg(), swipe = false)
        assertEquals(listOf("リアクションを付ける"), cfg()[SemanticsActions.CustomActions].map { it.label })
    }

    /** 送信中の仮のもの (D-071) は、長押しも操作一覧も出さない */
    @Test fun pendingRowOffersNothing() {
        show(msg(pending = true))
        val c = cfg()
        assertNull(c.getOrNull(SemanticsActions.OnLongClick))
        assertTrue(c.getOrNull(SemanticsActions.CustomActions).orEmpty().isEmpty())
        row().performTouchInput { longClick() }
        assertEquals(0, longPressed)
    }

    /** 指での操作: 長押しでメニュー、押すだけでは何も起きない */
    @Test fun touchLongPressOpensMenuAndTapDoesNot() {
        show(msg())
        row().performTouchInput { click(center) }
        assertEquals(0, longPressed)
        row().performTouchInput { longClick(center) }
        assertEquals(1, longPressed)
    }

    /** 頭のアイコンと名前は、どちらもプロフィールを開く。読み上げで押せるのは名前の 1 つだけにする (D-151) */
    @Test fun headerHasOneClickableForProfile() {
        show(msg())
        val clickables = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick) and hasAnyAncestor(hasTestTag(TestTags.message("m1"))), useUnmergedTree = true)
            .fetchSemanticsNodes()
        // 利用者が読み込まれていないので、名前は「…」
        assertEquals(listOf("…"), clickables.map { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } })
    }
}
