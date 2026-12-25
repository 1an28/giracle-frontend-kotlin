package com.giracle.android

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 起動時の読み込み (`initialLoad` の 10 件) のうち 1 件だけが失敗したときの、やり直し (#218、D-110)。
 * 直す前は、回線の失敗でも `SignedIn(ready = false, error = …)` のまま WebSocket を開かず、
 * きっかけ (回線の復帰など) が来なければ時間がたってもやり直さなかった (このテストの元の形で確かめた)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InitialLoadRetryTest {
    private val server = MockWebServer()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()

    /** 受信箱 (`message/inbox`) の応答。null は成功。残りの件は常に成功する */
    @Volatile private var inboxFailure: (() -> MockResponse)? = null

    /** 止めた応答を放す (止めたまま終えると、サーバーを閉じるのを待ってしまう) */
    private val release = java.util.concurrent.CountDownLatch(1)

    @After fun tearDown() {
        // 途中で落ちたときも、自動のやり直しを残さない (次のテストの loads() に数えられ、関係のないテストまで落ちる)
        ApplicationProvider.getApplicationContext<GiracleApp>().graph.setForeground(false)
        release.countDown()
        server.close()
    }

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    /** 応答の前に接続を切る (回線の失敗。アプリには IOException「unexpected end of stream」として届く) */
    private val connectionDrop = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }

    private fun status(code: Int) = { MockResponse.Builder().code(code).body("""{"message":"error"}""").build() }

    private fun startGraph(delays: List<Long>): AppGraph {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                return when (path) {
                    "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
                    "/api/user/sign-in" -> ok("""{"userId":"u1"}""")
                    "/api/user/info/u1" -> ok("""{"id":"u1","name":"me"}""")
                    "/api/server/config" -> ok("{}")
                    "/api/message/get-new" -> ok("{}")
                    "/api/message/inbox" -> inboxFailure?.invoke() ?: ok("[]")
                    else -> ok("[]") // channel/list・role/list・read-time/get・custom-emoji・notification/*・user/get-online
                }
            }
        }
        server.start()
        val graph = ApplicationProvider.getApplicationContext<GiracleApp>().graph
        graph.autoRetryDelaysMs = delays
        graph.setServer(server.url("/").toString(), false)
        graph.setForeground(true)
        return graph
    }

    /**
     * 読み込みを始めた回数 (アプリの記録で数える)。サーバーへの問い合わせでは数えない
     * (1 件が失敗すると、同じ読み込みの残りはサーバーに届く前に取り消されることがあるため)
     */
    private fun loads() = org.robolectric.shadows.ShadowLog.getLogsForTag("GiracleSync").count { it.msg.startsWith("initialLoad: start") }
    private fun wsOpened() = hits["/ws"]?.get() ?: 0

    private fun AppGraph.failed() = (phase.value as AppPhase.SignedIn).let { !it.ready && it.error != null }

    @Test fun connectionFailureRetriesAndStartsRealtime() = runBlocking<Unit> {
        inboxFailure = connectionDrop
        val graph = startGraph(delays = listOf(300L, 300L))
        graph.signIn("me", "pw")
        assertTrue("1 件の接続の失敗で、読み込みが失敗する", graph.failed())
        assertEquals("通信が途中で切れました", (graph.phase.value as AppPhase.SignedIn).error)
        assertEquals("まだ WebSocket は開かない", 0, wsOpened())
        // 自動のやり直しの間、「つないでいます…」に切り替えない (前回の内容・失敗の表示をちらつかせない)
        val loadingSeen = CopyOnWriteArrayList<Boolean>()
        val watch = graph.scope.launch { graph.loading.collect { loadingSeen.add(it) } }
        inboxFailure = null // 回線が持ち直した
        withTimeout(10_000) { graph.phase.first { (it as? AppPhase.SignedIn)?.ready == true } }
        watch.cancel()
        assertEquals("自動で 1 回やり直した", 2, loads())
        assertEquals("やり直しの間も loading は false のまま", listOf(false), loadingSeen.distinct())
        withTimeout(10_000) { while (wsOpened() == 0) delay(50) }
    }

    @Test fun stopsAfterLimitAndTriggerStartsAgain() = runBlocking<Unit> {
        inboxFailure = connectionDrop
        val graph = startGraph(delays = listOf(100L, 100L))
        graph.signIn("me", "pw")
        withTimeout(10_000) { while (loads() < 3) delay(20) }
        Thread.sleep(1_000)
        assertEquals("最初の 1 回と、上限の 2 回でやめる", 3, loads())
        assertTrue(graph.failed())
        // 外からのきっかけ (回線の復帰など) が来たら、数え直してまたやり直す
        graph.retryLoad()
        withTimeout(10_000) { while (loads() < 6) delay(20) }
        Thread.sleep(1_000)
        assertEquals(6, loads())
        assertEquals(0, wsOpened())
    }

    /**
     * 黙って動いている自動のやり直しが応答を待っている間に、外からのきっかけ (回線の復帰・「再試行」) が来たら、
     * それに付いて待たずに始め直し、やり直し中であることを出す (圏外の間に始めた試みは時間切れまで 10 秒待つことがあるため)
     */
    @Test fun triggerRestartsStalledQuietRetry() = runBlocking<Unit> {
        inboxFailure = connectionDrop
        val graph = startGraph(delays = listOf(100L))
        graph.signIn("me", "pw")
        assertTrue(graph.failed())
        val stalled = java.util.concurrent.CountDownLatch(1)
        inboxFailure = {
            inboxFailure = null // 次からは成功する
            stalled.countDown()
            release.await(30, java.util.concurrent.TimeUnit.SECONDS) // 自動のやり直しの受信箱は返さない
            ok("[]")
        }
        assertTrue("自動のやり直しが始まる", stalled.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("自動のやり直しの間は出さない", graph.loading.value)
        graph.retryLoad()
        assertTrue("きっかけで始め直すと、やり直し中を出す", graph.loading.value)
        withTimeout(5_000) { graph.phase.first { (it as? AppPhase.SignedIn)?.ready == true } }
        assertEquals("止まった試みに付かず、3 回目で読み込めた", 3, loads())
        withTimeout(5_000) { graph.loading.first { !it } }
    }

    @Test fun serverErrorRetries() = runBlocking<Unit> {
        inboxFailure = status(502)
        val graph = startGraph(delays = listOf(100L))
        graph.signIn("me", "pw")
        assertTrue(graph.failed())
        inboxFailure = null
        withTimeout(10_000) { graph.phase.first { (it as? AppPhase.SignedIn)?.ready == true } }
        assertEquals(2, loads())
    }

    @Test fun clientErrorDoesNotRetry() = runBlocking<Unit> {
        inboxFailure = status(400)
        val graph = startGraph(delays = listOf(100L))
        graph.signIn("me", "pw")
        assertTrue(graph.failed())
        Thread.sleep(1_500)
        assertEquals("4xx は待っても直らないので、今までどおりきっかけを待つ", 1, loads())
        assertFalse((graph.phase.value as AppPhase.SignedIn).ready)
    }
}
