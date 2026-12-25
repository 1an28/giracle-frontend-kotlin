package com.giracle.android

import com.giracle.android.data.net.TokenStore
import com.giracle.android.data.net.await
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.CacheControl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ログアウトした・入り直した後に、前のログインのトークンへ戻らない (D-195)。戻ると、前の人として送ってしまう */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StaleTokenTest {
    @get:Rule val tmp = TemporaryFolder()
    private val store = object : TokenStore { @Volatile override var token: String? = null }
    private var gate: CountDownLatch? = null
    private val arrived = CountDownLatch(1)
    @Volatile private var returned: String? = null
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            // サーバーは、ログイン中の応答に、受け取ったトークンを Set-Cookie で返す。アイコンは 1 日使い回せる
            override fun dispatch(request: RecordedRequest): MockResponse {
                val sent = request.headers["Cookie"]?.removePrefix("token=")
                val res = MockResponse.Builder().body("x")
                if (request.url.encodedPath == "/user/sign-in") return res.addHeader("Set-Cookie", "token=${request.url.query}; Path=/; HttpOnly").build()
                arrived.countDown()
                gate?.await(10, TimeUnit.SECONDS)
                if (sent != null) res.addHeader("Set-Cookie", "token=${returned ?: sent}; Path=/; HttpOnly")
                return res.addHeader("Cache-Control", "public, max-age=86400, immutable").build()
            }
        }
        start()
    }
    private val http by lazy { buildOkHttp(store, tmp.root) }

    @After fun tearDown() { gate?.countDown(); server.close() }

    /** 通信したら true、控えから出たら false */
    private suspend fun get(path: String, check: Boolean = false): Boolean {
        val req = Request.Builder().url(server.url(path)).apply { if (check) cacheControl(CacheControl.FORCE_NETWORK) }.build()
        return http.newCall(req).await().use { it.body.bytes(); it.networkResponse != null }
    }

    @Test fun cachedResponseDoesNotBringBackTheOldToken() = runBlocking {
        get("/user/sign-in?A"); assertEquals("A", store.token)
        get("/icon")
        store.token = null // ログアウト (アプリが自分で消す)
        assertFalse("控えから出る", get("/icon"))
        assertNull(store.token)
        get("/user/sign-in?B")
        assertFalse("控えから出る", get("/icon"))
        assertEquals("B", store.token)
        // 控えにトークンが残っていない (端末の保存では暗号化している)
        assertEquals(emptyList<String>(), tmp.root.walk().filter { it.isFile && "token=" in it.readText(Charsets.ISO_8859_1) }.map { it.name }.toList())
    }

    @Test fun lateResponseDoesNotBringBackTheOldToken() = runBlocking {
        get("/user/sign-in?A")
        gate = CountDownLatch(1)
        val late = async(kotlinx.coroutines.Dispatchers.IO) { get("/icon") }
        arrived.await(10, TimeUnit.SECONDS)
        store.token = null // 応答を待つ間にログアウトした
        gate!!.countDown(); late.await()
        assertNull(store.token)
        get("/user/sign-in?B"); assertEquals("B", store.token)
    }

    /** 途中の中継の控えが、別の人の応答を Set-Cookie ごと返しても、その人のトークンに替えない */
    @Test fun onlySignInGivesAToken() = runBlocking {
        get("/user/sign-in?A")
        returned = "other"
        get("/icon", check = true)
        assertEquals("A", store.token)
        returned = "" // 削除の指定
        get("/icon", check = true)
        assertEquals("A", store.token)
    }
}
