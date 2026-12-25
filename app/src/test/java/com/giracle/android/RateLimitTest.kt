package com.giracle.android

import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.RequestBudget
import com.giracle.android.data.net.TokenStore
import com.giracle.android.data.net.URGENT_IMAGE_HEADER
import com.giracle.android.data.net.await
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.data.net.imageHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** サーバーの回数制限で、ログインと回線 (IP) を失わない (D-194) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RateLimitTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refusals = AtomicInteger()
    private val store = object : TokenStore {
        @Volatile override var token: String? = "A"
        @Volatile var dead: String? = null
        override fun onRateLimited(token: String) { dead = token }
        override fun onUnauthorized(token: String) { refusals.incrementAndGet() }
        override fun isDead(token: String?) = token != null && token == dead
    }

    /** サーバーの数え方の真似。[limit] を超えたらトークンを消し、後は未ログインとして数える */
    private var limit = 200
    @Volatile private var valid = true
    private val authorized = AtomicInteger()
    private val anonymous = AtomicInteger()
    private val urgentHeaderSeen = AtomicInteger()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.headers[URGENT_IMAGE_HEADER] != null) urgentHeaderSeen.incrementAndGet()
                val slow = MockResponse.Builder().headersDelay(20, TimeUnit.MILLISECONDS)
                if (!valid || request.headers["Cookie"] != "token=A") {
                    val n = anonymous.incrementAndGet()
                    return if (n > 25) slow.code(429).body("Too Many Requests").build() else slow.code(401).body("Invalid token").build()
                }
                if (authorized.incrementAndGet() > limit) { valid = false; return slow.code(429).body("Too Many Requests").build() }
                if (request.url.encodedPath.startsWith("/icon")) slow.addHeader("Cache-Control", "public, max-age=86400")
                return slow.body("x").build()
            }
        }
        start()
    }
    private val budget = RequestBudget()
    private val http by lazy { buildOkHttp(store, tmp.root, budget) }
    private val images by lazy { imageHttp(http) }

    @After fun tearDown() { scope.cancel(); images.dispatcher.cancelAll(); http.dispatcher.cancelAll(); server.close() }

    private suspend fun OkHttpClient.code(path: String, post: Boolean = false): Int =
        newCall(Request.Builder().url(server.url(path)).apply { if (post) post("{}".toRequestBody()) }.build()).await().use { it.body.bytes(); it.code }
    private fun manyIcons(n: Int, name: String = "icon") = List(n) { i -> scope.async { runCatching { images.code("/$name/$i") }.getOrNull() } }
    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < end) { "時間切れ: $what" }; Thread.sleep(10) }
    }

    @Test fun imagesStopBeforeTheLimitAndOthersStillPass() = runBlocking {
        val icons = manyIcons(180)
        waitFor("画像の上限") { authorized.get() == 140 }
        Thread.sleep(500)
        assertEquals(140, authorized.get())
        // 画像が待っている間も、履歴と送信はすぐ通る
        withTimeout(3_000) {
            assertEquals(200, http.code("/history"))
            assertEquals(200, http.code("/send", post = true))
        }
        // 控えにある画像も、待たずに出る (どれが先に取れたかは決まっていないので、取れたものから選ぶ)
        val got = icons.indexOfFirst { it.isCompleted }
        withTimeout(3_000) { assertEquals(200, images.code("/icon/$got")) }
        assertEquals(142, authorized.get())
        assertEquals(0, anonymous.get())
    }

    /** 履歴などの読み込みが、同時に送れる数より多く待っていても、送信はすぐ通る。利用者が待っている画像は、一覧の画像より先に通る */
    @Test fun sendingPassesWhileManyReadsWait() = runBlocking {
        manyIcons(140).awaitAll()
        val waitingIcon = manyIcons(1, "late")
        withTimeout(3_000) {
            val r = Request.Builder().url(server.url("/opened")).header(URGENT_IMAGE_HEADER, "1").build()
            assertEquals(200, images.newCall(r).await().use { it.code })
        }
        val reads = List(100) { scope.async { runCatching { http.code("/history/$it") } } }
        waitFor("読み込みの上限") { authorized.get() == 180 }
        Thread.sleep(300)
        withTimeout(3_000) { repeat(5) { assertEquals(200, http.code("/send", post = true)) } }
        assertEquals(185, authorized.get())
        assertTrue(waitingIcon.none { it.isCompleted } && reads.count { it.isCompleted } == 39)
        assertTrue(urgentHeaderSeen.get() == 0)
    }

    /** 履歴は POST で取るが、読み込みとして数える。速くさかのぼっても、送信と、送ったものが届いたかの確かめの分を使い切らない (D-209) */
    @Test fun sendingPassesWhileHistoryWaits() = runBlocking {
        val api = GiracleApi(http, Endpoint.parse(server.url("/").toString())!!)
        val pages = List(210) { scope.async { runCatching { api.history("c0") } } }
        waitFor("読み込みの上限") { authorized.get() >= 180 }
        Thread.sleep(500)
        assertEquals(180, authorized.get())
        // 偽のサーバーの応答は解析できないので、届いた数だけを見る
        withTimeout(3_000) {
            repeat(3) { runCatching { api.react("m0", "c0", "tada") } }
            repeat(2) { runCatching { api.history("c0", forSend = true) } }
        }
        assertEquals(185, authorized.get())
        assertTrue(pages.any { !it.isCompleted })
    }

    /** 画面から外れて取り消された画像は、待っていても送らない */
    @Test fun cancelledImagesAreNotSent() = runBlocking {
        manyIcons(140).awaitAll()
        val waiting = manyIcons(50, "late")
        Thread.sleep(300)
        images.dispatcher.cancelAll()
        withTimeout(5_000) { waiting.awaitAll() }
        assertEquals(140, authorized.get())
    }

    /** サーバーの上限が既定より低くて断られた。飛んでいた分と待ち列が、未ログインの回数を使い切らない */
    @Test fun nothingMoreIsSentAfterTheTokenIsRemoved() = runBlocking {
        limit = 60
        val icons = manyIcons(300)
        val lists = List(100) { scope.async { http.code("/history/$it") } }
        withTimeout(20_000) { icons.awaitAll(); lists.awaitAll() }
        assertTrue("未ログインで ${anonymous.get()} 回", anonymous.get() <= 18)
        val before = anonymous.get()
        assertEquals("通信せずに断る", 401, http.code("/history"))
        assertEquals(401, http.code("/user/verify-token"))
        assertEquals(before, anonymous.get())
        assertTrue(refusals.get() > 0) // ログインを終わらせるきっかけ
    }

    /** 期限切れなど、ほかの理由で無効になったときも同じ。確かめだけは通す */
    @Test fun onlyTheCheckIsSentAfterInvalidToken() = runBlocking {
        valid = false
        val icons = manyIcons(100)
        withTimeout(10_000) { icons.awaitAll() }
        val before = anonymous.get()
        assertTrue("未ログインで $before 回", before <= 18)
        assertEquals(401, http.code("/history"))
        assertEquals(before, anonymous.get())
        // まだ有効だと分かったら、また送る
        valid = true
        assertEquals(200, http.code("/user/verify-token"))
        assertEquals(200, http.code("/history"))
    }

    @Test fun signedOutImagesAreNotSent() = runBlocking {
        store.token = null
        manyIcons(30).awaitAll()
        assertEquals(0, anonymous.get())
    }
}
