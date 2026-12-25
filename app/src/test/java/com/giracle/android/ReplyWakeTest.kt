package com.giracle.android

import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.Outbox
import com.giracle.android.notify.NotificationActionReceiver
import com.giracle.android.notify.Notifier
import com.giracle.android.notify.OutboxJob
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 通知のボタン (返信・既読にする) を押したときに、通信できない (D-202)。アプリは開いておらず、WebSocket もつないでいない */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReplyWakeTest {
    private val app get() = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val graph get() = app.graph
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val jobs get() = app.getSystemService(JobScheduler::class.java)
    private val server = MockWebServer()
    /** 通知は同じ発言を 2 度出さないので、テストごとに変える */
    private val target = "m-${System.nanoTime()}"
    private val requests = CopyOnWriteArrayList<String>()
    /** サーバーに届いた発言 */
    private val sent = CopyOnWriteArrayList<String>()
    /** この回数だけ、応答せずに切る (要求は受け取っていない扱い) */
    @Volatile private var dropFirst = 0
    @Volatile private var refuse = 0
    /** 受け取ったが、応答を渡さない */
    @Volatile private var loseAnswer = false
    @Volatile private var gate: CountDownLatch? = null
    private val waits = NotificationActionReceiver.retryWaitsMs
    private val limit = NotificationActionReceiver.limitMs

    private fun json(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
    private fun cut() = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
    private fun msg(id: String, user: String, text: String, reply: String?) =
        """{"id":"$id","channelId":"c0","userId":"$user","content":"$text","createdAt":"${java.time.Instant.now()}","replyingMessageId":${reply?.let { "\"$it\"" }}}"""

    @Before fun setUp() {
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath.removePrefix("/api")
                requests += p
                if (dropFirst > 0) { dropFirst--; return cut() }
                return when {
                    p == "/message/send" -> {
                        gate?.await(20, TimeUnit.SECONDS)
                        if (refuse != 0) return MockResponse.Builder().code(refuse).body("no").build()
                        sent += request.body!!.utf8()
                        if (loseAnswer) { dropFirst = 3; return cut() } // 直後の確かめもできない
                        json(msg("s${sent.size}", "u1", "返事", target))
                    }
                    "get-history" in p -> json("""{"history":[${sent.indices.joinToString { msg("s${it + 1}", "u1", "返事", target) }}],"atTop":true,"atEnd":true}""")
                    p == "/message/$target" -> json(msg(target, "u2", "発言", null))
                    else -> json("[]")
                }
            }
        }
        server.start()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        graph.outbox.clear()
        graph.setServer(server.url("/").toString(), false)
        graph.prefs.token = "t"
        graph.prefs.startSession("u1", restore = false)
        signedIn()
        NotificationActionReceiver.retryWaitsMs = listOf(100L, 100L)
        runBlocking { Notifier.post(app, InAppNotice("bob", "発言", "c0", target, sender = "bob", channelName = "ch")) }
        await("通知") { shown() != null }
        requests.clear()
    }

    /** 保存済みのログインで起きた状態にする (画面は出さない) */
    private fun signedIn() {
        val f = AppGraph::class.java.getDeclaredField("_phase").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(graph) as kotlinx.coroutines.flow.MutableStateFlow<AppPhase>).value = AppPhase.SignedIn("u1", ready = false)
    }

    @After fun tearDown() {
        gate?.countDown()
        NotificationActionReceiver.retryWaitsMs = waits
        NotificationActionReceiver.limitMs = limit
        graph.outbox.clear(); jobs.cancelAll(); nm.cancelAll()
        server.close()
    }

    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "$what にならない (requests=$requests title=${title()} outbox=${graph.outbox.items.value})" }
            ShadowLooper.idleMainLooper(); Thread.sleep(10)
        }
    }

    private fun shown() = nm.activeNotifications.firstOrNull { it.tag == "ch:c0" }?.notification
    private fun title() = shown()?.extras?.getCharSequence("android.title")?.toString()
    private fun job(): JobInfo? = jobs.allPendingJobs.firstOrNull { it.id == OutboxJob.ID }
    private fun waitingInFile() = Outbox(File(app.filesDir, "outbox.json")).items.value.map { it.text }

    private fun press(action: String, text: String? = null) {
        val i = Intent(app, NotificationActionReceiver::class.java).setAction(action)
            .putExtra(NotificationActionReceiver.EXTRA_CHANNEL, "c0").putExtra(NotificationActionReceiver.EXTRA_MESSAGE, target)
            .putExtra(NotificationActionReceiver.EXTRA_TAG, "ch:c0")
        if (text != null) RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY).build()), i,
            Bundle().apply { putCharSequence(NotificationActionReceiver.KEY_REPLY, text) },
        )
        app.sendBroadcast(i)
        ShadowLooper.idleMainLooper()
    }
    private fun reply() = press(NotificationActionReceiver.ACTION_REPLY, "返事")

    /** OS がつながったと見て起こしたとき */
    private fun runJob(): Boolean {
        val service = Robolectric.buildService(OutboxJob::class.java).create().get()
        service.onStartJob(org.robolectric.util.ReflectionHelpers.callConstructor(android.app.job.JobParameters::class.java))
        await("仕事の終わり") { shadowOf(service).isJobFinished }
        return shadowOf(service).isRescheduleNeeded
    }

    @Test fun sentOnceWhenNothingIsWrong() {
        reply()
        await("送信") { sent.size == 1 && graph.outbox.items.value.isEmpty() && job() == null }
        assertTrue("履歴を余計に聞かない $requests", requests.none { "get-history" in it })
        assertNotNull("会話は残る", shown()!!.extras.get("android.messages"))
    }

    /** 起こされた直後だけ通信できない */
    @Test fun retriesInPlace() {
        dropFirst = 1
        reply()
        await("送信") { sent.size == 1 && graph.outbox.items.value.isEmpty() }
        await("取り消し") { job() == null }
        assertNotNull("送信待ちの知らせではなく、会話のまま", shown()!!.extras.get("android.messages"))
    }

    /** 圏外。あとで OS が起こし、アプリを開かなくても送る */
    @Test fun systemWakesUsToSend() {
        dropFirst = Int.MAX_VALUE
        reply()
        await("知らせ") { title() == "返信を送信待ちにしました" }
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job()!!.networkType)
        assertTrue("まだつながらなければ、また起こしてもらう", runJob())
        dropFirst = 0
        assertEquals(false, runJob())
        assertEquals(1, sent.size)
        await("知らせが消える") { shown() == null }
        assertTrue(waitingInFile().isEmpty())
    }

    /** 送っている途中でプロセスが止まっても、文は端末に残っている */
    @Test fun writtenBeforeSending() {
        gate = CountDownLatch(1)
        reply()
        await("送信の途中") { "/message/send" in requests }
        assertEquals(listOf("返事"), waitingInFile())
        assertNotNull(job())
    }

    /** 届くまで時間がかかっても、送るのを止めない。送れたら知らせは消える */
    @Test fun slowSendIsNotAbandoned() {
        NotificationActionReceiver.limitMs = 300
        gate = CountDownLatch(1)
        reply()
        await("知らせ") { title() == "返信を送信待ちにしました" }
        gate!!.countDown()
        await("知らせが消える") { shown() == null }
        assertEquals(1, sent.size)
    }

    /** 届いたのに応答が失われた。後で起こされても、二重に送らない */
    @Test fun lostAnswerIsNotSentTwice() {
        loseAnswer = true
        NotificationActionReceiver.retryWaitsMs = emptyList()
        reply()
        await("知らせ") { title() == "返信を送信待ちにしました" }
        dropFirst = 0; loseAnswer = false
        assertEquals(false, runJob())
        assertEquals(1, sent.size)
        assertTrue(graph.outbox.items.value.isEmpty())
    }

    /** サーバーに断られた。文は残し、送り直さない */
    @Test fun refusedIsKeptButNotRetried() {
        refuse = 403
        reply()
        await("知らせ") { title() == "返信を送れませんでした" }
        assertEquals(1, requests.count { it == "/message/send" })
        assertNotNull(graph.outbox.items.value.single().error)
        await("予約しない") { job() == null }
    }

    /** 後で起こされて断られたら、黙って終わらずに知らせる */
    @Test fun refusedLaterIsTold() {
        dropFirst = Int.MAX_VALUE
        reply()
        await("知らせ") { title() == "返信を送信待ちにしました" }
        dropFirst = 0; refuse = 404
        assertEquals(false, runJob())
        await("断られた知らせ") { title() == "返信を送れませんでした" }
    }

    /** 送れたときに、同じ会話の新しい通知を消さない */
    @Test fun newerNoticeIsNotCleared() {
        dropFirst = Int.MAX_VALUE
        reply()
        await("知らせ") { title() == "返信を送信待ちにしました" }
        dropFirst = 0
        runBlocking { Notifier.post(app, InAppNotice("bob", "次の発言", "c0", "next-$target", sender = "bob", channelName = "ch")) }
        await("新しい通知") { shown()?.extras?.get("android.messages") != null }
        runJob()
        ShadowLooper.idleMainLooper(); Thread.sleep(200)
        assertNotNull(shown())
    }

    @Test fun markReadRetriesInPlace() {
        dropFirst = 2
        press(NotificationActionReceiver.ACTION_MARK_READ)
        await("既読") { "/message/read-time/update" in requests }
        await("消える") { shown() == null }
    }

    /** 既読を送れなかったのに、送れたように通知を消さない */
    @Test fun markReadFailureIsTold() {
        dropFirst = Int.MAX_VALUE
        press(NotificationActionReceiver.ACTION_MARK_READ)
        await("知らせ") { title() == "既読にできませんでした" }
        assertNull(job())
    }
}
