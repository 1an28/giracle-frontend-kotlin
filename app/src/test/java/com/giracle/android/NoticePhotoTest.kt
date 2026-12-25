package com.giracle.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import androidx.core.app.NotificationCompat.MessagingStyle
import androidx.test.core.app.ApplicationProvider
import coil3.SingletonImageLoader
import com.giracle.android.data.ChatStore
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.Message
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.PushLookup
import com.giracle.android.notify.PushServiceImpl
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 写真の発言は、通知に写真を出す (D-189)。先に文だけで出し、取れたら鳴らさずに差し替える。サーバーは偽のもの */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticePhotoTest {
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val root = File(app.cacheDir, "notice")
    /** 写真の応答を止める栓 */
    @Volatile private var gate = CountDownLatch(0)
    private val png = ByteArrayOutputStream().also {
        Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFFF00FF.toInt()) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Before fun setUp() {
        forgetFileProviderRoots()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                fun json(s: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(s).build()
                if ("/message/file/" in path) {
                    requests += path.substringAfterLast('/')
                    gate.await(20, TimeUnit.SECONDS)
                    return when {
                        path.endsWith("flaky") && requests.size == 1 -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                        path.endsWith("gif") -> MockResponse.Builder().body(Buffer().write(Base64.getDecoder().decode("R0lGODlhAQABAIAAAP8AAP///yH5BAAAAAAALAAAAAABAAEAAAICRAEAOw=="))).build()
                        path.endsWith("gone") -> MockResponse.Builder().code(404).body("nf").build()
                        else -> MockResponse.Builder().body(Buffer().write(png)).build()
                    }
                }
                if (path.endsWith("/message/p1")) return json("""{"message":"ok","data":{"id":"p1","channelId":"ch1","userId":"u2","content":"","createdAt":"2026-12-01T00:00:00.000Z","MessageFileAttached":[{"id":"f-push","type":"image/webp","size":10}]}}""")
                return MockResponse.Builder().code(404).body("nf").build()
            }
        }
        server.start()
        app.graph.setServer(server.url("/").toString(), true)
        app.graph.prefs.updateSettings { it.copy(autoLoadImages = true) }
        metered(false)
        Notifier.signOut(app)
    }

    @After fun tearDown() {
        gate.countDown()
        Notifier.signOut(app)
        server.close()
        @OptIn(coil3.annotation.DelicateCoilApi::class) SingletonImageLoader.reset()
        forgetFileProviderRoots()
    }

    private fun metered(on: Boolean) = shadowOf(app.getSystemService(ConnectivityManager::class.java)).setDefaultNetworkActive(true).also {
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                if (on) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
    }

    private fun image(id: String, size: Long = 10) = FileAttached(id = id, type = "image/webp", size = size)
    private fun post(id: String, text: String = "", vararg files: FileAttached, ch: String = "ch1") = runBlocking {
        val m = Message(id = id, channelId = ch, userId = "u2", content = text, createdAt = "2026-12-01T00:00:00.000Z", files = files.toList())
        Notifier.post(app, InAppNotice("bob", app.graph.store.summaryOf(m), ch, id, sender = "bob", channelName = "general", createdAt = m.createdAt, photo = ChatStore.photoOf(m)))
    }

    private fun current(ch: String = "ch1"): Notification? = shadowOf(nm).getNotification("ch:$ch", 0)
    private fun lines(ch: String = "ch1") = current(ch)?.let { MessagingStyle.extractMessagingStyleFromNotification(it)!!.messages }.orEmpty()
    /** 写真の行は「写真」、ほかは文 */
    private fun shown(ch: String = "ch1") = lines(ch).map { if (it.dataUri != null) "写真" else it.text.toString() }
    private fun files() = root.walk().filter { it.isFile }.map { it.name }.toList().sorted()
    private fun rings() = current()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun close() { gate = CountDownLatch(1) }
    private fun await(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!cond()) {
            check(System.nanoTime() < end) { "$what: 待っても揃わない (${shown()}, ${files()}, $requests)" }
            Thread.sleep(10)
        }
    }
    /** 栓を開けた後、差し替えが来ないことを見るための間 */
    private fun settle() = Thread.sleep(700)

    @Test fun textFirstThenPhotoWithoutRinging() {
        close()
        post("m1", "", image("f1"))
        assertEquals(listOf("[画像]"), shown())
        assertTrue(rings())
        gate.countDown()
        await("写真") { shown() == listOf("写真") }
        assertFalse(rings())
        val line = lines().single()
        assertEquals("image/webp", line.dataMimeType)
        // 取れた URI から読めて、小さくなっている
        val b = app.contentResolver.openInputStream(line.dataUri!!)!!.use { BitmapFactory.decodeStream(it) }
        assertEquals(720 to 360, b.width to b.height)
        // 続きの発言でも、前の写真は残る。取り直さない
        post("m2", "見て")
        assertEquals(listOf("写真", "見て"), shown())
        assertEquals(listOf("f1"), requests.toList())
    }

    /** 本文や枚数も落とさない。通知に出すのは最初の写真だけ */
    @Test fun keepsTextAndCount() {
        post("m1", "旅行", image("f1"))
        await("本文つき") { shown() == listOf("写真", "旅行") }
        post("m2", "", image("f2"), image("f3"), ch = "ch2")
        await("2 枚") { shown("ch2") == listOf("写真", "[画像 2 件]") }
        post("m3", "", image("gif"), ch = "ch3")
        await("GIF") { shown("ch3") == listOf("写真") }
        assertEquals(listOf("f1", "f2", "gif"), requests.toList())
    }

    @Test fun textStaysWhenPhotoIsNotAvailable() {
        post("m1", "", image("gone"))
        await("問い合わせ") { requests.size == 1 }
        settle()
        assertEquals(listOf("[画像]"), shown())
        app.graph.prefs.updateSettings { it.copy(autoLoadImages = false) }
        post("m2", "", image("off"))
        app.graph.prefs.updateSettings { it.copy(autoLoadImages = true) }
        post("m3", "", image("huge", 21L * 1024 * 1024))
        metered(true)
        post("m4", "", image("big", 6L * 1024 * 1024))
        settle()
        assertEquals(listOf("gone"), requests.toList())
        post("m5", "", image("small", 1024))
        await("従量制でも小さければ出す") { shown().last() == "写真" }
        assertEquals(listOf("m5.webp"), files())
    }

    /** 待つ間に消えた通知は出し直さない: 払った・既読・払った知らせが届く前 */
    @Test fun doesNotComeBack() {
        val gone = listOf<(String) -> Unit>(
            { nm.cancel("ch:ch1", 0); Notifier.forgetChannel(app, "ch1") },
            { Notifier.cancelRead(app, mapOf("ch1" to "2026-12-01T00:00:00.000Z")) },
            { nm.cancel("ch:ch1", 0) },
            { Notifier.signOut(app) },
        )
        gone.forEachIndexed { i, act ->
            close()
            post("m$i", "", image("f$i"))
            await("問い合わせ $i") { requests.size == i + 1 }
            act("ch1")
            assertNull("$i", current())
            gate.countDown()
            settle()
            assertNull("$i 番目の消し方で戻った", current())
            assertEquals("$i", emptyList<String>(), files())
            Notifier.signOut(app)
        }
    }

    /** 通知が消えたら写真も消える。ほかのチャンネルのものは残る */
    @Test fun filesFollowTheNotification() {
        post("m1", "", image("f1")); post("n1", "", image("f2"), ch = "ch2"); post("o1", "", image("f3"), ch = "ch3")
        await("3 つ") { files().size == 3 }
        Notifier.forgetChannel(app, "ch1")
        assertEquals(listOf("n1.webp", "o1.webp"), files())
        Notifier.cancelRead(app, mapOf("ch2" to "2026-12-01T00:00:00.000Z"))
        assertEquals(listOf("o1.webp"), files())
        // 古くなって通知から落ちた発言のもの
        (1..8).forEach { post("x$it", "文 $it", ch = "ch3") }
        assertEquals(emptyList<String>(), files())
    }

    /** ログアウトで、会話の通知も写真も消える (次の人に見えない) */
    @Test fun signOutLeavesNothing() {
        post("m1", "", image("f1"))
        await("写真") { files().size == 1 }
        val before = app.graph.store
        before.sessionExpired.value = true
        await("ログアウト") { app.graph.store !== before }
        assertNull(current())
        assertFalse(root.exists() && root.walk().any { it.isFile })
        post("m2", "次の人")
        assertEquals(listOf("次の人"), shown())
    }

    /** 失敗の知らせに替わった通知を、遅れて届いた写真で上書きしない */
    @Test fun doesNotReplaceError() {
        close()
        post("m1", "", image("f1"))
        await("問い合わせ") { requests.size == 1 }
        Notifier.postError(app, "返信を送れませんでした", "ch:ch1")
        gate.countDown()
        settle()
        assertEquals("返信を送れませんでした", current()!!.extras.getString(Notification.EXTRA_TITLE))
    }

    /** 回線の失敗なら、間をおいてやり直す。断られたものはやり直さない (D-200) */
    @Test fun retriesNetworkFailureOnly() {
        val waits = PushLookup.retryWaitsMs
        PushLookup.retryWaitsMs = listOf(100L)
        try {
            post("m1", "", image("flaky"))
            await("写真") { shown() == listOf("写真") }
            assertEquals(listOf("flaky", "flaky"), requests.toList())
            post("m2", "", image("gone"))
            settle()
            assertEquals(listOf("flaky", "flaky", "gone"), requests.toList())
        } finally {
            PushLookup.retryWaitsMs = waits
        }
    }

    /** プッシュの道 */
    @Test fun pushShowsPhoto() {
        app.graph.store.appInForeground = false
        val service = Robolectric.buildService(PushServiceImpl::class.java).create().get()
        service.onMessage(PushMessage("""{"title":"bob さんからのメンション","body":"","data":{"channelId":"ch1","messageId":"p1","type":"mention"}}""".toByteArray(), true), "default")
        await("写真") { shown() == listOf("写真") }
        assertNotNull(current())
        assertEquals(listOf("f-push"), requests.toList())
    }

    /** Android 8 の通知は会話に写真を出せないので、取りに行かない */
    @Test @Config(sdk = [26]) fun notOnAndroid8() {
        post("m1", "", image("f1"))
        settle()
        assertEquals(listOf("[画像]"), shown())
        assertEquals(emptyList<String>(), requests.toList())
    }
}
