package com.giracle.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.gif.AnimatedImageDecoder
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64

/** 使い捨て: Android 8 の実物で、直した読み込み役と直す前の構成の結果をログに出す (main には入れない) */
@RunWith(AndroidJUnit4::class)
class TmpEmuDecodeTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun report(label: String, loader: ImageLoader) {
        for ((name, b64) in listOf("a.gif" to GIF_ANIMATED, "a.webp" to WEBP_ANIMATED, "lossy.webp" to WEBP_LOSSY, "lossless.webp" to WEBP_LOSSLESS, "still.png" to PNG)) {
            val f = File(ctx.cacheDir, "$label-$name")
            f.writeBytes(Base64.getDecoder().decode(b64))
            val r = runBlocking { loader.execute(ImageRequest.Builder(ctx).data(f).allowHardware(false).build()) }
            val line = when (r) {
                is ErrorResult -> "ERROR ${r.throwable}"
                is SuccessResult -> {
                    val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                    val d = r.image.asDrawable(ctx.resources)
                    d.setBounds(0, 0, 4, 4)
                    d.draw(Canvas(bitmap))
                    "OK ${d.javaClass.simpleName} pixel=${Integer.toHexString(bitmap.getPixel(1, 1))}"
                }
            }
            Log.i("TMPEMU", "$label $name: $line")
        }
    }

    @Test fun fixedLoader() = report("fixed", SingletonImageLoader.get(ctx))

    @Test fun oldLoader() = report("old", ImageLoader.Builder(ctx).components { add(AnimatedImageDecoder.Factory()) }.build())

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
