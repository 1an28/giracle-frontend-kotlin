package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.Prefs
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.data.net.fetchString
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 起動時に一度に出す問い合わせ (読み込みの 10 件・アイコン・チャンネルの取り直しなど) が、同時に送る数の上限で並ばない (D-094)。
 * OkHttp の既定 (1 つのサーバーに 5 件まで) では、6 件目からは前のものが終わるまで送られず、往復 2 秒の回線で取り直しが 5 秒待たされた
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class HttpConcurrencyTest {
    private val server = MockWebServer()
    private val count = 15
    private val allArrived = CountDownLatch(count)

    @After fun tearDown() {
        server.close()
    }

    @Test fun fifteenRequestsReachTheServerTogether() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                allArrived.countDown()
                // 全部がサーバーに届くまで、どれにも応えない。上限で並ぶと、ここで待ち続ける
                val ok = allArrived.await(10, TimeUnit.SECONDS)
                return MockResponse.Builder().code(if (ok) 200 else 503).body("ok").build()
            }
        }
        server.start()
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-http-concurrency")
        val http = buildOkHttp(prefs, null)
        val bodies = withTimeout(30_000) {
            (1..count).map { i -> async { http.fetchString(Request.Builder().url(server.url("/r$i")).build()) } }.awaitAll()
        }
        assertEquals(List(count) { "ok" }, bodies)
    }
}
