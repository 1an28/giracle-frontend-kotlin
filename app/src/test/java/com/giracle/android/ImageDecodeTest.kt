package com.giracle.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import coil3.BitmapImage
import coil3.EventListener
import coil3.asDrawable
import coil3.decode.Decoder
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.allowHardware
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64

/**
 * アプリの画像の読み込み役 ([GiracleApp.newImageLoader]) が、minSdk (Android 8) と新しい版の両方で
 * GIF・WebP・PNG を読めることを確かめる (D-157)。AnimatedImageDecoder は API 28 からしか使えない。
 * 画像はどれも 4×4 で、1 コマ目は赤 (Pillow で作った)。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [26, 35], application = android.app.Application::class)
class ImageDecodeTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    /** 読み込みの結果と、選ばれたデコーダ */
    private fun execute(name: String, base64: String): Pair<ImageResult, Decoder?> {
        val f = File(ctx.cacheDir, name)
        f.writeBytes(Base64.getDecoder().decode(base64))
        var decoder: Decoder? = null
        val loader = GiracleApp().newImageLoader(ctx).newBuilder().eventListener(object : EventListener() {
            override fun decodeStart(request: ImageRequest, decoder0: Decoder, options: Options) {
                decoder = decoder0
            }
        }).build()
        val result = runBlocking { loader.execute(ImageRequest.Builder(ctx).data(f).allowHardware(false).build()) }
        return result to decoder
    }

    private fun load(name: String, base64: String): SuccessResult {
        val result = execute(name, base64).first
        if (result is ErrorResult) throw AssertionError("$name を読めない", result.throwable)
        return result as SuccessResult
    }

    private fun assertRed(result: SuccessResult) {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val drawable = result.image.asDrawable(ctx.resources)
        drawable.setBounds(0, 0, 4, 4)
        drawable.draw(Canvas(bitmap))
        val c = bitmap.getPixel(1, 1)
        // 非可逆の WebP があるので、幅を持たせて見る
        assertTrue("赤くない: ${Integer.toHexString(c)}", Color.red(c) > 200 && Color.green(c) < 60 && Color.blue(c) < 60)
    }

    /** Robolectric には Android 8 の GIF の復号 (android.graphics.Movie) が無いので、ここでは選ばれるデコーダまでを見る */
    @Test fun gifUsesDecoderForThisVersion() {
        val (result, decoder) = execute("a.gif", GIF_ANIMATED)
        if (Build.VERSION.SDK_INT >= 28) {
            assertTrue("$decoder", decoder is AnimatedImageDecoder)
            val image = (result as SuccessResult).image
            assertTrue("動く形で読めていない: $image", image.asDrawable(ctx.resources) is Animatable)
        } else {
            assertTrue("$decoder", decoder is GifDecoder)
        }
    }

    @Test fun animatedWebpShows() {
        val result = load("a.webp", WEBP_ANIMATED)
        // Android 8 は動く WebP を 1 コマ目の静止画にする
        assertEquals(Build.VERSION.SDK_INT >= 28, result.image !is BitmapImage)
        if (result.image is BitmapImage) assertRed(result)
    }

    @Test fun stillImagesShow() {
        assertRed(load("lossy.webp", WEBP_LOSSY))
        assertRed(load("lossless.webp", WEBP_LOSSLESS))
        assertRed(load("still.png", PNG))
    }

    private companion object {
        const val GIF_ANIMATED =
            "R0lGODlhBAAEAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAABAAEAAAICQABCBxIsCCAgAAh+QQBCgABACwAAAAABAAEAIEAAP8AAAAAAAAAAAAICQABCBxIsCCAgAA7"
        const val WEBP_ANIMATED =
            "UklGRoQAAABXRUJQVlA4WAoAAAACAAAAAwAAAwAAQU5JTQYAAAAAAAAAAABBTk1GKAAAAAAAAAAAAAMAAAMAAGQAAAJWUDhMDwAAAC8DwAAABxD9j/4HIqL/AQBBTk1GKAAAAAAAAAAAAAMAAAMAAGQAAABWUDhMDwAAAC8DwAAABxDR//4HIqL/AQA="
        const val WEBP_LOSSY = "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoEAAQAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA="
        const val WEBP_LOSSLESS = "UklGRhwAAABXRUJQVlA4TA8AAAAvA8AAAAcQ/Y/+ByKi/wEA"
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAEElEQVR4nGP8z4AATAxEcQAz0QEHOoQ+uAAAAABJRU5ErkJggg=="
    }
}
