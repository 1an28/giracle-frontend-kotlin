package com.giracle.android

import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.TokenStore
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.notify.PushLookup
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * プッシュを受け取ったときの問い合わせ (#192、D-101)。遅れて届いたプッシュで、ほかの端末で既に読んだメッセージなら
 * 通知を出さない。分からないとき (問い合わせの失敗・時間切れ) は出す方に倒す。サーバーは偽のものを使う
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PushLookupTest {
    private val server = MockWebServer()
    private lateinit var api: GiracleApi
    private val created = "2026-12-01T12:29:00.000Z"

    /** サーバーが返す ch1 の既読時刻 (null なら ch1 の行を返さない) */
    @Volatile private var serverRead: String? = null
    /** true なら既読時刻の問い合わせに答えない (時間切れを試す) */
    @Volatile private var holdRead = false
    @Volatile private var messageFails = false
    private val release = CountDownLatch(1)

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = when {
                    path.endsWith("message/read-time/get") -> {
                        if (holdRead) release.await(30, TimeUnit.SECONDS)
                        val rows = listOfNotNull(
                            """{"userId":"me","channelId":"other","readTime":"2027-01-01T00:00:00.000Z"}""",
                            serverRead?.let { """{"userId":"me","channelId":"ch1","readTime":"$it"}""" },
                        )
                        """{"message":"ok","data":[${rows.joinToString(",")}]}"""
                    }
                    path.endsWith("message/m1") -> {
                        if (messageFails) return MockResponse.Builder().code(500).body("x").build()
                        """{"message":"ok","data":{"id":"m1","channelId":"ch1","userId":"u1","content":"hi","createdAt":"$created"}}"""
                    }
                    path.endsWith("channel/get-info/ch1") -> """{"message":"ok","data":{"id":"ch1","name":"general"}}"""
                    else -> return MockResponse.Builder().code(404).body("nf").build()
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val store = object : TokenStore { override var token: String? = null }
        api = GiracleApi(buildOkHttp(store, null), Endpoint.parse(server.url("/").toString())!!)
    }

    @After fun tearDown() {
        release.countDown()
        server.close()
    }

    private fun resolve(localRead: String? = null, timeoutMs: Long = 3000) = runBlocking {
        PushLookup.resolve(api, "ch1", "m1", knownChannelName = null, localReadTime = localRead, timeoutMs = timeoutMs)
    }

    /** ほかの端末で、メッセージ以降まで読んでいたら出さない (同じ時刻も既読。#49 の消去と同じ比べ方) */
    @Test fun readElsewhereSuppresses() {
        serverRead = created
        val r = resolve()
        assertTrue(r.alreadyRead)
    }

    /** 既読時刻がメッセージより前なら出す。送信者・チャンネル名・送信時刻もそろう */
    @Test fun unreadPosts() {
        serverRead = "2026-12-01T12:28:59.999Z"
        val r = resolve()
        assertFalse(r.alreadyRead)
        assertEquals("u1", r.message?.userId)
        assertEquals(created, r.message?.createdAt)
        assertEquals("general", r.channelName)
    }

    /** サーバーにまだ既読時刻が無いチャンネルは出す */
    @Test fun noReadTimePosts() {
        serverRead = null
        assertFalse(resolve().alreadyRead)
    }

    /** 手元の既読時刻だけで既読と分かれば出さない (サーバーの値が古くても) */
    @Test fun localReadSuppresses() {
        serverRead = "2026-12-01T00:00:00.000Z"
        assertTrue(resolve(localRead = "2026-12-01T12:30:00.000Z").alreadyRead)
    }

    /** 既読時刻の問い合わせが間に合わなければ、分かった分 (送信者など) で出す。待つのは上限まで */
    @Test fun readTimeoutPosts() {
        holdRead = true
        serverRead = created
        val start = System.nanoTime()
        val r = resolve(timeoutMs = 500)
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertFalse(r.alreadyRead)
        assertEquals("u1", r.message?.userId)
        assertTrue("took $tookMs ms", tookMs < 2500)
    }

    /** メッセージが取れない (送信時刻が分からない) なら、既読時刻があっても出す */
    @Test fun messageFailurePosts() {
        messageFails = true
        serverRead = "2027-01-01T00:00:00.000Z"
        val r = resolve()
        assertFalse(r.alreadyRead)
        assertNull(r.message)
        assertEquals("general", r.channelName)
    }

    /**
     * 起こされた直後だけ通信を止められた (D-200)。Android と同じく、名前を引けなかった結果を 2 秒覚える ([FakeDns]) ので、
     * それより短い間隔でやり直しても取れない
     */
    @Test fun retriesAfterBlockedDns() = runBlocking<Unit> {
        serverRead = "2026-12-01T12:00:00.000Z"
        val dns = FakeDns(blockedMs = 100)
        val a = api(dns)
        val first = PushLookup.resolve(a, "ch1", "m1", null, null, 3000)
        assertTrue(first.networkFailed)
        assertNull(first.message)
        val more = PushLookup.retry(first, a, "ch1", "m1", null, 3000)!!
        assertEquals("u1", more.message?.userId)
        assertEquals("general", more.channelName)
        assertFalse(more.alreadyRead)
    }

    /** 圏外のままなら 3 回で諦める */
    @Test fun givesUpWhenOffline() = runBlocking<Unit> {
        val dns = FakeDns(blockedMs = Long.MAX_VALUE)
        val a = api(dns)
        val waits = PushLookup.retryWaitsMs
        PushLookup.retryWaitsMs = List(waits.size) { 50L }
        try {
            assertNull(PushLookup.retry(PushLookup.resolve(a, "ch1", "m1", null, null, 3000), a, "ch1", "m1", null, 3000))
        } finally {
            PushLookup.retryWaitsMs = waits
        }
        assertEquals("3 件を、初めと 3 回", 12, dns.asked.get())
    }

    /** サーバーまで届いた失敗は、聞き直さない */
    @Test fun serverErrorIsNotRetried() {
        messageFails = true
        assertFalse(resolve().networkFailed)
    }

    private fun api(dns: Dns) = GiracleApi(
        buildOkHttp(object : TokenStore { override var token: String? = null }, null).newBuilder().dns(dns).build(),
        Endpoint.parse("http://giracle.test:${server.port}")!!,
    )

    /** 初めの [blockedMs] は引けない。引けなかった結果は 2 秒覚える (libcore の AddressCache) */
    private class FakeDns(private val blockedMs: Long) : Dns {
        val asked = AtomicInteger()
        private val start = System.nanoTime()
        private var failedUntil = 0L
        @Synchronized override fun lookup(hostname: String): List<InetAddress> {
            asked.incrementAndGet()
            val now = (System.nanoTime() - start) / 1_000_000
            if (now < failedUntil) throw UnknownHostException("cached")
            if (now < blockedMs) { failedUntil = now + 2_000; throw UnknownHostException("blocked") }
            return listOf(InetAddress.getLoopbackAddress())
        }
    }

    @Test fun isReadCompare() {
        assertTrue(PushLookup.isRead("2026-12-01T00:00:00Z", "2026-12-01T00:00:00.000Z"))
        assertFalse(PushLookup.isRead("2026-12-01T00:00:01Z", "2026-12-01T00:00:00Z"))
        assertFalse(PushLookup.isRead(null, "2026-12-01T00:00:00Z"))
        assertFalse(PushLookup.isRead("2026-12-01T00:00:00Z", ""))
    }
}
