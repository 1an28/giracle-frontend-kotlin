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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test fun isReadCompare() {
        assertTrue(PushLookup.isRead("2026-12-01T00:00:00Z", "2026-12-01T00:00:00.000Z"))
        assertFalse(PushLookup.isRead("2026-12-01T00:00:01Z", "2026-12-01T00:00:00Z"))
        assertFalse(PushLookup.isRead(null, "2026-12-01T00:00:00Z"))
        assertFalse(PushLookup.isRead("2026-12-01T00:00:00Z", ""))
    }
}
