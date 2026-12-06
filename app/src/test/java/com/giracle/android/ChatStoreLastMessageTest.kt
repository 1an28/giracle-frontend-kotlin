package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.CustomEmoji
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.Message
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ホームの行に出す、チャンネルごとの最後の発言 (D-105)。サーバーにこれを返す API は無いので、
 * アプリの中で知ったもの (スナップショット・WebSocket の新着・取った履歴・自分の送信) から作り、編集・削除に追従する。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreLastMessageTest {
    companion object {
        /** 標準絵文字の表 (アプリでは起動時に読む) */
        @org.junit.BeforeClass @JvmStatic fun loadEmoji() {
            val f = listOf(java.io.File("src/main/assets/emoji.tsv"), java.io.File("app/src/main/assets/emoji.tsv")).first { it.exists() }
            f.bufferedReader().useLines { com.giracle.android.data.Emojis.install(it) { true } }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()

    /** チャンネルごとに、履歴の問い合わせに返す id (新しい順に並べて返す)。最新まで (atEnd) として返す */
    private val serverHistory = java.util.concurrent.ConcurrentHashMap<String, List<Int>>()

    /** チャンネルごとの、応答の atTop・atEnd (既定は両方 true)。続きの読み込みを試すとき、端に着いていない応答を返すために使う */
    private val serverAtTop = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val serverAtEnd = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 履歴の問い合わせを止める門 (取り直しの最中に新着・削除が届く場合を作る)。[historyEntered] は止まった問い合わせの数を数える。
     * 応答の中身は、止まる前 (問い合わせが届いた時点) の [serverHistory] で作る
     */
    @Volatile private var historyGate: java.util.concurrent.CountDownLatch? = null
    private val historyEntered = java.util.concurrent.Semaphore(0)
    /** 門で止める問い合わせ (本文で選ぶ)。既定はすべて */
    @Volatile private var gateIf: (String) -> Boolean = { true }

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun t(n: Int) = "2026-11-14T00:00:%02d.000Z".format(n)
    private fun msg(id: Int, ch: String = "ch", user: String = "u2", content: String = "m$id") =
        Message(id = "$id", channelId = ch, userId = user, content = content, createdAt = t(id))

    private val http by lazy { buildOkHttp(Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-last-message"), null) }
    private val ep by lazy { startServer(); Endpoint.parse(server.url("/").toString())!! }

    /** 同じ偽のサーバーにつなぐ、新しいストア (起動し直しを表す) */
    private fun store(snapshot: Snapshot = Snapshot(userId = "u1", me = User(id = "u1", name = "me"))): ChatStore {
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Context>(), "test-last-message")
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope).apply { restore(snapshot) }
    }

    private fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = when {
                    path.contains("channel/get-history/") -> {
                        val ch = path.substringAfterLast("/")
                        val history = serverHistory[ch].orEmpty().sortedDescending()
                            .joinToString(",") { AppJson.encodeToString(Message.serializer(), msg(it, ch)) }
                        val reqBody = request.body?.utf8().orEmpty()
                        historyGate?.takeIf { gateIf(reqBody) }?.let { g -> historyEntered.release(); check(g.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "門が開かない" } }
                        """{"message":"ok","data":{"history":[$history],"atTop":${serverAtTop[ch] ?: true},"atEnd":${serverAtEnd[ch] ?: true}}}"""
                    }
                    path.contains("message/send") -> {
                        val m = Message(id = "50", channelId = "ch", userId = "u1", content = "送った", createdAt = t(50))
                        """{"message":"ok","data":${AppJson.encodeToString(Message.serializer(), m)}}"""
                    }
                    path.contains("user/info/u2") -> """{"message":"ok","data":{"id":"u2","name":"bob"}}"""
                    else -> return MockResponse.Builder().code(404).body("""{"message":"not found"}""").build()
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
    }

    private suspend fun ChatStore.ws(signal: String, data: kotlinx.serialization.json.JsonElement) = handle(WsFrame(signal, data))
    private suspend fun ChatStore.wsNew(m: Message) = ws("message::SendMessage", AppJson.encodeToJsonElement(Message.serializer(), m))
    private fun ChatStore.lastId(ch: String = "ch") = lastMessage(ch).value?.id

    /** 開いたことのない (履歴を持たない) チャンネルでも、WebSocket の新着で進む。遅れて届いた古いものでは戻らない */
    @Test fun newMessageAdvancesEvenWithoutHistory() = runBlocking {
        val store = store()
        assertNull(store.lastMessage("ch").value)
        store.wsNew(msg(3))
        assertEquals("3", store.lastId())
        store.wsNew(msg(2))
        assertEquals("3", store.lastId())
        store.wsNew(msg(4))
        assertEquals("4", store.lastId())
    }

    /** 編集の知らせで、最後の発言の本文が変わる。ほかの発言の編集では変わらない */
    @Test fun editUpdatesLast() = runBlocking {
        val store = store()
        store.wsNew(msg(3))
        // サーバーは発言をまるごと送る (userId・createdAt が無いと読めず、本文を変えない)
        store.ws("message::UpdateMessage", buildJsonObject { put("id", "3"); put("channelId", "ch"); put("userId", "u2"); put("createdAt", t(3)); put("content", "直した"); put("isEdited", true) })
        assertEquals("直した", store.lastMessage("ch").value?.content)
        store.ws("message::UpdateMessage", buildJsonObject { put("id", "2"); put("channelId", "ch"); put("userId", "u2"); put("createdAt", t(2)); put("content", "別の") })
        assertEquals("直した", store.lastMessage("ch").value?.content)
    }

    /** 取った履歴 (最新まで) で合わせる。削除されると、手元の履歴の 1 つ前に戻る。履歴が無ければ空にする */
    @Test fun fetchAndDelete() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store()
        withTimeout(10_000) { store.openChannel("ch") }
        assertEquals("3", store.lastId())
        store.ws("message::MessageDeleted", buildJsonObject { put("messageId", "3"); put("channelId", "ch") })
        assertEquals("2", store.lastId())
        // 最後でない発言の削除では変わらない
        store.ws("message::MessageDeleted", buildJsonObject { put("messageId", "1"); put("channelId", "ch") })
        assertEquals("2", store.lastId())

        // 履歴を持たないチャンネル: 1 つ前が分からないので空にする
        store.wsNew(msg(7, ch = "other"))
        store.ws("message::MessageDeleted", buildJsonObject { put("messageId", "7"); put("channelId", "other") })
        assertNull(store.lastMessage("other").value)
    }

    /**
     * 取り直した履歴は正しいので、手元の最後の発言より古くても置き換える (離れている間に消された)。
     * 前回の内容 (キャッシュ) の履歴は、手元のものより新しいときだけ使う
     */
    @Test fun fetchedHistoryWinsOverStaleButCacheDoesNot() = runBlocking {
        serverHistory["ch"] = listOf(1, 2)
        val store = store(
            Snapshot(
                userId = "u1", me = User(id = "u1", name = "me"),
                histories = mapOf("ch" to listOf(msg(5), msg(4))),
                lastMessages = mapOf("ch" to msg(9)),
            ),
        )
        assertEquals("9", store.lastId())
        withTimeout(10_000) { store.openChannel("ch") }
        assertEquals("2", store.lastId())
    }

    /**
     * 取っている間に届いた新着を、届く前の応答で戻さない (レビューの指摘)。`jumpToMessage` (と `loadNewer`) は取り直しの控えを使わず、
     * 最新側まで揃っていない一覧には新着を足さないので、応答の先頭は新着より古い
     */
    @Test fun newMessageDuringFetchIsNotOverwritten() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store()
        gateIf = { it.contains("\"newer\"") }
        val gate = java.util.concurrent.CountDownLatch(1).also { historyGate = it }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { store.jumpToMessage("ch", "2") }
        // 新しい側 (最新まで) の問い合わせが止まってから、新着を流す
        check(historyEntered.tryAcquire(1, 10, java.util.concurrent.TimeUnit.SECONDS))
        store.wsNew(msg(9))
        assertEquals("9", store.lastId())
        gate.countDown()
        withTimeout(10_000) { job.await() }
        assertEquals("9", store.lastId())
    }

    /** 取り直している間に最後の発言が消されたら、消される前の応答で戻さない (レビューの指摘) */
    @Test fun deletedDuringFetchIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store()
        withTimeout(10_000) { store.openChannel("ch") }
        assertEquals("3", store.lastId())
        val gate = java.util.concurrent.CountDownLatch(1).also { historyGate = it }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { store.jumpToLatest("ch") }
        check(historyEntered.tryAcquire(1, 10, java.util.concurrent.TimeUnit.SECONDS))
        store.ws("message::MessageDeleted", buildJsonObject { put("messageId", "3"); put("channelId", "ch") })
        assertEquals("2", store.lastId())
        gate.countDown()
        withTimeout(10_000) { job.await() }
        assertEquals("2", store.lastId())
        assertEquals(listOf("2", "1"), store.ids())
    }

    private fun ChatStore.ids(ch: String = "ch") = history(ch).value.messages.map { it.id }

    /** 止めた問い合わせの間に [id] の削除を流してから、門を開けて [block] の終わりを待つ。応答は削除の前の中身 */
    private suspend fun <T> deleteWhileFetching(store: ChatStore, id: String, gateWhen: (String) -> Boolean = { true }, start: suspend () -> T): T {
        gateIf = gateWhen
        val gate = java.util.concurrent.CountDownLatch(1).also { historyGate = it }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { start() }
        check(historyEntered.tryAcquire(1, 10, java.util.concurrent.TimeUnit.SECONDS))
        store.ws("message::MessageDeleted", buildJsonObject { put("messageId", id); put("channelId", "ch") })
        gate.countDown()
        return withTimeout(10_000) { job.await() }
    }

    /** チャンネルを開く取り直し (キャッシュから) の間に消された発言が、一覧に戻らない */
    @Test fun deletedDuringOpenChannelIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store(
            Snapshot(userId = "u1", me = User(id = "u1", name = "me"), histories = mapOf("ch" to listOf(msg(2), msg(1)))),
        )
        deleteWhileFetching(store, "3") { store.openChannel("ch") }
        assertEquals(listOf("2", "1"), store.ids())
        assertEquals("2", store.lastId())
    }

    /** 初めて開く取り直しの間に消された発言が、一覧に戻らない */
    @Test fun deletedDuringFirstOpenIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store()
        deleteWhileFetching(store, "3") { store.openChannel("ch") }
        assertEquals(listOf("2", "1"), store.ids())
        assertEquals("2", store.lastId())
    }

    /** メッセージへ飛ぶ読み込みの間に消された発言が、一覧に戻らない。飛び先そのものが消されたら「見つからない」 */
    @Test fun deletedDuringJumpToMessageIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        val store = store()
        val found = deleteWhileFetching(store, "3", { it.contains("\"newer\"") }) { store.jumpToMessage("ch", "2") }
        assertEquals(true, found)
        assertEquals(listOf("2", "1"), store.ids())
        assertEquals("2", store.lastId())

        val store2 = store()
        val found2 = deleteWhileFetching(store2, "2", { it.contains("\"newer\"") }) { store2.jumpToMessage("ch", "2") }
        assertEquals(false, found2)
        assertEquals(listOf("3", "1"), store2.ids())
    }

    /** 新しい側の続きの読み込みの間に消された発言が、一覧に戻らない */
    @Test fun deletedDuringLoadNewerIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(1, 2, 3)
        serverAtEnd["ch"] = false
        val store = store()
        withTimeout(10_000) { store.jumpToLatest("ch") }
        assertEquals(listOf("3", "2", "1"), store.ids())
        serverHistory["ch"] = listOf(1, 2, 3, 4, 5)
        serverAtEnd["ch"] = true
        deleteWhileFetching(store, "5") { store.loadNewer("ch") }
        assertEquals(listOf("4", "3", "2", "1"), store.ids())
        assertEquals("4", store.lastId())
    }

    /** 古い側の続きの読み込みの間に消された発言が、一覧に戻らない */
    @Test fun deletedDuringLoadOlderIsNotRestored() = runBlocking {
        serverHistory["ch"] = listOf(11, 12, 13)
        serverAtTop["ch"] = false
        val store = store()
        withTimeout(10_000) { store.jumpToLatest("ch") }
        assertEquals(listOf("13", "12", "11"), store.ids())
        serverHistory["ch"] = listOf(1, 2, 11, 12, 13)
        deleteWhileFetching(store, "1") { store.loadOlder("ch") }
        assertEquals(listOf("13", "12", "11", "2"), store.ids())
    }

    /** 前回の内容の履歴が、保存した最後の発言より新しければ、そちらにする */
    @Test fun restoreTakesNewerOfSnapshotAndCache() {
        val store = store(
            Snapshot(
                userId = "u1", me = User(id = "u1", name = "me"),
                histories = mapOf("ch" to listOf(msg(5), msg(4)), "b" to listOf(msg(2, ch = "b"))),
                lastMessages = mapOf("ch" to msg(3), "b" to msg(6, ch = "b")),
            ),
        )
        assertEquals("5", store.lastId("ch"))
        assertEquals("6", store.lastId("b"))
    }

    /** 自分の送信は、応答が来た時点で最後の発言になる (WebSocket を待たない)。送信中の仮のものは使わない */
    @Test fun ownSendBecomesLast() = runBlocking {
        val store = store()
        store.wsNew(msg(3))
        withTimeout(10_000) { store.send("ch", "送った", emptyList(), null) }
        assertEquals("50", store.lastId())
        assertEquals("あなた", store.lastPreviewNow("ch")?.sender)
    }

    /** スナップショットに残し、次の起動で戻る (行に要らない URL のプレビュー・リアクションは外す) */
    @Test fun snapshotRoundTrip() = runBlocking {
        val store = store()
        store.wsNew(msg(3, ch = "a"))
        store.wsNew(msg(4, ch = "b"))
        val snap = store.snapshot()!!
        assertEquals(setOf("a", "b"), snap.lastMessages.keys)
        val decoded = AppJson.decodeFromString(Snapshot.serializer(), AppJson.encodeToString(Snapshot.serializer(), snap))
        val again = store(decoded)
        assertEquals("3", again.lastId("a"))
        assertEquals("4", again.lastId("b"))
    }

    /** 送信者の名前が後から届いたら、行の 2 段目にも付く (同じ値のあいだは流さない) */
    @Test fun previewPicksUpSenderNameLater() = runBlocking {
        val store = store()
        store.wsNew(msg(3))
        val p = withTimeout(10_000) { store.lastPreview("ch").first { it?.sender != null } }
        assertEquals("bob", p?.sender)
        assertEquals("m3", p?.text)
    }

    /** 2 段目の文の作り方: 本文のメンション・チャンネル・絵文字・リンク・改行、自分、添付だけ、システムメッセージ */
    @Test fun previewText() {
        val users = mapOf("u1" to User("u1", "me"), "u2" to User("u2", "bob"))
        val channels = listOf(Channel("c9", "雑談"))
        val emoji = listOf(CustomEmoji(code = "party"))
        fun p(m: Message) = ChatStore.previewOf(m, "u1", users, channels, emoji)

        val body = p(msg(1, content = "@<u2> さん\n#<c9> を見て :<smile> :<party> &<c9:abc>"))
        assertEquals("bob", body.sender)
        assertEquals("@bob さん #雑談 を見て 😄 :party: [リンク]", body.text)
        assertEquals(t(1), body.createdAt)

        assertEquals("あなた", p(msg(2, user = "u1")).sender)
        // まだ分からない人は名前を付けない
        assertNull(p(msg(3, user = "u3")).sender)

        val img = FileAttached(id = "f1", actualFileName = "a.png", type = "image/png")
        val pdf = FileAttached(id = "f2", actualFileName = "資料.pdf", type = "application/pdf")
        assertEquals("[画像]", p(msg(4, content = "").copy(files = listOf(img))).text)
        assertEquals("[ファイル] 資料.pdf", p(msg(4, content = "").copy(files = listOf(pdf))).text)
        assertEquals("[画像 2 件]", p(msg(4, content = "").copy(files = listOf(img, img.copy(id = "f3")))).text)
        assertEquals("[ファイル 2 件]", p(msg(4, content = "").copy(files = listOf(img, pdf))).text)
        // 本文があれば本文
        assertEquals("見て", p(msg(4, content = "見て").copy(files = listOf(img))).text)

        val sys = p(msg(5, user = "SYSTEM", content = """{"targetUserId":"u2","messageTerm":"CHANNEL_JOIN"}""").copy(isSystemMessage = true))
        assertNull(sys.sender)
        assertEquals("bobさんがチャンネルへ参加しました！", sys.text)
    }
}
