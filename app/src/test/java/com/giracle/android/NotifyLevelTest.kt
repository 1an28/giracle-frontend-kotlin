package com.giracle.android

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.KeptSession
import com.giracle.android.data.NotifyChoices
import com.giracle.android.data.NotifyLevel
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.NotificationConfig
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.PushServiceImpl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** チャンネルごとの通知の範囲 (D-218) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotifyLevelTest {
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val graph get() = app.graph
    private val store get() = graph.store
    private val prefs get() = graph.prefs
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val server = MockWebServer()
    private val asked = CopyOnWriteArrayList<String>()
    private val got = CopyOnWriteArrayList<InAppNotice>()
    @Volatile private var failMute = false
    /** 取り直し (ミュートの一覧) への応答を止める */
    @Volatile private var listGate: CountDownLatch? = null
    private lateinit var job: Job
    private var n = 0

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            private fun json(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                if ("/notification/" in p) asked += p.substringAfterLast('/')
                if (p.endsWith("/notification/config")) return json("""{"userId":"u1","enabled":true,"mode":"all"}""")
                if (p.endsWith("/muted-channels")) { listGate?.await(20, TimeUnit.SECONDS); return json("""[{"channelId":"ch1"},{"channelId":"ch2"}]""") }
                val ok = "mute-channel" in p && !failMute
                return if (ok) json("{}")
                else MockResponse.Builder().code(404).body("nf").build()
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), false)
        store.restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me"), users = listOf(User(id = "u2", name = "bob"))))
        config("all")
        store.appInForeground = false
        Notifier.signOut(app)
        job = graph.scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { store.notices.collect { got += it } }
    }

    @After fun tearDown() { listGate?.countDown(); job.cancel(); Notifier.signOut(app); prefs.clearSession(); server.close() }

    private fun config(mode: String, enabled: Boolean = true) { store.notificationConfig.value = NotificationConfig("u1", enabled, mode) }
    private fun choose(level: NotifyLevel) = runBlocking { store.setNotifyLevel("ch1", level) }
    private fun wsMessage(ch: String, id: String = "m${n++}") = Message(id = id, channelId = ch, userId = "u2", content = id, createdAt = "2026-12-01T00:00:00.000Z")
        .let { AppJson.encodeToJsonElement(Message.serializer(), it) }

    /** つながっている間に届く、ふつうの発言と、自分宛て (サーバーと同じく、発言と受信箱の 2 つで届く) */
    private fun plain(ch: String = "ch1"): Boolean {
        got.clear()
        runBlocking { store.handle(WsFrame("message::SendMessage", wsMessage(ch))) }
        return got.isNotEmpty()
    }
    private fun mention(ch: String = "ch1"): Boolean {
        got.clear()
        val m = wsMessage(ch)
        runBlocking {
            store.handle(WsFrame("inbox::Added", buildJsonObject { put("type", "mention"); put("message", m) }))
            store.handle(WsFrame("message::SendMessage", m))
        }
        return got.isNotEmpty()
    }

    private fun push(json: String) = Robolectric.buildService(PushServiceImpl::class.java).create().get()
        .onMessage(PushMessage(json.toByteArray(), true), "default")
    private fun pushOf(ch: String, type: String?) =
        push("""{"title":"bob さんからのメッセージ","body":"x","data":{"channelId":"$ch","messageId":"p${n++}"${if (type != null) ""","type":"$type"""" else ""}}}""")
    private fun shown(tag: String) = shadowOf(nm).getNotification(tag, 0)
    private fun awaitShown(tag: String) {
        val end = System.nanoTime() + 10_000_000_000
        while (shown(tag) == null) { check(System.nanoTime() < end) { "$tag の通知が出ない" }; Thread.sleep(10) }
    }

    @Test fun pushDropsOnlyOrdinaryMessages() {
        choose(NotifyLevel.ForMe)
        pushOf("ch1", "message")
        // 後から送ったほかのチャンネルの分が出るまで待っても、出ていない
        pushOf("ch2", "message"); awaitShown("ch:ch2")
        Thread.sleep(300)
        assertNull(shown("ch:ch1"))
        pushOf("ch1", "mention"); awaitShown("ch:ch1")
    }

    @Test fun replyPushIsShown() { choose(NotifyLevel.ForMe); pushOf("ch1", "reply"); awaitShown("ch:ch1") }

    /** 種類が分からないもの・チャンネルが分からないものは、捨てない */
    @Test fun unknownPushIsShown() {
        choose(NotifyLevel.ForMe)
        pushOf("ch1", null); awaitShown("ch:ch1")
        Notifier.signOut(app)
        pushOf("ch1", "someday"); awaitShown("ch:ch1")
        push("""{"title":"bob","body":"x","tag":"old"}"""); awaitShown("old")
    }

    @Test fun connectedNoticesFollowTheSameRule() {
        choose(NotifyLevel.ForMe)
        assertFalse(plain()); assertTrue(mention()); assertTrue(plain("ch2"))
        assertTrue("自分宛てとして鳴る", mention() && got.single().forMe)
        assertEquals("ホームの未読は変えない", true, store.hasNew.value["ch1"])
        choose(NotifyLevel.All)
        assertTrue(plain())
    }

    /** どの組み合わせでも、画面に出る言葉のとおりに届く (つながっている間の知らせ) */
    @Test fun wordsMatchWhatArrives() {
        // 続けて何十件も流すので、OS の通知を出す側 (遅い) を止める。追いつかないと、知らせの待ち行列 (16 件) があふれて落ちる
        store.appInForeground = true
        for (mode in listOf("mention", "all", "off")) for (enabled in listOf(true, false)) for (all in listOf(false, true)) for (inbox in listOf(true, false))
            for (level in NotifyLevel.entries) {
                config(mode, enabled)
                prefs.updateSettings { it.copy(notifyAll = all, notifyInbox = inbox) }
                store.mutedChannels.value = if (level == NotifyLevel.Muted) setOf("ch1") else emptySet()
                prefs.setForMeOnly("ch1", level == NotifyLevel.ForMe)
                val c = NotifyChoices.of(store.notificationConfig.value, prefs.settings.value, level == NotifyLevel.Muted, level == NotifyLevel.ForMe)
                val at = "$mode enabled=$enabled notifyAll=$all notifyInbox=$inbox $level → $c"
                val silent = c.warning != null || c.selected == NotifyLevel.Muted
                assertEquals(at, !silent && c.selected == NotifyLevel.All, plain())
                assertEquals(at, !silent && (c.selected == NotifyLevel.All || "つながっている間は知らせません" !in c.forMeNote), mention())
                if (!c.allSelectable) assertTrue(at, c.selected != NotifyLevel.All && "選べません" in c.allNote && c.showSettings)
            }
        prefs.updateSettings { it.copy(notifyAll = false, notifyInbox = true) }
        assertNotNull("取れていないときは言い切らない", NotifyChoices.of(NotificationConfig(), prefs.settings.value, false, false).warning)
    }

    /** ミュートはサーバーの設定のまま。解除すると「自分宛てだけ」に戻る */
    @Test fun muteStaysOnServer() {
        choose(NotifyLevel.ForMe)
        assertTrue("端末だけの設定はサーバーに送らない", asked.isEmpty())
        choose(NotifyLevel.Muted)
        assertEquals(setOf("ch1"), store.mutedChannels.value)
        assertFalse(plain()); assertFalse(mention())
        runBlocking { store.setMuted("ch1", false) }
        assertFalse(plain()); assertTrue(mention())
        assertEquals(listOf("mute-channel", "unmute-channel"), asked.toList())
    }

    /** ミュートの解除に失敗したら、ミュートのまま */
    @Test fun failedUnmuteStaysMuted() {
        choose(NotifyLevel.Muted)
        failMute = true
        for (l in listOf(NotifyLevel.All, NotifyLevel.ForMe)) {
            assertTrue(runCatching { choose(l) }.isFailure)
            assertEquals(setOf("ch1"), store.mutedChannels.value)
        }
    }

    /** 取り直しの応答が遅くても、選べばすぐ変わる。その後に届いた古い答えでは戻らない */
    @Test fun slowRefreshNeitherBlocksNorReverts() {
        store.mutedChannels.value = setOf("ch1")
        val gate = CountDownLatch(1).also { listGate = it }
        val refresh = graph.scope.launch { store.refreshNotificationSettings() }
        val end = System.nanoTime() + 10_000_000_000
        while ("muted-channels" !in asked) { check(System.nanoTime() < end); Thread.sleep(10) }
        runBlocking { withTimeout(3_000) { store.setNotifyLevel("ch1", NotifyLevel.ForMe) } }
        assertTrue(store.mutedChannels.value.isEmpty())
        gate.countDown()
        runBlocking { withTimeout(10_000) { refresh.join() } }
        assertTrue("${store.mutedChannels.value}", store.mutedChannels.value.isEmpty())
        // 変えていなければ、取り直した答えに替わる
        runBlocking { store.refreshNotificationSettings() }
        assertEquals(setOf("ch1", "ch2"), store.mutedChannels.value)
    }

    /** 端末に残り、期限切れなら残り、ログアウト・別の人なら消える */
    @Test fun belongsToTheSession() {
        fun saved() = Prefs(app as Context).forMeOnlyChannels.value
        val kept = KeptSession("http://a", false, "u1", at = System.currentTimeMillis())
        prefs.setForMeOnly("ch1", true)
        assertEquals("次に起きたプロセスでも読める", setOf("ch1"), saved())
        prefs.clearSession(kept); assertEquals(setOf("ch1"), saved())
        prefs.startSession("u1", restore = true); assertEquals(setOf("ch1"), saved())
        prefs.clearSession(kept); prefs.startSession("u9", restore = false)
        assertTrue(saved().isEmpty()); assertTrue(prefs.forMeOnlyChannels.value.isEmpty())
        prefs.setForMeOnly("ch1", true)
        prefs.clearSession(); assertTrue(saved().isEmpty()); assertTrue(prefs.forMeOnlyChannels.value.isEmpty())
    }
}
