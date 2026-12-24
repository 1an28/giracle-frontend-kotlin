package com.giracle.android

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.FileAttached
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.ShareFiles
import com.giracle.android.ui.common.rememberFileSaver
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** 写真を端末に置くとき、拡張子をサーバーが作り直した種類に合わせる (D-185) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhotoNameTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph: AppGraph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val photo = FileAttached(id = "p1", actualFileName = "trip.PNG", type = "image/webp")

    @Test fun extensionFollowsTheType() {
        fun check(expected: String, name: String, type: String) = assertEquals(expected, ShareFiles.photoName(name, type))
        check("写真.webp", "写真.png", "image/webp")
        check("写真.webp", "写真.JPG", "Image/WebP; x=1")
        check("写真.webp", "写真.heic", "image/webp")
        // 合っているものは触らない
        check("写真.webp", "写真.webp", "image/webp")
        check("写真.JPEG", "写真.JPEG", "image/jpeg")
        // 写真の拡張子でないものは、名前の一部
        check("2026.12.webp", "2026.12", "image/webp")
        check("写真.webp", "写真", "image/webp")
        check(".png.webp", ".png", "image/webp")
        check("photo.webp", "", "image/webp")
        // 写真以外・知らない種類は触らない
        check("資料.png", "資料.png", "application/pdf")
        check("a.png", "a.png", "image/x-unknown")
    }

    @Test fun savedWithTheRightExtension() {
        lateinit var save: (FileAttached) -> Unit
        rule.setContent { CompositionLocalProvider(LocalGraph provides graph) { save = rememberFileSaver() } }
        rule.runOnIdle { save(photo) }
        val dm = Shadows.shadowOf(ctx.getSystemService(DownloadManager::class.java))
        val req = Shadows.shadowOf((0L..5L).firstNotNullOf { dm.getRequest(it) })
        assertEquals("trip.webp", req.destination.lastPathSegment)
        // 通知に出す名前は、送った人の付けたまま
        assertEquals("trip.PNG", req.title.toString())
    }

    @Test fun sharedWithTheRightExtension() {
        androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.let { (it.get(null) as MutableMap<*, *>).clear() }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body("x").build() }
            server.start()
            graph.setServer(server.url("/").toString(), true)
            runBlocking { ShareFiles.share(rule.activity, graph, listOf(photo)) }
            val chooser = Shadows.shadowOf(rule.activity).nextStartedActivity
            val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
            assertEquals("trip.webp", send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!.lastPathSegment)
        }
    }
}
