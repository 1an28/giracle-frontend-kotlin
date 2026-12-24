package com.giracle.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Scale
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.Message
import com.giracle.android.ui.channel.MessageCallbacks
import com.giracle.android.ui.channel.MessageItem
import com.giracle.android.ui.channel.photoCells
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** 何枚かの写真を並べて出す (D-171)。画像の読み込み役を差し替えて、行 (MessageItem) ごと描く */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class PhotoGridTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val requests = ConcurrentHashMap<String, ImageRequest>()
    private val calls = ConcurrentHashMap<String, Int>()
    /** 読み込みを失敗させる写真 (ID → 理由)。1 回失敗したら消える */
    private val failOnce = ConcurrentHashMap<String, Throwable>()
    /** 入れてある間は、読み込みを止める */
    private var gate: CompletableDeferred<Unit>? = null
    private val opened = mutableListOf<String>()
    private val downloaded = mutableListOf<String>()

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @After fun tearDown() { gate?.complete(Unit); SingletonImageLoader.reset() }

    /** 写真の代わりの絵: 端が切れたかが見えるよう、縁を付けて丸を描く。大きさは ID の後ろ ("a:400x900") */
    private fun picture(id: String): Bitmap {
        val (w, h) = id.substringAfter(':', "600x600").split("x").map { it.toInt() }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
            val c = Canvas(b); val hue = (id.hashCode() and 0xffff) % 360
            c.drawColor(Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.4f, 0.9f)))
            val p = Paint().apply { color = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.8f, 0.5f)); style = Paint.Style.STROKE; strokeWidth = 24f }
            c.drawRect(12f, 12f, w - 12f, h - 12f, p); c.drawCircle(w / 2f, h / 2f, minOf(w, h) / 3f, p)
        }
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun show(files: List<FileAttached>, width: Int = 400, fontScale: Float = 1f) {
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(rule.activity).components {
            add(Interceptor { chain ->
                val id = files.first { graph.api.fileUrl(it.id) == chain.request.data.toString() }.id
                requests[id] = chain.request; calls.merge(id, 1, Int::plus)
                gate?.await()
                failOnce.remove(id)?.let { ErrorResult(null, chain.request, it) }
                    ?: SuccessResult(picture(id).asImage(), chain.request, DataSource.NETWORK)
            })
        }.build())
        val cb = MessageCallbacks(
            onLongPress = {}, onUserClick = {}, onChannelClick = {}, onMessageLink = { _, _ -> }, onToggleReaction = { _, _ -> }, onReactionLongPress = { _, _ -> },
<<<<<<< HEAD
            onImageClick = { photos, i -> assertEquals(files.filter { it.isImage }, photos); opened += photos[i].id }, onFileDownload = { downloaded += it.id }, onExpand = { _, _, _ -> },
=======
            onImageClick = { opened += it.id }, onFileDownload = { downloaded += it.id }, onExpand = { _, _, _ -> },
>>>>>>> origin/main
        )
        val m = Message(id = "m", channelId = "c", userId = "u", content = "写真です", createdAt = "2026-12-24T00:00:00.000Z", files = files)
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalDensity provides Density(d.density, fontScale)) {
                MaterialTheme { Surface { Box(Modifier.width(width.dp)) { MessageItem(m, true, false, false, false, 0, cb) } } }
            }
        }
    }

    private fun photo(id: String) = FileAttached(id = id, actualFileName = "${id.substringBefore(':')}.jpg", type = "image/jpeg")
    private fun photos(n: Int) = (1..n).map { photo("p$it") }
    private fun node(id: String, loaded: Boolean = true) = rule.onNodeWithTag(TestTags.image(id, loaded))
    private fun bounds(id: String, loaded: Boolean = true) = node(id, loaded).fetchSemanticsNode().boundsInRoot
    private fun exists(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitTag(tag: String) = rule.waitUntil(5_000) { exists(tag) }
    private fun waitLoaded(files: List<FileAttached>) = files.filter { it.isImage }.forEach { waitTag(TestTags.image(it.id, true)) }
    private fun markHeight(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().size.height
    private fun rowHeight() = rule.onNodeWithTag(TestTags.message("m")).fetchSemanticsNode().size.height

    /** 画面を build/screenshots に残す (見た目を人が確かめる用) */
    private fun shot(name: String) {
        rule.waitForIdle()
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        val h = (rowHeight() + 24).coerceAtMost(b.height)
        val out = File("build/screenshots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { Bitmap.createBitmap(b, 0, 0, b.width, h).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** どの枚数・幅でも、重ならず、幅に収まり、右端がそろい、どのマスも押せる大きさ (48dp) がある */
    @Test fun cellsFitAndDoNotOverlap() {
        for (w in listOf(160, 199, 320, 641, 840)) for (n in 2..40) {
            val gap = w / 80
            val c = photoCells(n, w, gap)
            assertEquals("$n 枚", n, c.size)
            assertTrue("$n 枚 幅 $w", c.all { it.left >= 0 && it.right <= w && it.width >= 48 && it.height >= 48 })
            assertEquals(w, c.maxOf { it.right })
            for (i in c.indices) for (j in 0 until i) assertTrue("$n 枚 $j と $i", !c[i].overlaps(c[j]))
        }
        // 段ごとの枚数: 最後に 1 枚だけ残さない
        fun rows(n: Int) = photoCells(n, 320, 4).groupBy(IntRect::top).values.map { it.size }
        assertEquals(listOf(2), rows(2))
        assertEquals(listOf(2, 2), rows(4))
        assertEquals(listOf(2, 3), rows(5))
        assertEquals(listOf(3, 3), rows(6))
        assertEquals(listOf(2, 2, 3), rows(7))
        assertEquals(listOf(3, 3, 3), rows(9))
    }

    /** 画像の大きさが分からないうちに枠が決まり、読み込んでも行の高さが変わらない */
    @Test fun heightIsFixedBeforeLoading() {
        gate = CompletableDeferred()
        val files = listOf(photo("a:300x1200"), photo("b:1200x300"), photo("c"), photo("d"), photo("e"))
        show(files)
        rule.waitForIdle()
        val before = rowHeight(); val cells = files.map { bounds(it.id, loaded = false) }
        gate!!.complete(Unit)
        waitLoaded(files)
        assertEquals(before, rowHeight())
        assertEquals(cells, files.map { bounds(it.id) })
    }

    /** 復号する大きさは、マスの大きさに合わせる (320dp ぶんを読まない)。マスを埋めるので FILL */
    @Test fun decodesAtCellSize() {
        val files = photos(5); show(files); waitLoaded(files)
        for (f in files) {
            val b = bounds(f.id); val r = requests.getValue(f.id)
            val size = kotlinx.coroutines.runBlocking { r.sizeResolver.size() }
            assertEquals(f.id, coil3.size.Size(b.width.toInt(), b.height.toInt()), size)
            assertEquals(Scale.FILL, r.scale)
        }
    }

    /** 押した写真が開く。読み上げは何枚目かを言う */
    @Test fun tapOpensThatPhotoAndSpeaksPosition() {
        val files = photos(12); show(files); waitLoaded(files)
        files.forEachIndexed { i, f ->
            assertEquals("12 枚中 ${i + 1} 枚目、p${i + 1}.jpg", node(f.id).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString("、"))
            node(f.id).performClick()
        }
        assertEquals(files.map { it.id }, opened)
    }

    /** 1 枚の失敗はそのマスだけに出て、押すと開かずに読み直す。読み上げは長い言葉のまま */
    @Test fun failureStaysInItsCell() {
        failOnce["p2"] = IOException("offline"); failOnce["p3"] = HttpException(NetworkResponse(code = 404))
        val files = photos(5); show(files, fontScale = 2f)
        waitTag(TestTags.IMAGE_RETRY); waitTag(TestTags.IMAGE_GONE); listOf("p1", "p4", "p5").forEach { waitTag(TestTags.image(it, true)) }
        shot("photos_failed_font2")
        // 印の高さ: 印だけなら 24dp = 48px。言葉も置けていれば、文字の行 (16sp × 2.0 = 64px) の分だけ高い
        for (mark in listOf(TestTags.IMAGE_RETRY, TestTags.IMAGE_GONE)) assertTrue(markHeight(mark) >= 48 + 8 + 64)
        val spoken = node("p2", false).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString("、")
        assertEquals("5 枚中 2 枚目、p2.jpg、読み込めませんでした、押して再読み込み", spoken)
        node("p3", false).performClick()
        node("p2", false).performClick()
        waitTag(TestTags.image("p2", true))
        assertEquals(emptyList<String>(), opened)
        assertEquals(mapOf("p1" to 1, "p2" to 2, "p3" to 1, "p4" to 1, "p5" to 1), calls.toMap())
    }

    /** 写真とほかのファイルが混ざるときは、写真をまとめて先に、ファイル (動画も) をその下に出す */
    @Test fun otherFilesGoBelow() {
        val pdf = FileAttached(id = "f", actualFileName = "資料.pdf", type = "application/pdf", size = 1234)
        val mp4 = FileAttached(id = "v", actualFileName = "動画.mp4", type = "video/mp4", size = 5_000_000)
        val files = listOf(photo("a:900x600"), pdf, photo("b:600x900"), mp4, photo("c")); show(files); waitLoaded(files)
        shot("photos_mixed")
        val bottom = listOf("a:900x600", "b:600x900", "c").maxOf { bounds(it).bottom }
        val names = listOf("資料.pdf", "動画.mp4").map { rule.onNode(androidx.compose.ui.test.hasText(it), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(names[0] >= bottom && names[1] > names[0])
    }

    /** 1 枚だけなら今までどおり (320dp まで。何枚目とは言わない) */
    @Test fun singlePhotoIsUnchanged() {
        graph.store.imageSizes.value = mapOf("a:600x600" to com.giracle.android.data.model.ImageSize(600, 600))
        val files = listOf(photo("a:600x600")); show(files); waitLoaded(files)
        shot("photos_1")
        assertEquals("a.jpg", node("a:600x600").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString())
        assertEquals(coil3.size.Size(640, 640), kotlinx.coroutines.runBlocking { requests.getValue("a:600x600").sizeResolver.size() })
    }

    /** 狭い一覧・文字 2.0 で短い言葉も入らないマスは、切れた文字を出さず印だけにする */
    @Test fun failureInNarrowPaneWithLargeFont() {
        failOnce["p2"] = IOException("offline"); failOnce["p3"] = HttpException(NetworkResponse(code = 404)); failOnce["p4"] = IllegalStateException("decode failed")
        show(photos(5), width = 260, fontScale = 2f)
        waitTag(TestTags.IMAGE_RETRY); waitTag(TestTags.IMAGE_GONE); waitTag(TestTags.IMAGE_UNSUPPORTED); waitTag(TestTags.image("p5", true))
        shot("photos_failed_font2_w260")
        for (mark in listOf(TestTags.IMAGE_GONE, TestTags.IMAGE_UNSUPPORTED)) assertEquals(48, markHeight(mark))
    }

    private fun shotOf(n: Int, width: Int = 400) {
        val shapes = listOf("900x600", "600x900", "600x600", "300x1200", "1200x300")
        val files = (1..n).map { photo("q$it:${shapes[(it - 1) % shapes.size]}") }
        show(files, width); waitLoaded(files); shot("photos_$n" + if (width == 400) "" else "_w$width")
    }
    @Test fun shot2() = shotOf(2)
    @Test fun shot3() = shotOf(3)
    @Test fun shot4() = shotOf(4)
    @Test fun shot5() = shotOf(5)
    @Test fun shot7() = shotOf(7)
    @Test fun shot10() = shotOf(10)
    /** 2 ペインなどで一覧が狭いとき: 幅に合わせて縮む */
    @Test fun narrowPane() { shotOf(5, width = 260); assertTrue((1..5).all { i -> requests.keys.first { it.startsWith("q$i:") }.let { bounds(it).right <= 260 * 2 } }) }
}
