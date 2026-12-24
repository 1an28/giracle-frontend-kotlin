package com.giracle.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.Message
import com.giracle.android.ui.channel.MessageCallbacks
import com.giracle.android.ui.channel.MessageItem
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.OpenFiles
import com.giracle.android.ui.common.ShareFiles
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** 添付のファイルを押すと、取ってきてほかのアプリで開く (D-181) */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class OpenFilesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph: AppGraph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val saved = mutableListOf<String>()
    private val content = ByteArray(200_000) { (it % 251).toByte() }
    /** 少しずつ返す (取ってきている途中を見るため) */
    @Volatile private var slow = false
    @Volatile private var code = 200
    /** 本文の途中で切る */
    @Volatile private var cut = false
    private var visible by mutableStateOf(true)

    private val pdf = FileAttached(id = "f1", actualFileName = "shiryo.pdf", type = "application/pdf", size = 200_000)
    private val doc = FileAttached(id = "f2", actualFileName = "gijiroku.txt", type = "text/plain;charset=utf-8", size = 200_000)
    private val apk = FileAttached(id = "f3", actualFileName = "app.apk", type = "application/octet-stream", size = 200_000)

    @Before fun setUp() {
        // FileProvider は置き場所を static に覚える。テストごとにキャッシュの場所が変わるので忘れさせる
        androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.let { (it.get(null) as MutableMap<*, *>).clear() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if ("message/file/" !in path) return MockResponse.Builder().code(404).build()
                requests += path.substringAfterLast('/')
                if (code != 200) return MockResponse.Builder().code(code).body("ありません").build()
                return MockResponse.Builder().body(Buffer().write(content))
                    .apply { if (slow) throttleBody(20_000, 300, TimeUnit.MILLISECONDS) }
                    .apply { if (cut) onResponseBody(SocketEffect.CloseSocket()) }
                    .build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
        OpenFiles.clear(ctx)
    }

    @After fun tearDown() {
        rule.runOnUiThread { graph.openFiles.cancel() }
        server.close()
    }

    private fun show(vararg files: FileAttached) {
        val m = Message(id = "m", channelId = "c", userId = "u", content = "資料です", createdAt = "2026-12-24T00:00:00.000Z", files = files.toList())
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) {
                MaterialTheme {
                    Surface {
                        if (visible) {
                            val scope = rememberCoroutineScope()
                            val cb = MessageCallbacks(
                                onLongPress = {}, onUserClick = {}, onChannelClick = {}, onMessageLink = { _, _ -> }, onToggleReaction = { _, _ -> },
                                onReactionLongPress = { _, _ -> }, onImageClick = {}, onExpand = { _, _, _ -> },
                                onFileOpen = { f -> graph.openFiles.open(scope, rule.activity, rule.activity.lifecycle, f) { saved += it.id } },
                                onFileDownload = { saved += it.id },
                            )
                            MessageItem(m, true, false, false, false, 0, cb)
                        }
                    }
                }
            }
        }
    }

    private fun press(f: FileAttached) = rule.onNodeWithTag(TestTags.file(f.id)).performClick()
    private fun started(): Intent? = Shadows.shadowOf(rule.activity).nextStartedActivity
    private fun idle() = graph.openFiles.current == null
    private fun waitIdle() = rule.waitUntil(15_000) { idle() }
    private fun parts() = File(ctx.cacheDir, "opened").walk().filter { it.isFile }.map { it.name }.toList()
    private fun waitProgress() = rule.waitUntil(10_000) { rule.onAllNodes(hasText("開いています ", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    private fun shot(name: String) {
        rule.waitForIdle()
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        File(File("build/screenshots").apply { mkdirs() }, "$name.png").outputStream().use { Bitmap.createBitmap(b, 0, 0, b.width, 400).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun opensInAnotherAppAndReusesTheFile() {
        show(pdf, doc)
        press(pdf); waitIdle()
        val i = started()!!
        assertEquals(Intent.ACTION_VIEW, i.action)
        assertEquals("application/pdf", i.type)
        assertTrue(i.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("content", i.data!!.scheme)
        assertArrayEquals(content, ctx.contentResolver.openInputStream(i.data!!)!!.use { it.readBytes() })
        // もう一度押すと、取り直さずに開く
        press(pdf); waitIdle()
        assertEquals(i.data, started()!!.data)
        assertEquals(listOf("f1"), requests.toList())
        // 種類の付け足し (charset) は外す
        press(doc); waitIdle()
        assertEquals("text/plain", started()!!.type)
        assertEquals(emptyList<String>(), saved)
    }

    @Test fun showsProgressAndCanBeCancelled() {
        slow = true
        show(pdf)
        press(pdf); waitProgress()
        shot("file-opening")
        rule.onNodeWithContentDescription("開くのをやめる").performClick()
        rule.waitUntil(5_000) { parts().isEmpty() }
        rule.waitForIdle()
        assertTrue(idle()); assertNull(started()); assertNull(ShadowToast.getLatestToast())
        rule.onNodeWithContentDescription("ダウンロード").assertExists()
        // やめた後も、もう一度開ける
        slow = false
        press(pdf); waitIdle()
        assertEquals("application/pdf", started()!!.type)
    }

    @Test fun leavingTheScreenStopsIt() {
        slow = true
        show(pdf)
        press(pdf); waitProgress()
        rule.runOnIdle { visible = false }
        rule.waitForIdle()
        waitIdle()
        rule.waitUntil(5_000) { parts().isEmpty() }
        assertNull(started())
    }

    /** 取り始める前に画面が終わっても、「開いている途中」のまま残らず、もう一度押せば開く */
    @Test fun leavingBeforeItStartsDoesNotBlockTheNextPress() {
        show(pdf)
        rule.runOnUiThread {
            val gone = CoroutineScope(Job() + Dispatchers.Main)
            graph.openFiles.open(gone, rule.activity, rule.activity.lifecycle, pdf) { saved += it.id }
            gone.cancel()
        }
        rule.waitForIdle()
        assertTrue(idle())
        assertEquals(emptyList<String>(), requests.toList())
        press(pdf); waitIdle()
        assertEquals("application/pdf", started()!!.type)
    }

    @Test fun pressingAnotherFileReplacesTheFirst() {
        slow = true
        show(pdf, doc)
        press(pdf); waitProgress()
        slow = false
        press(doc); waitIdle()
        assertEquals("text/plain", started()!!.type)
        // 前のものは、後から開かない (途中のファイルも残さない)
        rule.waitUntil(10_000) { parts().none { it.endsWith(".tmp") } }
        rule.waitForIdle()
        assertEquals(listOf("gijiroku.txt"), parts())
        assertNull(started())
    }

    @Test fun opensAfterComingBack() {
        slow = true
        show(pdf)
        press(pdf); waitProgress()
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val end = System.currentTimeMillis() + 15_000
        while (parts() != listOf("shiryo.pdf") && System.currentTimeMillis() < end) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(50) }
        assertEquals(listOf("shiryo.pdf"), parts())
        repeat(10) { Thread.sleep(20); rule.mainClock.advanceTimeByFrame(); Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertNull("背面のまま開いた", started())
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitIdle()
        assertEquals("application/pdf", started()!!.type)
    }

    @Test fun savesWhenItCannotOrShouldNotBeOpened() {
        Shadows.shadowOf(ctx as android.app.Application).checkActivities(true)
        show(pdf, apk)
        press(apk)
        assertEquals(listOf("f3"), saved)
        assertEquals(emptyList<String>(), requests.toList())
        press(pdf); waitIdle()
        assertEquals(listOf("f3", "f1"), saved)
        assertEquals("開けるアプリが無いので、保存します", ShadowToast.getTextOfLatestToast())
    }

    @Test fun failureIsToldAndLeavesNothing() {
        show(pdf)
        code = 404
        press(pdf); waitIdle()
        assertTrue(ShadowToast.getTextOfLatestToast(), ShadowToast.getTextOfLatestToast().startsWith("開けませんでした: 見つかりません"))
        code = 200; cut = true
        press(pdf); waitIdle()
        assertEquals(2, ShadowToast.shownToastCount())
        assertEquals(emptyList<String>(), parts())
        assertNull(started())
        // 途中までのものを、全部あるとみなさない
        cut = false
        press(pdf); waitIdle()
        assertArrayEquals(content, ctx.contentResolver.openInputStream(started()!!.data!!)!!.use { it.readBytes() })
    }

    @Test fun oldFilesAreRemoved() {
        show(pdf, doc)
        press(pdf); waitIdle()
        File(ctx.cacheDir, "opened/f1").setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000L)
        press(doc); waitIdle()
        assertEquals(listOf("gijiroku.txt"), parts())
        OpenFiles.clear(ctx)
        assertEquals(emptyList<String>(), parts())
    }

    @Test fun typesThatMustNotBeOpened() {
        Shadows.shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("pdf", "application/pdf")
        // 名前と種類のどちらか一方でも当てはまれば開かない
        assertNull(OpenFiles.openType("a.apk", "text/plain"))
        assertNull(OpenFiles.openType("請求書.pdf", "application/vnd.android.package-archive"))
        assertNull(OpenFiles.openType("a.APK. ", ""))
        assertNull(OpenFiles.openType("ca.crt", "application/octet-stream"))
        assertNull(OpenFiles.openType("ca", "Application/X-X509-CA-Cert; x=1"))
        // 種類が分からないものは、拡張子から決める
        assertEquals("application/pdf", OpenFiles.openType("a.PDF", "application/octet-stream"))
        assertEquals("application/octet-stream", OpenFiles.openType("a.unknown", ""))
    }

    @Test fun longNamesFitAndKeepTheExtension() {
        val n = ShareFiles.safeName("議".repeat(200) + ".pdf")
        assertTrue(n.toByteArray().size <= 200 && n.endsWith("議.pdf"))
        assertTrue(ShareFiles.safeName("😀".repeat(100)).let { it.toByteArray().size <= 200 && it.endsWith("😀") })
        assertEquals("a_b.txt", ShareFiles.safeName("a/b.txt"))
        assertEquals("file", ShareFiles.safeName(".."))
    }
}
