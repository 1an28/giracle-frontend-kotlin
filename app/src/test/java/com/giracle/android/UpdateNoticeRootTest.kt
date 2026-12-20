package com.giracle.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.NewVersion
import com.giracle.android.ui.Root
import com.giracle.android.ui.common.LocalUpdateNoticePreview
import com.giracle.android.ui.common.TestTags
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 新しい版の知らせ (#282、D-146) を、Root の一番上に出したときの状態バーの余白。
 * 知らせが余白を受け持ち、その下の読み込みに失敗した帯 (OfflineBanner) と画面の上の帯 (TopAppBar) が、二重に空けないこと。
 * 状態バーの高さは、偽の値 (STATUS_PX) を画面に渡して作る。サーバーは MockWebServer (受信箱の読み込みだけ失敗させる)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class UpdateNoticeRootTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    private val out = File("build/screenshots").apply { mkdirs() }

    @After fun tearDown() = server.close()

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    private fun startGraph(failInbox: Boolean): AppGraph {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
                "/api/user/sign-in" -> ok("""{"userId":"u1"}""")
                "/api/user/info/u1" -> ok("""{"id":"u1","name":"me"}""")
                "/api/server/config" -> ok("{}")
                "/api/message/get-new" -> ok("{}")
                "/api/message/inbox" -> if (failInbox) MockResponse.Builder().code(500).body("""{"message":"error"}""").build() else ok("[]")
                else -> ok("[]")
            }
        }
        server.start()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.autoRetryDelaysMs = listOf(600_000L) // テストの間に自動のやり直しで帯が消えないようにする
        graph.setServer(server.url("/").toString(), false)
        graph.prefs.lastChannelId = null
        graph.setForeground(true)
        kotlinx.coroutines.runBlocking { graph.signIn("me", "pass") }
        return graph
    }

    /** 画面に、高さ STATUS_PX の状態バーがあることにする */
    private fun applyStatusBar() {
        rule.runOnUiThread {
            WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false)
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_PX, 0, 0))
                .setVisible(WindowInsetsCompat.Type.statusBars(), true)
                .build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, insets)
        }
        rule.waitForIdle()
    }

    private fun top(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun exists(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun shot(name: String) {
        rule.waitForIdle()
        val bmp = rule.onRoot().captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun start(graph: AppGraph, notice: NewVersion?) {
        rule.setContent {
            CompositionLocalProvider(LocalUpdateNoticePreview provides notice) { Root(graph, mutableStateOf(null)) }
        }
        applyStatusBar()
    }

    /** 知らせと失敗の帯が並ぶ。状態バーの余白は知らせだけが空け、帯とホームの上の帯は空けない */
    @Test fun noticeWithOfflineBanner() {
        val graph = startGraph(failInbox = true)
        graph.store.restoredFromSnapshot.value = true // 前回の内容があることにする (帯で知らせる形になる)
        start(graph, NewVersion("9.9.9", "https://example.com/r"))
        rule.waitUntil(10_000) { exists(TestTags.OFFLINE_BANNER) && exists(TestTags.SCREEN_HOME) }
        val notice = top(TestTags.HOME_UPDATE_NOTICE)
        val banner = top(TestTags.OFFLINE_BANNER)
        val home = top(TestTags.SCREEN_HOME)
        val settings = top(TestTags.HOME_SETTINGS)
        shot("18_update_with_offline_banner")
        // 知らせの押せる行 (testTag の範囲) は状態バーの下から始まる
        assertTrue("知らせ $notice が状態バーの下から", notice.top >= STATUS_PX - 0.5f)
        assertTrue("失敗の帯 $banner が知らせの直下 (状態バーの分を空けない)", banner.top <= notice.bottom + 0.5f && banner.height < STATUS_PX + 48 * 2f)
        assertTrue("ホーム $home が帯の下", home.top >= banner.bottom - 0.5f)
        // 上の帯が状態バーの分を二重に空けていれば、設定のボタンはホームの頭から STATUS_PX 以上下がる
        assertTrue("ホームの上の帯が状態バーの分を空けていない (設定のボタン $settings、ホーム $home)", settings.top - home.top < STATUS_PX)
    }

    /** 知らせだけのとき。知らせが余白を空け、ホームの上の帯は空けない。知らせが無いときは、上の帯が余白を空ける (比べるため) */
    @Test fun noticeTakesStatusBar() {
        val graph = startGraph(failInbox = false)
        start(graph, NewVersion("9.9.9", null))
        rule.waitUntil(10_000) { exists(TestTags.HOME_UPDATE_NOTICE) && exists(TestTags.HOME_SETTINGS) }
        val notice = top(TestTags.HOME_UPDATE_NOTICE)
        val home = top(TestTags.SCREEN_HOME)
        val settings = top(TestTags.HOME_SETTINGS)
        shot("19_update_status_bar")
        assertTrue("知らせ $notice が状態バーの下から", notice.top >= STATUS_PX - 0.5f)
        assertTrue("ホーム $home が知らせの下", home.top >= notice.bottom - 0.5f)
        assertTrue("ホームの上の帯が状態バーの分を空けていない (設定のボタン $settings、ホーム $home)", settings.top - home.top < STATUS_PX)
    }

    /** 比べるため: 知らせが無いときは、ホームの上の帯が状態バーの余白を空ける (偽の状態バーが効いていることの確かめ) */
    @Test fun withoutNoticeTopBarTakesStatusBar() {
        val graph = startGraph(failInbox = false)
        start(graph, null)
        rule.waitUntil(10_000) { exists(TestTags.HOME_SETTINGS) }
        val home = top(TestTags.SCREEN_HOME)
        val settings = top(TestTags.HOME_SETTINGS)
        assertTrue("知らせを出していない", !exists(TestTags.HOME_UPDATE_NOTICE))
        assertTrue("ホームの上の帯が状態バーの分を空ける (設定のボタン $settings、ホーム $home)", settings.top - home.top >= STATUS_PX)
    }

    private companion object {
        const val STATUS_PX = 80 // xhdpi で 40dp。上の帯の中のボタンの上の余白 (約 8dp = 16px) より十分大きい
    }
}
