package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.Root
import com.giracle.android.ui.common.TestTags
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ZzProbeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = System.getenv("GIRACLE_TEST_SERVER")
    private val t0 = System.currentTimeMillis()
    private fun log(s: String) = println("PROBE ${System.currentTimeMillis() - t0}ms $s")
    private fun step(ms: Long = 50) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(ms) }
    private fun pause(ms: Long) { val e = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < e) step(30) }
    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun shot(n: String) { File("build/probe").mkdirs(); File("build/probe/$n.png").outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 80, it) } }
    private fun state() = "phase=${graph.phase.value} rateLimited=${graph.prefs.rateLimited} login=${exists(TestTags.SCREEN_LOGIN)} ws=${graph.ws.state.value}"
    private fun start() {
        graph.setServer(server!!, false); graph.prefs.lastChannelId = null; graph.setForeground(true)
        kotlinx.coroutines.runBlocking { graph.signIn("admin", "password123") }
        rule.setContent { Root(graph, mutableStateOf(null)) }
        pause(1500); log("home ${state()}")
    }

    @Test fun members() {
        assumeTrue(server != null); start()
        rule.onNodeWithTag(TestTags.HOME_MEMBERS).performClick(); pause(1000); log("members open ${state()}")
        val gap = System.getenv("PROBE_GAP")?.toLong() ?: 700
        for (i in 1..14) {
            if (!exists(TestTags.SCREEN_MEMBERS) && exists(TestTags.SCREEN_LOGIN)) break
            rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(durationMillis = 200) }
            pause(gap); if (i % 2 == 0) log("swipe $i ${state()}")
        }
        shot("members_end")
        // 一覧を上へ戻って見直す
        for (i in 1..8) { if (exists(TestTags.SCREEN_LOGIN)) break; rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(durationMillis = 200) }; pause(gap) }
        log("scrolled back ${state()}"); pause(3000); log("after ${state()}")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        pause(3000); log("back ${state()}"); shot("members_back")
        graph.ws.stop(); graph.setForeground(false); graph.setForeground(true); graph.ws.start(); graph.retryLoadIfFailed()
        pause(8000); log("reopen ${state()}"); shot("members_reopen")
        val r = kotlinx.coroutines.runBlocking { runCatching { graph.api.signIn("admin", "password123") } }
        log("signIn again: $r")
    }

    @Test fun channel() {
        assumeTrue(server != null); start()
        rule.onNodeWithTag(TestTags.homeChannel("chan-big")).performClick(); pause(1500); log("channel open ${state()}")
        val gap = System.getenv("PROBE_GAP")?.toLong() ?: 700
        for (i in 1..24) {
            if (exists(TestTags.SCREEN_LOGIN)) break
            rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performTouchInput { swipeDown(durationMillis = 200) }
            pause(gap); if (i % 4 == 0) log("swipe $i n=${graph.store.history("chan-big").value.messages.size} ${state()}")
        }
        shot("channel_end")
        // 切れたことに気づかず、下へ戻って読み続ける
        for (i in 1..12) { rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performTouchInput { swipeUp(durationMillis = 200) }; pause(gap) }
        log("scrolled back ${state()}"); shot("channel_back")
        val r = kotlinx.coroutines.runBlocking { runCatching { graph.api.send("chan-big", "送信", emptyList(), null) } }
        log("send: $r")
        val s = kotlinx.coroutines.runBlocking { runCatching { graph.api.signIn("admin", "password123") } }
        log("signIn: $s ${state()}")
    }

    /** 写真のあるチャンネルを少し読み、戻ってメンバー一覧を見る。[PROBE_WARM] なら画像の控えを残した 2 回目 */
    @Test fun combo() {
        assumeTrue(server != null); start()
        rule.onNodeWithTag(TestTags.homeChannel("chan-big")).performClick(); pause(1500)
        for (i in 1..10) { rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performTouchInput { swipeDown(durationMillis = 200) }; pause(700) }
        log("read ${state()}")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; pause(800)
        rule.onNodeWithTag(TestTags.HOME_MEMBERS).performClick(); pause(1000)
        for (i in 1..8) { if (exists(TestTags.SCREEN_LOGIN)) break; rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(durationMillis = 200) }; pause(700); log("swipe $i ${state()}") }
        shot("combo"); pause(1500)
        log("end kept=${graph.prefs.kept} ${state()}")
        val s = kotlinx.coroutines.runBlocking { runCatching { graph.signIn("admin", "password123") } }
        pause(1500); log("signIn: $s ${state()}")
    }
    /** 画像の控えがある 2 回目 (プロセスは起き直した想定で、確かめの記録だけ空) */
    @Test fun warm() {
        assumeTrue(server != null); start()
        rule.onNodeWithTag(TestTags.homeChannel("chan-big")).performClick(); pause(1500)
        for (i in 1..24) { rule.onNodeWithTag(TestTags.CHANNEL_MESSAGES).performTouchInput { swipeDown(durationMillis = 200) }; pause(500) }
        log("read ${state()}")
    }
}
