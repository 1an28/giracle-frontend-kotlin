package com.giracle.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import androidx.core.app.NotificationCompat.MessagingStyle
import androidx.test.core.app.ApplicationProvider
import coil3.SingletonImageLoader
import com.giracle.android.data.Revision
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.PushLookup
import com.giracle.android.notify.PushServiceImpl
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.unifiedpush.android.connector.data.PushMessage
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * プッシュで起こされた直後だけサーバーにつながらなくても、通知の中身が後からそろう (D-200)。
 * 初めはだれも待ち受けていないポートへつながせ (つながらない)、通知が出てからそのポートでサーバーを始める
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushBlockedTest {
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val port = ServerSocket(0).use { it.localPort }
    private val server = MockWebServer()
    private val waits = PushLookup.retryWaitsMs
    private val requests = CopyOnWriteArrayList<String>()
    /** 閉じている間、アイコンの返事を待たせる */
    private val iconGate = CountDownLatch(1)
    @Volatile private var holdIcon = false
    @Volatile private var readTime = "2026-12-01T00:00:00.000Z"
    private val png = ByteArrayOutputStream().also {
        Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFFF00FF.toInt()) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Before fun setUp() {
        forgetFileProviderRoots()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requests += path
                if (holdIcon && "/user/icon/" in path) iconGate.await(10, TimeUnit.SECONDS)
                fun json(s: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$s}""").build()
                return when {
                    "/message/file/" in path || "/user/icon/" in path -> MockResponse.Builder().body(Buffer().write(png)).build()
                    path.endsWith("/message/p1") -> json("""{"id":"p1","channelId":"ch1","userId":"u2","content":"","createdAt":"2026-12-01T00:00:05.000Z","MessageFileAttached":[{"id":"f1","type":"image/webp","size":10}]}""")
                    path.endsWith("/get-info/ch1") -> json("""{"id":"ch1","name":"general"}""")
                    path.endsWith("/read-time/get") -> json("""[{"userId":"me","channelId":"ch1","readTime":"$readTime"}]""")
                    else -> MockResponse.Builder().code(404).body("nf").build()
                }
            }
        }
        app.graph.setServer("http://127.0.0.1:$port", true)
        app.graph.prefs.updateSettings { it.copy(autoLoadImages = true) }
        app.graph.store.appInForeground = false
        PushLookup.retryWaitsMs = listOf(700L, 700L, 700L)
        Notifier.signOut(app)
        val service = Robolectric.buildService(PushServiceImpl::class.java).create().get()
        service.onMessage(PushMessage("""{"title":"bob さんからのメンション","body":"","data":{"channelId":"ch1","messageId":"p1","type":"mention"}}""".toByteArray(), true), "default")
        // つながらなくても、分かった分ですぐ出る
        await("文だけの通知") { current() != null }
        assertEquals(listOf("(本文なし)"), style().messages.map { it.text.toString() })
        assertTrue("鳴る", rings())
    }

    @After fun tearDown() {
        iconGate.countDown()
        PushLookup.retryWaitsMs = waits
        Notifier.signOut(app)
        server.close()
        @OptIn(coil3.annotation.DelicateCoilApi::class) SingletonImageLoader.reset()
        forgetFileProviderRoots()
    }

    private fun current(): Notification? = shadowOf(nm).getNotification("ch:ch1", 0)
    private fun style() = MessagingStyle.extractMessagingStyleFromNotification(current()!!)!!
    private fun rings() = current()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun await(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!cond()) {
            check(System.nanoTime() < end) { "$what: 待っても揃わない ($requests)" }
            Thread.sleep(10)
        }
    }

    @Test fun fillsInAfterNetworkComesBack() {
        server.start(port)
        await("写真") { style().messages.any { it.dataUri != null } }
        assertFalse("鳴らし直さない", rings())
        val line = style().messages.single()
        assertEquals("u2", line.person!!.key)
        assertTrue("アイコンも取りに行く", requests.any { it.endsWith("/user/icon/u2") })
        assertEquals("送信時刻", java.time.Instant.parse("2026-12-01T00:00:05Z").toEpochMilli(), line.timestamp)
        assertEquals("#general", style().conversationTitle.toString())
        assertEquals("1 回ずつしか聞かない", 1, requests.count { it.endsWith("/message/p1") })
    }

    /** 待つ間に払われたら、出し直さない */
    @Test fun dismissedIsNotReposted() {
        nm.cancel("ch:ch1", 0)
        server.start(port)
        await("聞き直し") { requests.any { it.endsWith("/message/p1") } }
        Thread.sleep(700)
        assertNull(current())
    }

    /** ほかの端末で読んでいたと後から分かったら、消す */
    @Test fun readElsewhereIsCleared() {
        readTime = "2026-12-01T00:00:05.000Z"
        server.start(port)
        await("消える") { current() == null }
    }

    /** 文のある通知の文は変えない。その後に直されていたら、古い文に戻ってしまう (直した文を映すのは D-205) */
    @Test fun shownTextIsNotReplaced() {
        val shown = com.giracle.android.data.InAppNotice("bob", "直した文", "ch1", "p2", sender = "bob")
        kotlinx.coroutines.runBlocking {
            Notifier.post(app, shown)
            Notifier.fill(app, shown.copy(body = "元の文", senderId = "u2", createdAt = "2026-12-01T00:00:06.000Z"), alreadyRead = false)
        }
        val line = style().messages.single { it.text.toString() != "(本文なし)" }
        assertEquals("直した文", line.text.toString())
        assertEquals("ほかは足す", "u2", line.person!!.key)
    }

    private fun revise(text: String?) = Notifier.revise(app, Revision("ch1", "p1", text))

    /** 聞き直す間に直された発言 (D-205) は、足した後も直した文のまま。写真とアイコンは足す */
    @Test fun editedWhileRetryingKeepsNewText() {
        revise("直した文")
        assertEquals(listOf("直した文"), style().messages.map { it.text.toString() })
        server.start(port)
        await("写真") { style().messages.any { it.dataUri != null } }
        assertEquals("写真の後に、直した文を並べる", listOf("[画像]", "直した文"), style().messages.map { it.text.toString() })
        assertEquals("u2", style().messages.last().person!!.key)
        assertEquals("直した文", current()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertFalse("鳴らし直さない", rings())
    }

    /** 足した後に直しても映る (D-205) */
    @Test fun editedAfterFill() {
        server.start(port)
        await("写真") { style().messages.any { it.dataUri != null } }
        revise("直した文")
        assertEquals(listOf("[画像]", "直した文"), style().messages.map { it.text.toString() })
    }

    /** 足すためのアイコンを待つ間に消された発言 (D-205) を、出し直さない。ほかの発言は残る */
    @Test fun deletedWhileFillingStaysGone() {
        kotlinx.coroutines.runBlocking { Notifier.post(app, com.giracle.android.data.InAppNotice("bob", "残る文", "ch1", "p2", sender = "bob")) }
        holdIcon = true
        server.start(port)
        await("アイコンの問い合わせ") { requests.any { it.endsWith("/user/icon/u2") } }
        revise(null)
        assertEquals(listOf("残る文"), style().messages.map { it.text.toString() })
        iconGate.countDown()
        Thread.sleep(700)
        assertEquals(listOf("残る文"), style().messages.map { it.text.toString() })
        assertEquals("残る文", current()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    /** 1 つだけの発言が、聞き直す間に消された (D-205) ら、通知は戻らない */
    @Test fun deletedWhileRetryingStaysGone() {
        revise(null)
        assertNull(current())
        server.start(port)
        await("聞き直し") { requests.any { it.endsWith("/message/p1") } }
        Thread.sleep(700)
        assertNull(current())
    }
}
