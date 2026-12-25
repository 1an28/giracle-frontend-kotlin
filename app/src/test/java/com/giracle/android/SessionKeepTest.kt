package com.giracle.android

import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.KeptSession
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.model.Message
import com.giracle.android.notify.NotificationActionReceiver
import com.giracle.android.ui.Root
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.TestTags
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ログインの期限が切れても、書きかけのものを失わない (D-186)。偽のサーバーで、アプリ全体を動かす */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class SessionKeepTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val graph get() = app.graph
    private val open = mutableStateOf<Pair<String, String?>?>(null)

    /** 偽のサーバー。[wsReason] は `/api/ws` が断るときに送る理由 */
    private inner class Fake {
        @Volatile var ended = false
        @Volatile var httpBody = "Invalid token"
        @Volatile var wsReason = "token is expired"
        /** 次の 1 回を回数制限で断り、トークンを消す */
        @Volatile var limitNext = false
        @Volatile var loginAs = "u1"
        @Volatile var loginFails = false
        /** 開けるまで、送信への応答を止める */
        @Volatile var sendGate: CountDownLatch? = null
        val sent = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        val url get() = server.url("/").toString()
        private fun ok(data: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()
        private fun no(body: String) = MockResponse.Builder().code(401).body(body).build()
        private val msg = """{"id":"m5","channelId":"c0","userId":"u2","content":"発言 5","createdAt":"2026-12-20T00:00:00.000Z"}"""

        private fun handle(request: RecordedRequest): MockResponse {
            val p = request.url.encodedPath
            if (p == "/api/user/sign-in") {
                if (loginFails) return no("Auth info is incorrect")
                ended = false
                return ok("""{"userId":"$loginAs"}""").newBuilder().addHeader("Set-Cookie", "token=t-$loginAs; Path=/").build()
            }
            if (p == "/api/server/config") return ok("""{"name":"test"}""")
            if (p == "/ws") return MockResponse.Builder().code(404).build()
            if (p == "/api/ws") return MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!ended) return
                    webSocket.send("""{"signal":"ERROR","data":"$wsReason"}""")
                    webSocket.close(1000, null)
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            }).build()
            if (limitNext) {
                limitNext = false; ended = true; wsReason = "token not valid"
                return MockResponse.Builder().code(429).body("Too Many Requests").build()
            }
            if (p == "/api/message/send") {
                val refused = ended
                sendGate?.await(20, TimeUnit.SECONDS)
                if (refused) return no(httpBody)
                sent += request.body!!.utf8()
                return ok(msg)
            }
            if (ended) return no(httpBody)
            return when (p) {
                "/api/user/info/u1", "/api/user/info/u9" -> ok("""{"id":"${p.takeLast(2)}","name":"me-${p.takeLast(2)}","ChannelJoin":[{"userId":"u1","channelId":"c0"}]}""")
                "/api/message/get-new" -> ok("{}")
                "/api/channel/list" -> ok("""[{"id":"c0","name":"ch"}]""")
                "/api/message/m5" -> ok(msg)
                else -> if ("get-history" in p) ok("""{"history":[$msg],"atTop":true,"atEnd":true}""") else ok("[]")
            }
        }

        init {
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: RecordedRequest) = handle(request)
            }
            server.start()
        }
    }

    private val fakes = mutableListOf<Fake>()
    private fun fake() = Fake().also { fakes += it }
    private lateinit var fake: Fake

    @Before fun setUp() {
        fake = fake()
        Drafts.clear(app); graph.outbox.clear(); graph.prefs.clearSession()
        graph.setServer(fake.url, false)
        graph.setForeground(true)
        login()
    }

    @After fun tearDown() {
        fakes.forEach { it.sendGate?.countDown() }
        graph.ws.stop()
        Thread.sleep(100)
        fakes.forEach { runCatching { it.server.close() } }
        // 画像の読み込み役は JVM に 1 つで、このテストのアプリ (偽のサーバーのログイン) を握ったままなので、次のテストに残さない
        @OptIn(coil3.annotation.DelicateCoilApi::class) coil3.SingletonImageLoader.reset()
    }

    private fun login(g: AppGraph = graph) = runBlocking { g.signIn("me", "pass") }
    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "$what にならない" }
            ShadowLooper.idleMainLooper(); Thread.sleep(10)
        }
    }

    private fun item(id: String, uploading: Int = 0) =
        OutboxItem(id, "c0", "待ち-$id", createdAt = System.currentTimeMillis(), error = if (uploading == 0) "断られた" else null, userId = "u1", uploading = uploading, draft = "待ち-$id")

    private val target = Message(id = "m5", channelId = "c0", userId = "u2", content = "発言 5", createdAt = "2026-12-20T00:00:00.000Z")
    private fun replies() = app.getSharedPreferences("draft_replies", Context.MODE_PRIVATE)

    /** 下書きと返信先・編集の途中・送信待ち・添付待ち・前回の場所を作る */
    private fun write() {
        Drafts.set("c0", "下書き") // まだ端末に書いていない
        Drafts.replyOf(app, "c0").set(target)
        val e = Drafts.editsOf(app, "c0")
        e.start(Message(id = "m5", channelId = "c0", userId = "u1", content = "元", createdAt = "2026-12-20T00:00:00.000Z"))
        e.active!!.text = "直し中"; e.persist()
        runBlocking { graph.outbox.add(item("a")); graph.outbox.add(item("b", uploading = 1)) }
        graph.prefs.lastChannelId = "c0"
    }

    private fun assertWritten(g: AppGraph = graph) {
        assertEquals("下書き", Drafts.get(app, "c0"))
        assertEquals("m5", Drafts.replyOf(app, "c0").target?.id)
        assertTrue(replies().contains("c0"))
        assertEquals("直し中", Drafts.editsOf(app, "c0").active?.text)
        assertEquals(listOf("待ち-a", "待ち-b"), g.outbox.items.value.map { it.text })
        assertEquals("c0", g.prefs.lastChannelId)
        // 端末のほうにもある
        assertEquals("下書き", app.getSharedPreferences("drafts", Context.MODE_PRIVATE).getString("c0", null))
        assertTrue(app.getSharedPreferences("draft_edits", Context.MODE_PRIVATE).contains("c0"))
    }

    private fun assertNothingLeft(g: AppGraph = graph) {
        assertEquals("", Drafts.get(app, "c0"))
        assertNull(Drafts.replyOf(app, "c0").target)
        assertTrue(replies().all.isEmpty())
        assertNull(Drafts.editsOf(app, "c0").active)
        assertEquals(emptyList<OutboxItem>(), g.outbox.items.value)
        assertNull(g.prefs.lastChannelId)
        assertNull(g.prefs.kept)
        assertTrue(app.getSharedPreferences("drafts", Context.MODE_PRIVATE).all.isEmpty())
        assertTrue(app.getSharedPreferences("draft_edits", Context.MODE_PRIVATE).all.isEmpty())
    }

    /** サーバー側でログインが無効になり、前面に戻ってつなぎ直した */
    private fun end(httpBody: String = "Invalid token", wsReason: String = "token is expired") {
        graph.ws.stop()
        fake.httpBody = httpBody; fake.wsReason = wsReason; fake.ended = true
        graph.ws.start()
        waitFor("ログイン画面") { graph.phase.value == AppPhase.SignedOut }
    }

    /** アプリが終わって、起動し直した代わり */
    private fun restarted(): AppGraph {
        Thread.sleep(300) // 裏の書き込み
        Drafts.forgetEditsInMemory(); Drafts.forgetDraftsInMemory()
        return AppGraph(app)
    }

    @Test fun expiredThenSameUserGetsEverythingBack() {
        write(); end()
        assertWritten()
        val k = graph.prefs.kept!!
        assertEquals(listOf("u1", "me-u1", true), listOf(k.userId, k.username, k.expired))
        assertFalse(graph.prefs.hasToken); assertNull(graph.prefs.userId)
        assertEquals(Outbox.SIGNED_OUT_ATTACHMENTS, graph.outbox.items.value[1].error)
        login()
        assertWritten()
        assertNull(graph.prefs.kept)
    }

    @Test fun otherUserGetsNothingAndNothingIsSent() {
        write(); runBlocking { graph.outbox.add(item("c").copy(error = null)) }
        end()
        fake.loginAs = "u9"; login()
        waitFor("読み込み") { (graph.phase.value as? AppPhase.SignedIn)?.ready == true }
        Thread.sleep(300)
        assertNothingLeft()
        assertEquals(emptyList<String>(), fake.sent.toList())
    }

    @Test fun waitingMessageIsSentOnlyAfterSigningInAgain() {
        fake.ended = true; graph.ws.stop()
        runBlocking { graph.outbox.add(item("c").copy(error = null)) }
        end()
        graph.flushOutbox(); Thread.sleep(300)
        assertEquals(1, graph.outbox.items.value.size)
        assertEquals(0, fake.sent.size)
        login()
        waitFor("送信") { graph.outbox.items.value.isEmpty() }
        assertEquals(1, fake.sent.size)
    }

    /** 1 日より前に書いたものは、入り直しても勝手に送らない。本人が選べば送れる */
    @Test fun oldWaitingMessageIsNotSentByItself() {
        val now = System.currentTimeMillis(); val hour = 3600_000L
        end()
        runBlocking {
            graph.outbox.add(item("old").copy(error = null, createdAt = now - 25 * hour))
            graph.outbox.add(item("new").copy(error = null, createdAt = now - 23 * hour))
        }
        login()
        waitFor("新しいほうの送信") { fake.sent.size == 1 }
        graph.flushOutbox(); Thread.sleep(300)
        assertTrue("待ち-new" in fake.sent.single())
        assertEquals(listOf("待ち-old" to Outbox.HELD_OLD), graph.outbox.items.value.map { it.text to it.error })
        assertEquals(Outbox.HELD_OLD, restarted().outbox.items.value.single().error) // 端末にも書いてある
        graph.flushOutbox("old")
        waitFor("選んだものの送信") { graph.outbox.items.value.isEmpty() }
        assertTrue("待ち-old" in fake.sent.last())
    }

    @Test fun otherServerWithSameUserIdGetsNothing() {
        write(); end()
        val other = fake()
        graph.setServer(other.url, false)
        assertWritten() // 確かめただけでは捨てない
        login()
        assertNothingLeft()
    }

    @Test fun tryingOtherServerOrWrongPasswordKeeps() {
        write(); end()
        graph.setServer(fake().url, false)
        runBlocking { graph.probeServer() }
        graph.setServer(fake.url, false)
        fake.loginFails = true
        assertTrue(runCatching { login() }.isFailure)
        assertWritten(); assertNotNull(graph.prefs.kept)
        fake.loginFails = false; login()
        assertWritten()
    }

    @Test fun signOutRemovesEverything() {
        write(); runBlocking { graph.signOut() }
        assertNothingLeft()
    }

    @Test fun signOutWithExpiredSessionRemovesEverything() {
        write(); fake.ended = true
        runBlocking { graph.signOut() }
        assertNothingLeft()
    }

    @Test fun sessionRemovedElsewhereRemovesEverything() { write(); end(wsReason = "token not valid"); assertNothingLeft() }

    @Test fun bannedRemovesEverything() { write(); end(httpBody = "User is banned", wsReason = "?"); assertNothingLeft() }

    /** サーバーは、回数制限を超えたトークンを消す。その後の返事は「ほかの端末から消された」と同じ */
    @Test fun rateLimitedKeeps() {
        write(); graph.ws.stop(); fake.limitNext = true
        assertTrue(runCatching { runBlocking { graph.api.verifyToken() } }.isFailure)
        end(wsReason = "token not valid")
        assertWritten()
        login(); assertWritten()
        assertFalse(graph.prefs.rateLimited)
        end(wsReason = "token not valid") // 次のログインには持ち越さない
        assertNothingLeft()
    }

    @Test fun replyFromNotificationIsKeptWhenRateLimited() {
        graph.ws.stop(); fake.limitNext = true
        replyFromNotification("通知から")
        waitFor("送信待ち") { graph.outbox.items.value.size == 1 }
    }

    @Test fun unknownReasonKeeps() {
        write(); end(wsReason = "?")
        assertWritten()
        assertFalse(graph.prefs.kept!!.expired)
    }

    @Test fun expiredWhileAppWasClosedThenRestartedAgain() {
        write(); graph.ws.stop()
        Drafts.persist(app, "c0")
        fake.ended = true
        val g = restarted()
        g.setForeground(true); g.ensureSessionLoaded()
        waitFor("ログイン画面") { g.phase.value == AppPhase.SignedOut }
        assertWritten(g)
        val g2 = restarted() // 入り直す前に、もう一度終わった
        assertEquals(AppPhase.SignedOut, g2.phase.value)
        assertWritten(g2)
        login(g2)
        assertWritten(g2)
        g.ws.stop(); g2.ws.stop()
    }

    private fun age(days: Long) {
        val k = graph.prefs.kept!!
        graph.prefs.clearSession(k.copy(at = System.currentTimeMillis() - days * 24 * 3600_000))
    }

    @Test fun keptFor30Days() {
        write(); end()
        age(29); assertWritten(restarted())
        age(31)
        val g = restarted()
        waitFor("捨てる") { g.prefs.kept == null }
        assertNothingLeft(g)
    }

    @Test fun signingInAfter30DaysDiscards() { write(); end(); age(31); login(); assertNothingLeft() }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun waitUi(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what が出ない" }; rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(10) }
    }
    private fun textOf(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    @Test fun screenTellsWhyAndOpensTheNotifiedMessageAfterwards() {
        rule.setContent { Root(graph, open) }
        graph.prefs.lastChannelId = null
        rule.runOnIdle { open.value = "c0" to "m5" }
        waitUi("チャンネル") { exists(TestTags.message("m5")) }
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("打ちかけ")
        rule.waitForIdle()
        graph.ws.stop(); fake.ended = true; graph.ws.start()
        waitUi("ログイン画面") { exists(TestTags.LOGIN_PASSWORD) }
        assertTrue(exists(TestTags.LOGIN_KEPT_NOTICE))
        assertEquals("me-u1", textOf(TestTags.LOGIN_USERNAME))
        assertEquals(fake.url, textOf(TestTags.LOGIN_SERVER_URL))
        assertEquals("m5", graph.prefs.kept!!.openMessageId)
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performTextInput("pass")
        rule.onNodeWithTag(TestTags.LOGIN_SUBMIT).performClick()
        waitUi("元の発言") { exists(TestTags.message("m5")) }
        assertEquals("打ちかけ", textOf(TestTags.COMPOSER_INPUT))
        assertNull(graph.takeOpenAfterSignIn()) // 1 度だけ
    }

    /** 送った直後に期限が切れ、ログイン画面になってから断られた */
    @Test fun messageInFlightIsKept() = inFlight { end() ; true }

    /** 自分でログアウトしたなら、後から断られた文も残さない */
    @Test fun messageInFlightIsDroppedOnSignOut() = inFlight { runBlocking { graph.signOut() }; false }

    private fun inFlight(leave: () -> Boolean) {
        rule.setContent { Root(graph, open) }
        rule.runOnIdle { open.value = "c0" to null }
        waitUi("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        rule.runOnIdle { Drafts.replyOf(app, "c0").set(target) }
        val gate = CountDownLatch(1)
        fake.sendGate = gate; fake.ended = true
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextReplacement("送った文")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        rule.waitForIdle()
        val keeps = leave()
        gate.countDown()
        if (keeps) waitUi("下書きと返信先") { Drafts.get(app, "c0") == "送った文" && Drafts.replyOf(app, "c0").target?.id == "m5" }
        else { repeat(30) { rule.waitForIdle(); Thread.sleep(10) }; assertNothingLeft() }
    }

    private fun replyFromNotification(text: String) {
        val i = Intent(app, NotificationActionReceiver::class.java).setAction(NotificationActionReceiver.ACTION_REPLY)
            .putExtra(NotificationActionReceiver.EXTRA_CHANNEL, "c0").putExtra(NotificationActionReceiver.EXTRA_MESSAGE, "m5")
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY).build()), i,
            Bundle().apply { putCharSequence(NotificationActionReceiver.KEY_REPLY, text) },
        )
        app.sendBroadcast(i)
        ShadowLooper.idleMainLooper()
    }

    @Test fun replyFromNotificationIsKeptWhenExpired() {
        graph.ws.stop(); fake.ended = true
        replyFromNotification("通知から")
        waitFor("送信待ち") { graph.outbox.items.value.size == 1 }
        assertEquals(listOf("通知から", "u1", "m5"), graph.outbox.items.value[0].let { listOf(it.text, it.userId, it.replyTo) })
        end()
        replyFromNotification("出された後") // 残っていた通知から
        waitFor("送信待ち") { graph.outbox.items.value.size == 2 }
        login()
        waitFor("送信") { fake.sent.size == 2 }
        assertTrue(fake.sent.all { "\"m5\"" in it })
    }

    /** 書きかけは残しても、会話の通知と写真 (D-189) は残さない。返信が残っている知らせは消さない (中身は出していない) */
    @Test fun notificationsGoEvenWhenKeeping() {
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        fun tags() = nm.activeNotifications.map { it.tag }.toSet()
        fun photos() = java.io.File(app.cacheDir, "notice").walk().filter { it.isFile }.count()
        fun post(ch: String) = runBlocking {
            com.giracle.android.notify.Notifier.post(app, com.giracle.android.data.InAppNotice("bob", "秘密", ch, "n-$ch", sender = "bob", channelName = "ch"))
        }
        write()
        post("c0"); post("c1")
        com.giracle.android.notify.NoticePhotos.write(app, "c0", "n-c0", byteArrayOf(1))
        com.giracle.android.notify.Notifier.postError(app, "返信はまだ送れていません", "ch:c1")
        assertEquals(setOf("ch:c0", "ch:c1"), tags())
        assertEquals(1, photos())
        end()
        assertWritten()
        assertEquals(setOf("ch:c1"), tags())
        assertEquals(0, photos())
        nm.cancelAll()
    }

    @Test fun replyFromNotificationIsNotKeptWhenRevoked() {
        graph.ws.stop(); fake.ended = true; fake.wsReason = "token not valid"
        replyFromNotification("通知から")
        Thread.sleep(1_000); ShadowLooper.idleMainLooper()
        assertEquals(0, graph.outbox.items.value.size)
    }

    @Test fun clockGoingBackDoesNotDiscard() =
        assertFalse(KeptSession("http://a", false, "u1", at = System.currentTimeMillis() + 100_000).isTooOld())
}
