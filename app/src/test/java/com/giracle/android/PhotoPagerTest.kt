package com.giracle.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import com.giracle.android.data.model.FileAttached
import com.giracle.android.ui.channel.ImageViewer
import com.giracle.android.ui.channel.ViewedPhotos
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 大きく開いた写真を横へめくる (D-172)。画像の読み込み役を差し替え、指の動きを送って確かめる */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class PhotoPagerTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val restoration = StateRestorationTester(rule)
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    /** 読み込みの記録: 「写真の ID full」(見ている大きさ) か「fit」(隣を先に読む大きさ) */
    private val loads = CopyOnWriteArrayList<String>()
    private val fail = ConcurrentHashMap<String, Throwable>()
    private val saved = mutableListOf<String>()
    private val shared = mutableListOf<String>()
    private var viewed by mutableStateOf<ViewedPhotos?>(null)

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @After fun tearDown() {
        SingletonImageLoader.reset()
        graph.prefs.updateSettings { it.copy(autoLoadImages = true) }
    }

    private fun picture(id: String): Bitmap {
        val (w, h) = id.substringAfter(':', "800x800").split("x").map { it.toInt() }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
            val c = Canvas(b); val hue = (id.hashCode() * 47 and 0xffff) % 360
            c.drawColor(Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.4f, 0.9f)))
            val p = Paint().apply { color = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.8f, 0.5f)); style = Paint.Style.STROKE; strokeWidth = 24f }
            c.drawRect(12f, 12f, w - 12f, h - 12f, p); c.drawCircle(w / 2f, h / 2f, minOf(w, h) / 3f, p)
        }
    }

    private fun photo(id: String) = FileAttached(id = id, actualFileName = "${id.substringBefore(':')}.jpg", type = "image/jpeg")
    private fun photos(n: Int) = (1..n).map { photo("p$it") }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun show(photos: List<FileAttached>, index: Int = 0) {
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(rule.activity).components {
            add(Interceptor { chain ->
                val id = photos.first { graph.api.fileUrl(it.id) == chain.request.data.toString() }.id
                loads += id + " " + chain.request.memoryCacheKey!!.substringAfterLast('#')
                fail[id]?.let { ErrorResult(null, chain.request, it) } ?: SuccessResult(picture(id).asImage(), chain.request, DataSource.NETWORK)
            })
        }.build())
        restoration.setContent {
            var v by rememberSaveable(stateSaver = ViewedPhotos.Saver) { mutableStateOf<ViewedPhotos?>(ViewedPhotos(photos, index)) }
            viewed = v
            CompositionLocalProvider(LocalGraph provides graph) {
                MaterialTheme {
                    v?.let { ImageViewer(it, onPage = { i -> v = v?.copy(index = i) }, onDismiss = { v = null }, onSave = { f -> saved += f.id }, onShare = { f -> shared += f.id }) }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun exists(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitLoaded(id: String) = rule.waitUntil(5_000) { exists(TestTags.viewerImage(id, true)) }
    private fun touch(block: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag(TestTags.IMAGE_VIEWER).performTouchInput(block); rule.waitForIdle() }
    /** 指 1 本で (dx, dy) だけ (画面に対する割合) 動かして、止めてから離す */
    private fun TouchInjectionScope.drag(dx: Float, dy: Float = 0f, from: Offset = center) {
        down(from); repeat(20) { moveBy(Offset(width * dx / 20, height * dy / 20)) }; advanceEventTime(200); up()
    }
    private fun position() = rule.onNodeWithTag(TestTags.IMAGE_VIEWER_POSITION).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()
    /** 画像の左端と幅 (拡大・移動の後の、画面での場所) */
    private fun place(id: String): Pair<Float, Float> {
        val c = rule.onNodeWithTag(TestTags.viewerImage(id, true), useUnmergedTree = true).fetchSemanticsNode().layoutInfo.coordinates
        val a = c.localToRootOf(Offset.Zero); val b = c.localToRootOf(Offset(c.size.width.toFloat(), 0f))
        return a.x to b.x - a.x
    }
    private fun androidx.compose.ui.layout.LayoutCoordinates.localToRootOf(o: Offset) = localToRoot(o)
    private val screen get() = rule.onNodeWithTag(TestTags.IMAGE_VIEWER).fetchSemanticsNode().size.width.toFloat()

    private fun shot(name: String) {
        rule.waitForIdle()
        val v: View = ShadowDialog.getLatestDialog().window!!.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        File("build/screenshots").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 押した 1 枚から始まり、左右へめくれる。両端では止まる。保存・共有は、見ている 1 枚に効く */
    @Test fun swipeTurnsPagesAndActionsFollow() {
        show(photos(3), index = 1); waitLoaded("p2")
        assertEquals("3 枚中 2 枚目、p2.jpg", position())
        touch { drag(-0.7f) }; waitLoaded("p3")
        assertEquals("3 枚中 3 枚目、p3.jpg", position())
        rule.onNodeWithContentDescription("保存").performClick(); rule.onNodeWithContentDescription("共有").performClick()
        touch { drag(-0.7f) }
        assertEquals("3 枚中 3 枚目、p3.jpg", position())
        repeat(3) { touch { drag(0.7f) } }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        rule.onNodeWithContentDescription("保存").performClick()
        assertEquals(listOf("p3", "p1") to listOf("p3"), saved to shared)
        // 少しだけ動かして離したら、めくらない。縦に払っても閉じない (前と同じ)
        touch { drag(-0.2f) }; touch { drag(0.05f, 0.4f) }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        // 押すと閉じる
        touch { click() }; rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle()
        assertEquals(null, viewed)
    }

    /** 拡大中は、画像を動かすだけでめくらない。端に着いてから、もう一度払うとめくる。戻ると拡大は解けている */
    @Test fun zoomedPanTurnsPageOnlyFromEdge() {
        show(photos(3)); waitLoaded("p1")
        touch { doubleClick(center) }; rule.mainClock.advanceTimeBy(1_000)
        assertEquals(-0.75f * screen to 2.5f * screen, place("p1"))
        touch { drag(-0.3f) }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        assertTrue("動いた: ${place("p1")}", place("p1").first < -0.95f * screen)
        // 端を越える大きさで動かしても、1 度の指の動きでは端で止まる
        touch { drag(-0.8f, from = Offset(width * 0.95f, height / 2f)) }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        assertEquals(-1.5f * screen, place("p1").first, 1f)
        shot("photo_zoomed_edge")
        // 端から反対向きへは、画像が動く
        touch { drag(0.3f) }; assertTrue(place("p1").first > -1.3f * screen); touch { drag(-0.6f) }
        // 縦に動かしてもめくらない
        touch { drag(-0.1f, 0.3f) }; assertEquals("3 枚中 1 枚目、p1.jpg", position())
        touch { down(center); repeat(8) { moveBy(Offset(-width * 0.05f, 0f)) } }
        shot("photo_zoomed_turning")
        touch { repeat(4) { moveBy(Offset(-width * 0.05f, 0f)) }; advanceEventTime(200); up() }
        waitLoaded("p2")
        assertEquals("3 枚中 2 枚目、p2.jpg", position())
        touch { drag(0.7f) }; waitLoaded("p1")
        assertEquals(0f to screen, place("p1"))
    }

    /** 指 2 本ではめくらない。めくりかけに 2 本目を置いても、途中の位置で止まらない */
    @Test fun pinchDoesNotTurnPage() {
        show(photos(3)); waitLoaded("p1")
        touch {
            down(0, center - Offset(100f, 0f)); down(1, center + Offset(100f, 0f))
            repeat(10) { updatePointerBy(0, Offset(-30f, 0f)); updatePointerBy(1, Offset(10f, 0f)); move() }
            up(0); repeat(10) { moveBy(1, Offset(-60f, 0f)) }; up(1)
        }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        assertTrue("拡大した: ${place("p1")}", place("p1").second > 2f * screen)
        touch { doubleClick(center) }; rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle()
        assertEquals(0f to screen, place("p1"))
        // 横へ少しめくりかけてから、2 本目を置いて広げる
        touch {
            down(0, center); repeat(5) { moveBy(0, Offset(-20f, 0f)) }
            down(1, center + Offset(100f, 0f)); repeat(10) { updatePointerBy(0, Offset(-20f, 0f)); updatePointerBy(1, Offset(20f, 0f)); move() }
            up(0); up(1)
        }
        assertEquals("3 枚中 1 枚目、p1.jpg", position())
        val (x, w) = place("p1")
        assertTrue("拡大した: $x $w", w > 1.5f * screen)
        // ページの位置が戻っていれば、拡大した画像は画面を覆う
        assertTrue("$x $w", x <= 0f && x + w >= screen)
    }

    /** 失敗・404 の枚があっても、通り過ぎられる。隣の先読みも止まらない */
    @Test fun failedPhotoCanBePassed() {
        fail["p2"] = HttpException(NetworkResponse(code = 404)); fail["p3"] = java.io.IOException("offline")
        show(photos(4)); waitLoaded("p1")
        touch { drag(-0.7f) }
        rule.waitUntil(5_000) { exists(TestTags.IMAGE_GONE) }
        shot("photo_gone")
        touch { drag(-0.7f) }
        rule.waitUntil(5_000) { exists(TestTags.IMAGE_RETRY) }
        rule.waitUntil(5_000) { "p4 fit" in loads }
        // 印を押すと、閉じずに読み直す
        fail.clear(); rule.onNodeWithTag(TestTags.IMAGE_RETRY, useUnmergedTree = true).performClick(); waitLoaded("p3")
        touch { drag(-0.7f) }; waitLoaded("p4")
        assertEquals("4 枚中 4 枚目、p4.jpg", position())
    }

    /** 先に読むのは前後 1 枚まで。見ている枚が終わってから、次・前の順 */
    @Test fun preloadsOnlyNeighbors() {
        show(photos(6), index = 2); waitLoaded("p3")
        rule.waitUntil(5_000) { loads.size >= 3 }; rule.waitForIdle()
        assertEquals(listOf("p3 full", "p4 fit", "p2 fit"), loads.toList())
        touch { drag(-0.7f) }; waitLoaded("p4")
        rule.waitUntil(5_000) { "p5 fit" in loads }; rule.waitForIdle()
        assertEquals(emptyList<String>(), loads.filter { it.startsWith("p1") || it.startsWith("p6") })
    }

    /** 「画像を自動で読み込まない」設定では、見えるまで隣を読まない */
    @Test fun noPreloadWhenAutoLoadIsOff() {
        graph.prefs.updateSettings { it.copy(autoLoadImages = false) }
        show(photos(3)); waitLoaded("p1"); rule.waitForIdle(); Thread.sleep(200); rule.waitForIdle()
        assertEquals(listOf("p1 full"), loads.toList())
        touch { drag(-0.7f) }; waitLoaded("p2")
        assertEquals(listOf("p1 full", "p2 full"), loads.toList())
    }

    /** 1 枚だけなら今までどおり: 何枚目とは出さず、横に払っても動かず閉じもしない */
    @Test fun singlePhotoIsUnchanged() {
        show(photos(1)); waitLoaded("p1")
        assertEquals(false, exists(TestTags.IMAGE_VIEWER_POSITION))
        touch { down(center); repeat(8) { moveBy(Offset(-width * 0.05f, 0f)) } }
        assertEquals(0f to screen, place("p1"))
        touch { up() }; rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle()
        assertEquals(0f to screen, place("p1"))
        val node = rule.onNodeWithTag(TestTags.viewerImage("p1", true), useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(listOf("p1.jpg"), node.config[SemanticsProperties.ContentDescription])
        assertEquals(false, node.config.contains(SemanticsActions.CustomActions))
        assertEquals(listOf("p1 full"), loads.toList())
        shot("photo_single")
        touch { click() }; rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle()
        assertEquals(null, viewed)
    }

    /** 画面が作り直されても、めくった先の 1 枚に戻る */
    @Test fun restoresCurrentPhoto() {
        show(photos(5)); waitLoaded("p1")
        repeat(2) { touch { drag(-0.7f) } }; waitLoaded("p3")
        shot("photo_pager")
        restoration.emulateSavedInstanceStateRestore()
        waitLoaded("p3")
        assertEquals("5 枚中 3 枚目、p3.jpg", position())
        assertEquals(photos(5), viewed!!.photos)
        assertEquals(false, exists(TestTags.viewerImage("p1", true)))
    }

    /** 読み上げの操作でめくれる。端では、その向きの操作を出さない */
    @Test fun screenReaderActionsTurnPages() {
        show(photos(2)); waitLoaded("p1")
        fun actions(id: String) = rule.onNodeWithTag(TestTags.viewerImage(id, true), useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("次の写真"), actions("p1").map { it.label })
        rule.runOnUiThread { actions("p1").single().action() }; rule.waitForIdle(); waitLoaded("p2")
        assertEquals("2 枚中 2 枚目、p2.jpg", position())
        assertEquals(listOf("前の写真"), actions("p2").map { it.label })
        // 部品 (HorizontalPager) が出す、横へ送る操作もある
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.PageRight)).fetchSemanticsNodes().isNotEmpty() ||
            rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.PageLeft)).fetchSemanticsNodes().isNotEmpty())
    }
}
