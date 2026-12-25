package com.giracle.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.SuccessResult
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.PushServiceImpl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.unifiedpush.android.connector.data.PushMessage
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * 同じチャンネルへ続けて届いた通知を、1 件ごとに鳴らさない (D-161)。鳴るかどうかは、通知の「1 回だけ鳴らす」の印で見る
 * (印があると、通知欄に出ている間の更新では鳴らない)。サーバーには届かない宛先を使う
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotifierAlertTest {
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val channels = listOf("ch1", "ch2")

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.graph.setServer("http://127.0.0.1:9/", false)
        channels.forEach { Notifier.cancelChannel(app, it) }
    }

    @After fun tearDown() {
        channels.forEach { Notifier.cancelChannel(app, it) }
        @OptIn(coil3.annotation.DelicateCoilApi::class) SingletonImageLoader.reset()
    }

    private fun notice(id: String, ch: String = "ch1", forMe: Boolean = false, senderId: String? = null, t: String? = null) =
        InAppNotice("bob", "本文 $id", ch, id, sender = "bob", senderId = senderId, channelName = "general", createdAt = t, forMe = forMe)

    private fun current(ch: String = "ch1"): Notification? = shadowOf(nm).getNotification("ch:$ch", 0)
    private fun texts(ch: String = "ch1"): List<String> = current(ch)
        ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)!!.messages.map { m -> m.text.toString() } }.orEmpty()
    private fun rings(ch: String = "ch1") = current(ch)!!.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun post(n: InAppNotice): Boolean {
        runBlocking { Notifier.post(app, n) }
        return rings(n.channelId!!)
    }
    private fun pass(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** 最初の 1 件は鳴り、続く分は鳴らずに中身だけ増える。間は「前に鳴らしてから」で数え、続いていても 20 秒ごとに鳴る */
    @Test fun followUpsAreQuietButListed() {
        assertTrue(post(notice("m1")))
        pass(10_000)
        assertFalse(post(notice("m2")))
        pass(9_900)
        assertFalse(post(notice("m3")))
        assertEquals(listOf("本文 m1", "本文 m2", "本文 m3"), texts())
        pass(200)
        assertTrue(post(notice("m4")))
        assertEquals(4, texts().size)
    }

    /** 自分宛ては、ふつうの新着が鳴った直後でも、間引かれている間でも鳴る。自分宛てどうしは 5 秒 */
    @Test fun forMeIsNotHiddenByOrdinary() {
        assertTrue(post(notice("m1")))
        assertFalse(post(notice("m2")))
        assertTrue(post(notice("m3", forMe = true)))
        pass(4_900)
        assertFalse(post(notice("m4", forMe = true)))
        pass(200)
        assertTrue(post(notice("m5", forMe = true)))
        // 自分宛てが鳴った後のふつうの新着は間引く
        assertFalse(post(notice("m6")))
        assertEquals(6, texts().size)
    }

    @Test fun channelsAreCountedSeparately() {
        assertTrue(post(notice("m1")))
        assertTrue(post(notice("n1", ch = "ch2")))
        assertFalse(post(notice("m2")))
        assertFalse(post(notice("n2", ch = "ch2")))
    }

    /** 払った・開いた・ほかの端末で読んだ・通知から返信した後の 1 件は鳴る */
    @Test fun ringsAgainAfterDismissOrRead() {
        val t = "2026-12-01T00:00:0"
        assertTrue(post(notice("m1", t = "${t}1Z")))
        Notifier.forgetChannel(app, "ch1")
        assertTrue(post(notice("m2", t = "${t}2Z")))
        Notifier.cancelChannel(app, "ch1")
        assertTrue(post(notice("m3", t = "${t}3Z")))
        Notifier.cancelRead(app, mapOf("ch1" to "${t}3Z"))
        assertTrue(post(notice("m4", t = "${t}4Z")))
        Notifier.keepAfterReply("ch1")
        runBlocking { Notifier.appendOwnReply(app, "ch1", "返事") }
        assertTrue(post(notice("m5", t = "${t}5Z")))
    }

    /** 同時に届いても、鳴るのは 1 回で、どれも一覧に出る */
    @Test fun simultaneousArrivalsRingOnce() = runBlocking {
        (1..6).map { i -> async(Dispatchers.Default) { Notifier.post(app, notice("m$i")) } }.awaitAll()
        assertEquals((1..6).map { "本文 m$it" }.toSet(), texts().toSet())
        assertFalse(rings())
        assertFalse(post(notice("m7")))
    }

    /** 先に届いた方がアイコンを待つ間に次が出ても、古い中身で上書きしない。待つ間に払われても、まだ出ていない分は出る */
    @Test fun slowIconDoesNotDropNewerMessage() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        @OptIn(coil3.annotation.DelicateCoilApi::class) SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(app).components {
                add(Interceptor { chain ->
                    if (calls.getAndIncrement() == 0) gate.await()
                    SuccessResult(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImage(), chain.request, DataSource.NETWORK)
                })
            }.build(),
        )
        val slow = launch(Dispatchers.Default) { Notifier.post(app, notice("m1", senderId = "slow-user")) }
        await { calls.get() == 1 }
        Notifier.forgetChannel(app, "ch1")
        Notifier.post(app, notice("m2"))
        assertEquals(listOf("本文 m1", "本文 m2"), texts())
        assertTrue(rings())
        Notifier.post(app, notice("m3"))
        gate.complete(Unit)
        slow.join()
        assertEquals(listOf("本文 m1", "本文 m2", "本文 m3"), texts())
        assertFalse(rings())
    }

    /**
     * 常時接続の道。「すべての新着」のときのメンションは、同じメッセージがふつうの新着 → 自分宛ての順で 2 回届く。
     * 先の方が間引かれても、後の方で鳴る
     */
    @Test fun webSocketMentionRingsAfterThrottledCopy() {
        val store = app.graph.store
        store.restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me")))
        store.notificationConfig.value = store.notificationConfig.value.copy(enabled = true, mode = "all")
        store.appInForeground = false
        // Notifier が知らせを受け取り始めるまで待つ (始まる前の知らせは届かない)
        await { (store.notices as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount.value > 0 }
        fun json(id: String) = AppJson.encodeToJsonElement(
            Message.serializer(), Message(id = id, channelId = "ch1", userId = "u2", content = id, createdAt = "2026-12-01T00:00:00.000Z"),
        )
        fun ws(signal: String, d: kotlinx.serialization.json.JsonElement) = runBlocking { store.handle(WsFrame(signal, d)) }
        ws("message::SendMessage", json("m1"))
        await { texts().size == 1 }
        assertTrue(rings())
        ws("message::SendMessage", json("m2"))
        await { texts().size == 2 }
        assertFalse(rings())
        ws("inbox::Added", buildJsonObject { put("type", "mention"); put("message", json("m2")) })
        await { rings() }
        assertEquals(listOf("m1", "m2"), texts())
    }

    /** プッシュの道。種類 (`data.type`) が message なら間引き、メンションは鳴る。種類が無ければ自分宛てとみなす */
    @Test fun pushUsesType() {
        val service = Robolectric.buildService(PushServiceImpl::class.java).create().get()
        app.graph.store.appInForeground = false
        fun push(id: String, type: String?) {
            val before = texts().size
            val t = type?.let { ""","type":"$it"""" }.orEmpty()
            service.onMessage(PushMessage("""{"title":"bob さんからの通知","body":"$id","data":{"channelId":"ch1","messageId":"$id"$t}}""".toByteArray(), true), "default")
            await { texts().size == before + 1 }
        }
        push("p1", "message")
        assertTrue(rings())
        push("p2", "message")
        assertFalse(rings())
        push("p3", "mention")
        assertTrue(rings())
        pass(5_100)
        push("p4", null)
        assertTrue(rings())
    }

    private fun await(cond: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!cond()) {
            check(System.nanoTime() < end) { "待っても揃わない (今の一覧 ${texts()}, elapsed ${SystemClock.elapsedRealtime()})" }
            Thread.sleep(10)
        }
    }
}
