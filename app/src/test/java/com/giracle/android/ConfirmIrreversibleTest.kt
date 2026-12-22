package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.CustomEmoji
import com.giracle.android.data.model.Role
import com.giracle.android.data.model.RoleRef
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.browser.ChannelBrowserScreen
import com.giracle.android.ui.channel.ChannelSettingsScreen
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.manage.ManageServerScreen
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 押し間違いを戻せない操作は、押しただけ・キャンセルでは実行されず、確かめて初めて実行される (D-154)。
 * サーバーは要らない (偽のサーバーに、消す操作の問い合わせが届いたかを見る)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ConfirmIrreversibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    /** 届いた、消す・抜ける操作 ("メソッド パス 本文") */
    private val destructive = CopyOnWriteArrayList<String>()

    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath.removePrefix("/api/").removePrefix("/")
                val data = when {
                    request.method == "DELETE" || path == "channel/kick" || path == "channel/leave" -> {
                        destructive += "${request.method} $path ${request.body?.utf8()}"
                        "{}"
                    }
                    path == "server/get-invite" -> """[{"id":7,"inviteCode":"hello123"}]"""
                    path == "user/list" -> """[{"id":"u2","name":"ボブ"}]"""
                    else -> return MockResponse.Builder().code(404).build()
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                    .body("""{"message":"ok","data":$data}""").build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
    }

    @After fun tearDown() { server.close() }

    private fun show(permissions: Role, content: @Composable () -> Unit) {
        val store = graph.store
        store.roles.value = mapOf(permissions.id to permissions)
        store.me.value = User("u1", "アリス", channelJoin = listOf(ChannelRef("ch1")), roleLink = listOf(RoleRef(permissions.id)))
        store.channels.value = listOf(Channel("ch1", "general"))
        store.customEmoji.value = listOf(CustomEmoji("e1", "parrot"))
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) {
                content()
            }
        }
        rule.waitForIdle()
    }

    /** 画面の時計を進めながら、偽のサーバーの処理も待つ (SearchScreenTest と同じ) */
    private fun await(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "10 秒待っても条件が満たされない" }
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(20)
        }
    }

    private fun idle() = repeat(15) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(20) }

    private fun dialogShown() = rule.onAllNodesWithTag(TestTags.CONFIRM_OK).fetchSemanticsNodes().isNotEmpty()

    /** [button] を押してキャンセル、もう一度押して確かめる */
    private fun confirmFlow(button: String, title: String, expected: String, scroll: Boolean = false) {
        fun press() {
            await { rule.onAllNodes(hasText(button) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            val node = rule.onNode(hasText(button) and hasClickAction())
            if (scroll) node.performScrollTo()
            node.performClick()
            await { dialogShown() }
            rule.onNode(hasText(title)).assertExists()
        }
        press()
        idle()
        assertEquals("押しただけでは実行しない", emptyList<String>(), destructive.toList())
        rule.onNodeWithTag(TestTags.CONFIRM_CANCEL).performClick()
        idle()
        assertEquals("キャンセルでは実行しない", emptyList<String>(), destructive.toList())
        press()
        rule.onNodeWithTag(TestTags.CONFIRM_OK).performClick()
        await { destructive.isNotEmpty() }
        idle()
        assertEquals(listOf(expected), destructive.toList())
    }

    @Test fun customEmoji() {
        show(Role("r", manageEmoji = true)) { ManageServerScreen() }
        confirmFlow("削除", "絵文字「:parrot:」を削除しますか？", """DELETE server/custom-emoji/delete {"emojiCode":"parrot"}""")
    }

    @Test fun invite() {
        show(Role("r", manageServer = true)) { ManageServerScreen() }
        rule.onNode(hasText("招待") and hasClickAction()).performClick()
        confirmFlow("削除", "招待コード「hello123」を削除しますか？", """DELETE server/delete-invite {"inviteId":7}""", scroll = true)
    }

    @Test fun kick() {
        show(Role("r", manageChannel = true)) { ChannelSettingsScreen("ch1") }
        rule.onNode(hasText("メンバー") and hasClickAction()).performClick()
        confirmFlow("キック", "ボブ さんをキックしますか？", """POST channel/kick {"channelId":"ch1","userId":"u2"}""")
    }

    @Test fun leaveFromSettings() {
        show(Role("r")) { ChannelSettingsScreen("ch1") }
        confirmFlow("チャンネルから退出", "#general から退出しますか？", """POST channel/leave {"channelId":"ch1"}""", scroll = true)
    }

    @Test fun leaveFromBrowser() {
        show(Role("r")) { ChannelBrowserScreen() }
        confirmFlow("退出", "#general から退出しますか？", """POST channel/leave {"channelId":"ch1"}""")
    }
}
