package com.giracle.android

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.channel.ChannelScreen
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 前回の内容を出した直後、一覧の位置を見始める前に最新が届いたとき (D-165)。
 * 画面の処理 (LaunchedEffect) が、一覧を並べるより先に動く順番でだけ起きる。v2 のテスト規則は並べてから動かすので、すぐ動かす古い規則を使う。
 * 最新が届く時機は決めきれず、起きない回もあるので、[ROUNDS] 回流す (直した後は、どの時機でも通る)
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class UnreadStartFastRefreshTest(@Suppress("unused") private val round: Int) {
    @Suppress("DEPRECATION")
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private fun time(i: Int) = java.time.Instant.parse("2026-12-22T00:00:00Z").plusSeconds(i * 10L).toString()

    private fun frame() { rule.mainClock.advanceTimeByFrame(); Shadows.shadowOf(Looper.getMainLooper()).idle() }

    @After fun tearDown() {
        server.close()
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    /** 既読 25 件・未読 10 件が前回の内容にあり、増えたのは 1 件 */
    @Test fun showsUnreadStart() {
        val ids = (0 until 25).map { "o$it" } + (0..10).map { "n$it" }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.url.encodedPath.endsWith("get-history/ch")) return MockResponse.Builder().code(404).build()
                val list = ids.indices.reversed().joinToString(",") { """{"id":"${ids[it]}","channelId":"ch","userId":"u1","content":"${ids[it]}","createdAt":"${time(it)}"}""" }
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"message":"ok","data":{"history":[$list],"atTop":true,"atEnd":true}}""").build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = null // 入っていると restore は何もしない
        val me = User(id = "me", name = "me", channelJoin = listOf(ChannelRef("ch")))
        graph.store.restore(
            Snapshot(
                userId = "me", me = me, channels = listOf(Channel("ch", "一つ目")), users = listOf(User(id = "u1", name = "alice"), me),
                readTimes = mapOf("ch" to time(24)), hasNew = mapOf("ch" to true),
                histories = mapOf("ch" to ids.dropLast(1).mapIndexed { i, id -> Message(id = id, channelId = "ch", userId = "u1", content = id, createdAt = time(i)) }.reversed()),
            ),
        )
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides Navigator()) { ChannelScreen("ch", null) }
        }
        val end = System.currentTimeMillis() + 10_000
        while (graph.store.history("ch").value.fromCache) { check(System.currentTimeMillis() < end) { "最新が届く" }; frame(); Thread.sleep(3) }
        repeat(120) { frame() }
        assertEquals("見ていないのに既読になった", true, graph.store.hasNew.value["ch"])
        rule.onNodeWithTag(TestTags.message("n0")).assertIsDisplayed()
    }

    companion object {
        private const val ROUNDS = 8
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun rounds(): List<Array<Any>> = List(ROUNDS) { arrayOf(it) }
    }
}
