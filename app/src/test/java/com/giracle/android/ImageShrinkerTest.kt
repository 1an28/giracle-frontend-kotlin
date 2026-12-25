package com.giracle.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ImageShrinker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 送る前の写真の縮小 (#28)。Robolectric の実際の画像処理 (NATIVE) で確かめる */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ImageShrinkerTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun write(bmp: Bitmap, format: Bitmap.CompressFormat, name: String): Pair<Uri, Long> {
        val f = File(ctx.cacheDir, name)
        f.outputStream().use { bmp.compress(format, 100, it) }
        return Uri.fromFile(f) to f.length()
    }

    /** 縮小の効果が分かるよう、細かい模様の画像を作る */
    private fun noisy(w: Int, h: Int, alpha: Boolean = false): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rnd = java.util.Random(1)
        val px = IntArray(w * h) { if (alpha && it % 7 == 0) Color.TRANSPARENT else (0xFF shl 24) or rnd.nextInt(0xFFFFFF) }
        b.setPixels(px, 0, w, 0, 0, w, h)
        return b
    }

    @Test fun bigJpegIsShrunkToMaxEdge() {
        val (uri, size) = write(noisy(3000, 2000), Bitmap.CompressFormat.JPEG, "big.jpg")
        val r = ImageShrinker.shrink(ctx.contentResolver, uri, "image/jpeg", size)
        assertNotNull(r)
        assertEquals(ImageShrinker.MAX_EDGE, maxOf(r!!.width, r.height))
        assertTrue("縮めた方が小さい", r.bytes.size < size)
        val decoded = BitmapFactory.decodeByteArray(r.bytes, 0, r.bytes.size)
        assertEquals(2048, decoded.width)
        assertEquals(1365, decoded.height)
    }

    @Test fun smallPngIsKept() {
        val (uri, size) = write(noisy(800, 600), Bitmap.CompressFormat.PNG, "small.png")
        assertNull(ImageShrinker.shrink(ctx.contentResolver, uri, "image/png", size))
    }

    @Test fun transparentPngIsKept() {
        val (uri, size) = write(noisy(3000, 2000, alpha = true), Bitmap.CompressFormat.PNG, "alpha.png")
        assertNull(ImageShrinker.shrink(ctx.contentResolver, uri, "image/png", size))
    }

    /** 文字の並ぶ画面。[w] は 1080 でなくてもよい */
    private fun page(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b).apply { drawColor(Color.WHITE) }
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 42f }
        for (y in 60 until h step 64) c.drawText("Line $y: meet at 18:30, code 48213", 40f, y.toFloat(), p)
        return b
    }
    private fun shrink(b: Bitmap, png: Boolean, max: Long = Long.MAX_VALUE): Pair<ImageShrinker.Result?, Long> {
        val (uri, size) = write(b, if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, "x")
        return ImageShrinker.shrink(ctx.contentResolver, uri, if (png) "image/png" else "image/jpeg", size, max) to size
    }

    /** 透過の無い大きい PNG は、D-025 のとおり縮める (D-204) */
    @Test fun bigPngIsShrunk() {
        val (r, size) = shrink(noisy(3000, 2000), png = true)
        assertEquals(2048 to 1365, r!!.width to r.height)
        assertTrue(r.bytes.size < size / 2)
    }

    /** JPEG にしても半分より小さくならない PNG (字の画面) は、くっきりしたまま送る */
    @Test fun textPngIsKept() = assertNull(shrink(page(1080, 2400), png = true).first)

    /** 角だけが透けた PNG も、黒くしない */
    @Test fun pngWithTransparentCornerIsKept() {
        val b = noisy(3000, 2000).apply { for (x in 0 until 5) for (y in 0 until 5) setPixel(2999 - x, 1999 - y, Color.TRANSPARENT) }
        assertNull(shrink(b, png = true).first)
    }

    /** 縦に長い画像は幅を残す (長辺だけで縮めると、1080×12000 の幅が 184px になり字がつぶれる) */
    @Test fun longScreenshotKeepsWidth() {
        val (r, _) = shrink(page(1080, 12000), png = false)
        if (r != null) assertTrue("${r.width}x${r.height}", r.width > 1000)
        val (big, _) = shrink(page(2160, 9000), png = false)
        assertEquals(1080 to 4500, big!!.width to big.height)
    }

    /** サーバーが作り直せない長さ (WebP の上限) の画像は、字の PNG でも作り直す */
    @Test fun tooLongForServerIsShrunk() {
        val r = shrink(page(1080, 17000), png = true).first!!
        assertTrue("${r.width}x${r.height}", r.height <= ImageShrinker.EDGE_LIMIT && r.width > 800)
    }

    /** サーバーの大きさの上限に収める。字の PNG・小さい PNG でも、元のままでは断られるなら縮める */
    @Test fun fitsServerLimit() {
        for ((b, png) in listOf(page(1080, 5000) to true, page(1080, 5000) to false, noisy(1500, 1500) to true)) {
            val r = shrink(b, png, max = 600_000).first!!
            assertTrue("${r.width}x${r.height} ${r.bytes.size}", r.bytes.size < 600_000 && r.width >= 480)
        }
    }

    @Test fun scaleRules() {
        fun size(w: Int, h: Int) = ImageShrinker.targetScale(w, h).let { Math.round(w * it) to Math.round(h * it) }
        assertEquals(2048 to 1536, size(4000, 3000)) // ふつうの写真は今までどおり
        assertEquals(1152 to 2048, size(2250, 4000))
        assertEquals(1080 to 2400, size(1080, 2400)) // スマホの画面はそのまま
        assertEquals(4320 to 1080, size(8000, 2000)) // パノラマ
        assertEquals(300 to 2000, size(300, 2000))
        for ((w, h) in listOf(1080 to 30000, 6000 to 40000, 200 to 60000, 12000 to 12000)) {
            val (a, b) = size(w, h)
            assertTrue("$a x $b", maxOf(a, b) <= 16_000 && a.toLong() * b <= 12_050_000)
        }
    }

    @Test fun gifAndWebpAreNotTargets() {
        assertTrue(!ImageShrinker.isTarget("image/gif"))
        assertTrue(!ImageShrinker.isTarget("image/webp"))
        assertTrue(ImageShrinker.isTarget("image/HEIC"))
    }

    @Test fun names() {
        assertEquals("photo.jpg", ImageShrinker.jpegName("photo.heic"))
        assertEquals("noext.jpg", ImageShrinker.jpegName("noext"))
    }
}
