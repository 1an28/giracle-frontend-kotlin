package com.giracle.android

import android.app.NotificationManager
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
import androidx.compose.ui.test.onAllNodesWithText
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
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.fetchString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
        /** 送信が届いたときに期限が切れる */
        @Volatile var endOnSend = false
        /** 届いた送信 (応答の前) */
        val sending = AtomicInteger()
        /** 次の 1 回を回数制限で断り、トークンを消す */
        @Volatile var limitNext = false
        @Volatile var loginAs = "u1"
        @Volatile var loginFails = false
        /** 開けるまで、送信への応答を止める */
        @Volatile var sendGate: CountDownLatch? = null
        /** 開けるまで、自分の情報 (参加しているチャンネル) への応答を止める */
        @Volatile var meGate: CountDownLatch? = null
        /** ログインの確かめ (`verify-token`) を受けた数 */
        val verified = AtomicInteger()
        private val logins = AtomicInteger()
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
                return ok("""{"userId":"$loginAs"}""").newBuilder().addHeader("Set-Cookie", "token=t-$loginAs-${logins.incrementAndGet()}; Path=/").build()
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
                if (endOnSend) ended = true
                val refused = ended
                sending.incrementAndGet()
                sendGate?.await(20, TimeUnit.SECONDS)
                if (refused) return no(httpBody)
                sent += request.body!!.utf8()
                return ok(msg)
            }
            if (p == "/api/user/verify-token") verified.incrementAndGet()
            if (ended) return no(httpBody)
            if (p == "/api/role-needed") return no("Role level not enough")
            if (p == "/api/user/info/u1") meGate?.await(20, TimeUnit.SECONDS)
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
        fakes.forEach { it.sendGate?.countDown(); it.meGate?.countDown() }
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

    /** ログイン画面は、ログイン済みになった瞬間に外れ、待っていた処理が取り消される。それでも読み込みは始まる (D-215) */
    @Test fun loadStartsEvenIfLoginScreenIsGoneAtOnce() {
        end()
        // ログイン画面と同じく、メインのスレッドから呼ぶ
        val waiting = CoroutineScope(Dispatchers.Main).launch { graph.signIn("me", "pass") }
        waitFor("ログイン済み") { graph.phase.value is AppPhase.SignedIn }
        waiting.cancel() // メインに戻る前に取り消す
        waitFor("読み込み") { (graph.phase.value as? AppPhase.SignedIn)?.ready == true }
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

    /** 回数制限で消されたら、サーバーに聞かずに (聞くほど回線ごとの回数に数えられる) ログイン画面へ移り、理由を出す (D-194) */
    @Test fun rateLimitedGoesToLoginWithoutAsking() {
        ready()
        val before = fake.verified.get()
        fake.limitNext = true
        runBlocking { runCatching { graph.api.message("m5") } }
        waitFor("ログイン画面") { graph.phase.value == AppPhase.SignedOut }
        assertEquals(before, fake.verified.get())
        assertEquals(true, graph.prefs.kept?.limited)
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
        waitUi("入力欄") { exists(TestTags.COMPOSER_INPUT) } // 発言と自分の情報は、どちらが先に届くか決まっていない
        assertEquals("打ちかけ", textOf(TestTags.COMPOSER_INPUT))
        assertNull(graph.takeOpenAfterSignIn()) // 1 度だけ
    }

    /** 入り直した直後、自分の情報が発言やチャンネルの一覧より遅れても、参加しているチャンネルに「参加する」を出さない (D-207) */
    @Test fun joinIsNotOfferedBeforeMembershipIsKnown() {
        write(); end()
        val gate = CountDownLatch(1)
        fake.meGate = gate
        rule.setContent { Root(graph, open) }
        waitUi("ログイン画面") { exists(TestTags.LOGIN_PASSWORD) }
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performTextInput("pass")
        rule.onNodeWithTag(TestTags.LOGIN_SUBMIT).performClick()
        waitUi("発言と一覧") { exists(TestTags.message("m5")) && graph.store.channels.value.isNotEmpty() }
        rule.waitForIdle()
        assertNull(graph.store.me.value)
        assertTrue(rule.onAllNodesWithText("参加する").fetchSemanticsNodes().isEmpty())
        gate.countDown()
        waitUi("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        assertEquals("直し中", textOf(TestTags.COMPOSER_INPUT))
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
        fake.sendGate = gate; fake.endOnSend = true
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextReplacement("送った文")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        rule.waitForIdle()
        waitUi("送信中") { fake.sending.get() == 1 }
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

    private fun ready() = waitFor("読み込みと接続") {
        (graph.phase.value as? AppPhase.SignedIn)?.ready == true && graph.ws.state.value == WsClient.State.Connected
    }

    /** アプリを開いたまま期限が切れた (D-190)。つながっている WebSocket は切れず、送ると断られる */
    @Test fun sendingWithExpiredSessionShowsLoginAndKeepsTheText() {
        rule.setContent { Root(graph, open) }
        rule.runOnIdle { open.value = "c0" to null }
        waitUi("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        ready(); fake.endOnSend = true
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextReplacement("切れてから送った文")
        rule.onNodeWithTag(TestTags.COMPOSER_SEND).performClick()
        waitUi("ログイン画面") { exists(TestTags.LOGIN_PASSWORD) }
        waitUi("下書き") { Drafts.get(app, "c0") == "切れてから送った文" }
        assertTrue(graph.prefs.kept!!.expired)
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performTextInput("pass")
        rule.onNodeWithTag(TestTags.LOGIN_SUBMIT).performClick()
        waitUi("戻った文") { exists(TestTags.COMPOSER_INPUT) && textOf(TestTags.COMPOSER_INPUT) == "切れてから送った文" }
    }

    /** 打っている途中 (端末への保存を待つ 500ms の間) に、裏の問い合わせが先に断られた */
    @Test fun textBeingTypedSurvivesARefusalInTheBackground() {
        rule.setContent { Root(graph, open) }
        rule.runOnIdle { open.value = "c0" to null }
        waitUi("入力欄") { exists(TestTags.COMPOSER_INPUT) }
        ready()
        val saved = { app.getSharedPreferences("drafts", Context.MODE_PRIVATE).getString("c0", null) }
        rule.mainClock.autoAdvance = false // 保存の待ちを進めない
        rule.onNodeWithTag(TestTags.COMPOSER_INPUT).performTextInput("打っている途中")
        rule.mainClock.advanceTimeBy(100)
        assertNull(saved())
        fake.ended = true
        runBlocking { runCatching { graph.api.message("m5") } }
        waitFor("ログインの終わり") { graph.phase.value == AppPhase.SignedOut }
        assertEquals("打っている途中", saved()) // 画面が移る前に、端末にも書いてある
        rule.mainClock.autoAdvance = true
        waitUi("ログイン画面") { exists(TestTags.LOGIN_PASSWORD) }
        rule.onNodeWithTag(TestTags.LOGIN_PASSWORD).performTextInput("pass")
        rule.onNodeWithTag(TestTags.LOGIN_SUBMIT).performClick()
        waitUi("戻った文") { exists(TestTags.COMPOSER_INPUT) && textOf(TestTags.COMPOSER_INPUT) == "打っている途中" }
    }

    @Test fun manyRefusalsAtOnceAreCheckedOnce() {
        ready(); fake.ended = true
        runBlocking { coroutineScope { repeat(12) { launch(Dispatchers.IO) { runCatching { graph.api.message("m5") } } } } }
        waitFor("ログイン画面") { graph.phase.value == AppPhase.SignedOut }
        Thread.sleep(200)
        assertEquals(1, fake.verified.get())
    }

    /** 役割が足りないなどの 401 では出さない */
    @Test fun refusalWithValidSessionStaysSignedIn() {
        ready(); write()
        val e = runCatching { runBlocking { graph.http.fetchString(okhttp3.Request.Builder().url(fake.url + "api/role-needed").build()) } }.exceptionOrNull()
        assertEquals(401, (e as ApiException).code)
        waitFor("確かめ") { fake.verified.get() > 0 }
        Thread.sleep(300)
        assertTrue(graph.phase.value is AppPhase.SignedIn)
        assertEquals("下書き", Drafts.get(app, "c0"))
    }

    private fun sessionNotice() = shadowOf(app.getSystemService(NotificationManager::class.java))
        .activeNotifications.firstOrNull { it.tag == "giracle-session" }?.notification?.extras?.getString("android.title")
    private fun allowNotifications() = shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    /** 背面では終わらせない (プッシュの登録が解けて、届いていた通知が止まるため)。前面に戻ったら確かめる */
    @Test fun refusalInBackgroundWaitsForForeground() {
        allowNotifications(); ready(); graph.setForeground(false); fake.ended = true
        runBlocking { runCatching { graph.api.message("m5") } }
        Thread.sleep(500)
        assertEquals(0, fake.verified.get())
        assertTrue(graph.phase.value is AppPhase.SignedIn)
        graph.setForeground(true)
        waitFor("ログイン画面") { graph.phase.value == AppPhase.SignedOut }
        assertNull(sessionNotice()) // 画面で分かるので、通知は出さない
    }

    /** 背面で切れたとき、前の人の会話の通知と写真 (D-189) は消し、切れた知らせは残す。入り直したら、その知らせも消す */
    @Test fun endingInBackgroundClearsConversationsButTellsIt() {
        allowNotifications(); ready(); graph.setForeground(false)
        val nm = app.getSystemService(NotificationManager::class.java)
        fun tags() = nm.activeNotifications.mapNotNull { it.tag }.toSet()
        fun photos() = java.io.File(app.cacheDir, "notice").walk().filter { it.isFile }.count()
        runBlocking {
            com.giracle.android.notify.Notifier.post(app, com.giracle.android.data.InAppNotice("bob", "秘密", "c0", "n0", sender = "bob", channelName = "ch"))
        }
        com.giracle.android.notify.NoticePhotos.write(app, "c0", "n0", byteArrayOf(1))
        assertEquals(setOf("ch:c0"), tags())
        assertEquals(1, photos())
        end()
        waitFor("知らせ") { "giracle-session" in tags() }
        assertEquals(setOf("giracle-session"), tags())
        assertEquals(0, photos())
        login()
        assertEquals(emptySet<String>(), tags())
    }

    /** 常時接続で背面にいる間に、つなぎ直して期限切れと分かった。新着が止まることを知らせる */
    @Test fun alwaysConnectedTellsWhenItStops() {
        allowNotifications(); ready(); graph.setForeground(false)
        end()
        waitFor("知らせ") { sessionNotice() == "ログインが切れました" }
        val stopped = generateSequence { shadowOf(app).nextStoppedService }.mapNotNull { it.component?.shortClassName }.toList()
        assertTrue(stopped.toString(), stopped.any { "ConnectionService" in it })
        login()
        assertNull(sessionNotice())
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
