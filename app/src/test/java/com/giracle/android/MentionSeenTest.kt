package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.InboxItem
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** 自分宛ての発言は、画面で見るまで通知の一覧 (受信箱) に残る (#313、D-167)。偽のサーバー (履歴と受信箱の既読に答える) で画面を開く */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class MentionSeenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    /** サーバーが持つ発言 (古い順) */
    @Volatile private var stored = listOf<Message>()
    /** サーバーに既読を送った発言 */
    private val sentRead = CopyOnWriteArrayList<String>()
    @Volatile private var failRead = false
    /** 読み込み直したときに返す受信箱 */
    @Volatile private var serverInbox = listOf<String>()

    private fun time(i: Int) = java.time.Instant.parse("2026-12-22T00:00:00Z").plusSeconds(i * 10L).toString()
    private fun msg(i: Int, content: String = "発言 $i " + "長".repeat(80)) = Message(id = "m$i", channelId = "ch", userId = "u1", content = content, createdAt = time(i))

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path.endsWith("message/inbox/read")) {
                    if (failRead) return MockResponse.Builder().code(503).build()
                    sentRead += Json.parseToJsonElement(request.body!!.utf8()).jsonObject["messageId"]!!.jsonPrimitive.content
                    return ok(""""ok"""")
                }
                // 読み込み直し (resync) の応答。受信箱以外は空
                when {
                    path.endsWith("message/inbox") -> return ok(serverInbox.joinToString(",", "[", "]") { """{"type":"mention","messageId":"$it","happendAt":"${time(0)}","Message":{"id":"$it","channelId":"ch","userId":"u1","content":"x","createdAt":"${time(0)}"}}""" })
                    path.contains("user/info") -> return ok("""{"id":"me","name":"me","ChannelJoin":[{"channelId":"ch"}]}""")
                    path.endsWith("channel/list") || path.endsWith("read-time/get") -> return ok("[]")
                    path.endsWith("message/get-new") -> return ok("{}")
                }
                if (!path.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                val q = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                fun str(k: String) = q[k]?.jsonPrimitive?.contentOrNull
                val all = stored
                val from = str("messageIdFrom")?.let { id -> all.first { it.id == id }.createdAt } ?: str("messageTimeFrom")
                val list = if (str("fetchDirection") == "newer") all.filter { from == null || it.createdAt >= from }.take(30)
                else all.filter { from == null || it.createdAt <= from }.takeLast(30)
                val json = list.reversed().joinToString(",") { """{"id":"${it.id}","channelId":"ch","userId":"${it.userId}","content":"${it.content}","createdAt":"${it.createdAt}"}""" }
                return ok("""{"history":[$json],"atTop":${list.firstOrNull() == all.first()},"atEnd":${list.lastOrNull() == all.last()}}""")
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = "me", name = "me", channelJoin = listOf(ChannelRef("ch")))
        graph.store.channels.value = listOf(Channel("ch", "一つ目"))
        graph.store.users.value = mapOf("u1" to User(id = "u1", name = "alice"), "me" to User(id = "me", name = "me"))
    }

    private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    @After fun tearDown() {
        server.close()
        Drafts.clear(ctx)
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    /** [n] 件のチャンネルを開く。[readUntil] まで既読で、[mentions] は受信箱に入っている */
    private fun open(n: Int, readUntil: Int = n - 1, jumpTo: String? = null, mentions: List<Int> = emptyList()) {
        stored = (0 until n).map { msg(it) }
        graph.store.readTimes.value = mapOf("ch" to time(readUntil))
        graph.store.readTimesBefore.value = mapOf("ch" to time(readUntil))
        graph.store.inbox.value = mentions.map { item(msg(it)) }
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) { ChannelScreen("ch", jumpTo) }
        }
        val end = System.currentTimeMillis() + 10_000
        while (stored.none { exists(TestTags.message(it.id)) }) { check(System.currentTimeMillis() < end) { "一覧が出ない" }; step() }
        settle()
    }

    private fun item(m: Message) = InboxItem(type = "mention", messageId = m.id, message = m, happendAt = m.createdAt)
    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun step() { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    private fun settle() = repeat(12) { step() }
    private fun scrollTo(index: Int) = rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performScrollToIndex(index)
    private fun arrive(m: Message) { rule.runOnIdle { stored = stored + m; graph.store.addMessage(m); graph.store.inbox.value += item(m) }; settle() }
    private fun inbox() = graph.store.inbox.value.map { it.message.id }

    /** 受信箱が [left] だけになり、[read] の既読がサーバーに届くまで待つ (通信は本物の時間で進むので、決まった回数では足りないことがある) */
    private fun awaitRead(left: List<String>, vararg read: String) {
        val end = System.currentTimeMillis() + 10_000
        while ((inbox() != left || sentRead.size < read.size) && System.currentTimeMillis() < end) step()
        assertEquals(left, inbox()); assertRead(*read)
    }

    private fun assertRead(vararg ids: String) {
        assertEquals("サーバーに送った既読", ids.toList(), sentRead.toList())
    }

    /** 上を読んでいる間に届いたものは、見るまで残る。「最新へ」で見えたら消える */
    @Test fun arrivalWhileReadingAboveStaysUntilSeen() {
        open(40)
        scrollTo(8); settle()
        arrive(msg(100))
        assertEquals(listOf("m100"), inbox()); assertRead()
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick(); settle()
        rule.onNodeWithTag(TestTags.message("m100")).assertIsDisplayed()
        awaitRead(emptyList(), "m100")
    }

    /** 未読が多く、画面の外にあるものは残る。「最新へ」で飛び越しても残り、そこへ行けば消える */
    @Test fun offscreenUnreadStaysEvenWhenSkipped() {
        open(60, readUntil = 31, mentions = listOf(45, 59))
        assertEquals("開いただけ", listOf("m45", "m59"), inbox()); assertRead()
        while (!graph.store.history("ch").value.atEnd) step()
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick(); settle()
        assertEquals("最新は見えた。途中は飛び越した", listOf("m45"), inbox()); awaitRead(listOf("m45"), "m59")
        scrollTo(graph.store.history("ch").value.messages.indexOfFirst { it.id == "m45" }); settle()
        awaitRead(emptyList(), "m59", "m45")
    }

    /** 一瞬通り過ぎただけのものは残る */
    @Test fun passingByQuicklyStays() {
        open(60, mentions = listOf(40))
        assertEquals(listOf("m40"), inbox())
        scrollTo(19); repeat(2) { step() }
        rule.onNodeWithTag(TestTags.message("m40")).assertIsDisplayed()
        scrollTo(0); settle()
        assertEquals(listOf("m40"), inbox()); assertRead()
    }

    /** 最下部にいるときに届いたもの・通知から開いたものは、見えているので消える */
    @Test fun visibleOnesAreRead() {
        open(60, jumpTo = "m20", mentions = listOf(20))
        rule.onNodeWithTag(TestTags.message("m20")).assertIsDisplayed()
        awaitRead(emptyList(), "m20")
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick()
        while (!exists(TestTags.message("m59"))) step()
        settle()
        arrive(msg(100)); settle()
        rule.onNodeWithTag(TestTags.message("m100")).assertIsDisplayed()
        awaitRead(emptyList(), "m20", "m100")
    }

    /** 画面より長いものも、読み進めれば消える (いつまでも残らない) */
    @Test fun tallMessageIsReadToo() {
        open(40)
        scrollTo(8); settle()
        arrive(msg(100, (1..200).joinToString("\\n") { "行 $it" }))
        assertEquals(listOf("m100"), inbox())
        rule.onNodeWithTag(TestTags.CHANNEL_JUMP_LATEST).performClick(); settle()
        awaitRead(emptyList(), "m100")
    }

    /** 画面が前面でない間は消さない。戻って見えていれば消える */
    @Test fun notReadInBackground() {
        open(40)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        stored = stored + msg(100)
        graph.store.addMessage(msg(100)); graph.store.inbox.value += item(msg(100))
        repeat(12) { rule.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(10) }
        assertEquals(listOf("m100"), inbox()); assertRead()
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED); settle(); settle()
        rule.onNodeWithTag(TestTags.message("m100")).assertIsDisplayed()
        awaitRead(emptyList(), "m100")
    }

    /** 見たのにサーバーへ送れなかったものは、読み込み直しで一覧へ戻さず、送り直す。まだ見ていないものは出る */
    @Test fun unsentReadDoesNotComeBack() {
        failRead = true
        open(40, mentions = listOf(39))
        assertEquals(emptyList<String>(), inbox()); assertRead()
        failRead = false
        // 離れた所を読んでいる (見えていれば、また見たことになって消えるだけ)
        scrollTo(15); settle()
        serverInbox = listOf("m39", "m5")
        runBlocking { graph.store.resync() }; settle()
        awaitRead(listOf("m5"), "m39")
    }
}
