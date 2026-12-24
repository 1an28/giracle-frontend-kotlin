package com.giracle.android

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.down
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.up
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * メッセージの行の指での操作 (#213、D-108)。長押しの受け方を替えても、本文のリンクの上の長押しとすべらせる返信が従来と同じ動きかを、
 * 変更前 (main) とこのブランチの両方で同じテストを走らせて比べるためのもの。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class MessageGestureTest {
    @get:Rule val rule = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private var longPressed = 0
    private var replied = 0
    private var userClicks = 0

    @After fun tearDown() { scope.cancel(); server.close() }

    private fun show(content: String, header: Boolean = false) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(404).build()
        }
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-msg-gesture")
        val ep = Endpoint.parse(server.url("/").toString())!!
        val http = buildOkHttp(prefs, null)
        val st = ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
        val cb = MessageCallbacks(
            onLongPress = { longPressed++ }, onUserClick = { userClicks++ }, onChannelClick = {}, onMessageLink = { _, _ -> },
            onToggleReaction = { _, _ -> }, onReactionLongPress = { _, _ -> }, onImageClick = {}, onFileOpen = {}, onFileDownload = {}, onExpand = { _, _, _ -> },
            onSwipeReply = { replied++ },
        )
        rule.setContent {
            CompositionLocalProvider(LocalStore provides st, LocalGraph provides ApplicationProvider.getApplicationContext<GiracleApp>().graph) {
                MaterialTheme { MessageItem(Message(id = "m1", channelId = "c", userId = "u", content = content, createdAt = "2026-12-02T00:00:00.000Z"), header, false, false, false, 0, cb) }
            }
        }
    }

    private fun row() = rule.onNodeWithTag(TestTags.message("m1"))

    /** 本文の URL の上で長押ししたときの動き (main と比べる) */
    @Test fun longPressOnLink() {
        show("https://example.com/a")
        // 本文は行の左 44dp + 12dp の余白の右。文字の左端あたりを押す
        row().performTouchInput { longClick(Offset(56.dp.toPx() + 8f, 12f)) }
        // 変更前 (main) も 0 だった (D-108 で同じテストを両方で走らせて比べた)。リンクの処理が長押しを先に受ける
        assertEquals(0, longPressed)
    }

    /** 本文の文字 (リンクでない) の上で長押ししたとき */
    @Test fun longPressOnPlainText() {
        show("こんにちは")
        row().performTouchInput { longClick(Offset(56.dp.toPx() + 8f, 12f)) }
        assertEquals(1, longPressed)
    }

    /** すべらせて返信する途中で長押しの時間がたっても、メニューは開かず、離したときに返信になる */
    @Test fun swipeThenHoldDoesNotOpenMenu() {
        show("こんにちは")
        row().performTouchInput {
            down(Offset(60f, 20f))
            moveBy(Offset(100f, 0f))
            moveBy(Offset(100f, 0f))
            advanceEventTime(800)
            up()
        }
        assertEquals(0, longPressed)
        assertEquals(1, replied)
    }

    /** 頭のアイコンを指で押すと、読み上げから外しても (D-151) プロフィールを開く */
    @Test fun tapAvatarOpensProfile() {
        show("こんにちは", header = true)
        // アイコン (36dp) は行の左の余白 12dp・上の余白 8dp の内側
        row().performTouchInput { click(Offset(30.dp.toPx(), 26.dp.toPx())) }
        assertEquals(1, userClicks)
        assertEquals(0, longPressed)
    }
}
