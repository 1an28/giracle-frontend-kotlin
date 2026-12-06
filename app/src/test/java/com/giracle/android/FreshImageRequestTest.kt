package com.giracle.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.asImage
import coil3.compose.AsyncImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.giracle.android.ui.common.freshImageRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * アイコン・バナーが替わったと分かったとき (#148・#152、D-126)、表示中の画像が読み込み直されることを、
 * 読み込み役を差し替えて確かめる (サーバーは要らない)。
 * Coil の AsyncImage は、要求を作り直しても data などが同じなら読み込み直さない。それも合わせて確かめる。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class FreshImageRequestTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val calls = AtomicInteger(0)
    private val version = mutableIntStateOf(0)
    private val built = java.util.Collections.synchronizedList(mutableListOf<ImageRequest>())

    private fun show(build: (Int) -> ImageRequest) {
        val loader = ImageLoader.Builder(rule.activity).components {
            add(Interceptor { chain ->
                calls.incrementAndGet()
                SuccessResult(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImage(), chain.request, DataSource.NETWORK)
            })
        }.build()
        rule.setContent {
            val v = version.intValue
            val req = remember(v) { build(v).also { built.add(it) } }
            AsyncImage(model = req, contentDescription = null, imageLoader = loader, modifier = Modifier.size(40.dp))
        }
    }

    /** 版を進める (UI スレッドで書き、再構成させる) */
    private fun bump(v: Int) {
        version.intValue = v
        rule.waitForIdle()
        assertEquals("作り直されない", v + 1, built.size)
    }

    private fun awaitCalls(n: Int) {
        runCatching { rule.waitUntil(5_000) { calls.get() >= n } }
            .onFailure { throw AssertionError("読み込みが $n 回にならない (${calls.get()} 回、要求 ${built.size} 個: ${built.map { r -> r.memoryCacheKeyExtras }})", it) }
        rule.waitForIdle()
        assertEquals(n, calls.get())
    }

    @Test fun newVersionReloadsShownImage() {
        show { v -> freshImageRequest(rule.activity, URL, v, sizePx = 40, crossfade = false) }
        awaitCalls(1)
        bump(1)
        awaitCalls(2)
        bump(2)
        awaitCalls(3)
    }

    /** 版を入れずに要求を作り直すだけでは読み込み直されない (#148 で入れた Avatar はこうなっていた) */
    @Test fun rebuiltRequestWithSameDataDoesNotReload() {
        show { _ -> ImageRequest.Builder(rule.activity).data(URL).size(40).build() }
        awaitCalls(1)
        bump(1)
        rule.waitForIdle()
        Thread.sleep(200)
        rule.waitForIdle()
        assertEquals(1, calls.get())
    }

    private companion object {
        const val URL = "http://example.invalid/api/user/banner/u1"
    }
}
