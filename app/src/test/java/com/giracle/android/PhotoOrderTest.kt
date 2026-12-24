package com.giracle.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.PendingShare
import com.giracle.android.ui.SharedContent
import com.giracle.android.ui.channel.Attachment
import com.giracle.android.ui.channel.Composer
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 何枚か選んだ添付が、選んだ順に並ぶ (#324、D-174)。サーバーはアップロードが済んだ順に並べて返す (手元のサーバーで確かめた) ので、
 * 偽のサーバーで、済んだ順と、送信の fileIds の順を見る
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class PhotoOrderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private val channelId = "ch-order"
    /** 届いた順 (応答を待っているものも含む) */
    private val arrived = CopyOnWriteArrayList<String>()
    /** サーバーの表に入った順 */
    private val stored = CopyOnWriteArrayList<String>()
    /** 開けるまで、その名前のアップロードへの応答を止める */
    private val gates = names.associateWith { CountDownLatch(1) }
    @Volatile private var reject: String? = null
    /** この名前のアップロードは、届いた後で接続を切る */
    @Volatile private var drop: String? = null
    @Volatile private var dropAll = false
    @Volatile private var sent: String? = null

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                if (request.url.encodedPath.endsWith("/ws")) return MockResponse.Builder().webSocketUpgrade(object : okhttp3.WebSocketListener() {
                    override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) { webSocket.close(code, null) } // 閉じ返さないと、サーバーが止まらない
                }).build()
                if (request.url.encodedPath.endsWith("message/send")) {
                    sent = body
                    return json(200, """{"message":"ok","data":{"id":"m1","channelId":"$channelId","userId":"u1","content":"","createdAt":"2026-12-24T00:00:00.000Z"}}""")
                }
                if (!request.url.encodedPath.endsWith("message/file/upload")) return json(404, "{}")
                val name = names.first { body.contains(it) }
                arrived += name
                gates.getValue(name).await(30, TimeUnit.SECONDS)
                if (dropAll || name == drop) return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                if (name == reject) return json(400, "断りました")
                stored += name
                return json(200, """{"message":"ok","data":{"fileId":{"id":"id-$name"}}}""")
            }
        }
        server.start()
        Drafts.clear(ctx)
        graph.setServer(server.url("/").toString(), true)
        Robolectric.setupContentProvider(OrderProvider::class.java, OrderProvider.AUTHORITY)
    }

    @After fun tearDown() {
        PendingShare.content = null
        PendingShare.target = null
        gates.values.forEach { it.countDown() }
        graph.ws.stop()
        server.close()
        Drafts.clear(ctx)
    }

    private fun await(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "${ms}ms 待っても条件が満たされない (届いた $arrived、入った $stored、並び ${list().map { it.name to it.error }})" }
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(20)
        }
    }
    private fun settle() = repeat(15) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle(); Thread.sleep(20) }
    private fun list(): List<Attachment> = Drafts.attachmentsOf(channelId)
    private fun open(vararg n: String) = n.forEach { gates.getValue(it).countDown() }

    private fun pick(n: Int) {
        val uris = names.take(n).map { android.net.Uri.parse("content://${OrderProvider.AUTHORITY}/$it") }
        for (u in uris) Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(u) { "abc".byteInputStream() }
        PendingShare.content = SharedContent(uris, null)
        PendingShare.target = channelId
        rule.setContent {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store) { Composer(channelId, replyTo = null, onCancelReply = {}) }
        }
        await { arrived.isNotEmpty() }
    }

    /** WebSocket がつながる (電波で失敗した添付は、これでやり直す) */
    private fun reconnect() = graph.ws.start()

    /** 送って、入力欄の並び・サーバーに入った順・fileIds の順がそろっていることを見る */
    private fun sendAndCheck(vararg order: String) {
        await { list().none { it.fileId == null } }
        assertEquals(order.toList(), list().map { it.name })
        val send = rule.onNodeWithTag(TestTags.COMPOSER_SEND)
        rule.waitForIdle()
        send.assertIsEnabled()
        send.performClick()
        await { sent != null }
        assertEquals(order.toList(), Regex("id-(\\w\\.txt)").findAll(sent!!).map { it.groupValues[1] }.toList())
        assertEquals(order.toList(), stored.filter { it in order })
    }

    /** 後ろの 2 つはいつでも済むのに、1 つ目が済むまで送り始めない */
    @Test fun uploadsInChosenOrder() {
        open("b.txt", "c.txt")
        pick(3)
        settle()
        assertEquals(listOf("a.txt"), arrived.toList())
        assertEquals(listOf(false, true, true), list().map { it.queued })
        assertEquals(2, rule.onAllNodesWithText("順番待ち").fetchSemanticsNodes().size)
        open("a.txt")
        sendAndCheck("a.txt", "b.txt", "c.txt")
    }

    /** 待っている 2 つ目を外しても、3 つ目が 1 つ目を追い越さない */
    @Test fun removingQueuedOneDoesNotLetNextOvertake() {
        open("b.txt", "c.txt")
        pick(3)
        rule.onAllNodesWithContentDescription("外す")[1].performClick()
        settle()
        assertEquals(listOf("a.txt"), arrived.toList())
        open("a.txt")
        sendAndCheck("a.txt", "c.txt")
    }

    /** 送っている最中の 1 つ目を外すと、次が進む */
    @Test fun removingActiveOneLetsNextGo() {
        open("b.txt", "c.txt")
        pick(3)
        rule.onAllNodesWithContentDescription("外す")[0].performClick()
        sendAndCheck("b.txt", "c.txt")
    }

    /** 1 つ目が断られても、後ろは順に進む */
    @Test fun rejectedOneDoesNotStopTheRest() {
        reject = "a.txt"
        open("a.txt", "b.txt", "c.txt")
        pick(3)
        await { list().count { it.fileId != null } == 2 }
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), arrived.toList())
        rule.onAllNodesWithContentDescription("外す")[0].performClick()
        rule.waitForIdle()
        sendAndCheck("b.txt", "c.txt")
    }

    /** 1 つ目だけ電波で失敗し、つながってやり直したら、入力欄でも後ろに動く (サーバーでの並びと同じ) */
    @Test fun retriedOneMovesToTheEnd() {
        drop = "a.txt"
        open("a.txt", "b.txt", "c.txt")
        pick(3)
        await { list().count { it.fileId != null } == 2 && list()[0].waitingNetwork }
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), list().map { it.name })
        drop = null
        reconnect()
        sendAndCheck("b.txt", "c.txt", "a.txt")
    }

    /** 全部が電波で失敗したら、やり直しは選んだ順 */
    @Test fun allRetriedKeepChosenOrder() {
        dropAll = true
        open("a.txt", "b.txt", "c.txt")
        pick(3)
        await { list().all { it.waitingNetwork } }
        dropAll = false
        reconnect()
        sendAndCheck("a.txt", "b.txt", "c.txt")
    }

    /** 送れずに戻った添付は、待つ間に選んだものの前に入る (先にアップロードしたので、サーバーでも前に並ぶ) */
    @Test fun attachmentsReturnedByFailedSendComeFirst() {
        fun done(n: String) = Attachment(android.net.Uri.EMPTY, n, 3).apply { fileId = n }
        Drafts.attachmentsOf(channelId) += done("c.txt")
        Drafts.failSend(ctx, channelId, "", listOf(done("a.txt"), done("b.txt")))
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), list().map { it.name })
    }

    companion object { val names = listOf("a.txt", "b.txt", "c.txt") }
}

/** URI の終わりを名前として返す、テスト用のファイルの置き場 */
class OrderProvider : android.content.ContentProvider() {
    companion object { const val AUTHORITY = "com.giracle.android.test.order" }
    override fun onCreate() = true
    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor {
        val cols = projection ?: arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        return android.database.MatrixCursor(cols).apply {
            addRow(cols.map<String, Any> { if (it == android.provider.OpenableColumns.SIZE) 3L else uri.lastPathSegment!! }.toTypedArray())
        }
    }
    override fun getType(uri: android.net.Uri) = "text/plain"
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
