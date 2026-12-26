package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.search.SearchQuery
import com.giracle.android.ui.search.searchSnippet
import com.giracle.android.ui.search.searchWords
import com.giracle.android.data.AvatarFreshness
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.UploadFile
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 実際のバックエンドに対する結合テスト。
 * devtools/start-local-stack.sh でサーバーを立て、環境変数 GIRACLE_TEST_SERVER (例: http://localhost:3333)
 * と、管理者の GIRACLE_TEST_ADMIN_USER / GIRACLE_TEST_ADMIN_PASS を指定したときだけ動く。
 * 2 人のユーザー (WebSocket 付き) を作り、Web 版の主要な操作が一通り通ることを確かめる。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LiveServerTest {
    private val server = System.getenv("GIRACLE_TEST_SERVER")
    private val scopes = mutableListOf<CoroutineScope>()

    class Client(
        val api: GiracleApi, val ws: WsClient, val store: ChatStore, val prefs: Prefs, val http: okhttp3.OkHttpClient,
        val ep: Endpoint, val wsMemory: WsClient.UrlMemory,
    )

    private fun client(name: String): Client {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-$name")
        prefs.clearSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val ep = Endpoint.parse(server!!)!!
        val http = buildOkHttp(prefs, null)
        val api = GiracleApi(http, ep)
        val wsMemory = WsClient.UrlMemory.InProcess()
        val ws = WsClient(http, scope, urlMemory = wsMemory) { ep }
        return Client(api, ws, ChatStore(api, ws, prefs, scope), prefs, http, ep, wsMemory)
    }

    @After fun tearDown() { scopes.forEach { it.cancel() } }

    private suspend fun <T> eventually(timeoutMs: Long = 8000, f: suspend () -> T?): T = withTimeout(timeoutMs) {
        while (true) { f()?.let { return@withTimeout it }; delay(100) }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    @Test fun fullFlow() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)

        // 管理者で招待コードを作り、2 人登録する
        val admin = client("admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        val invite = "inv$suffix"
        admin.api.createInvite(invite, 10)
        val a = client("a"); val b = client("b")
        a.api.signUp("alice$suffix", "pass1234", invite)
        b.api.signUp("bob$suffix", "pass1234", invite)
        val aId = a.api.signIn("alice$suffix", "pass1234").userId
        val bId = b.api.signIn("bob$suffix", "pass1234").userId
        assertTrue(a.prefs.token != null)

        // チャンネル作成・参加
        val ch = admin.api.createChannel("test$suffix", "テスト用").channelId
        a.api.joinChannel(ch); b.api.joinChannel(ch)

        // 初期読み込み + WebSocket 接続
        a.store.initialLoad(aId); b.store.initialLoad(bId)
        eventually { if (a.ws.state.value == WsClient.State.Connected && b.ws.state.value == WsClient.State.Connected) true else null }
        // start-local-stack.sh の Web 版 (最新) は /api だけを転送する。/ws に戻らず /api/ws でつながる (#259、D-135)
        assertEquals(a.ep.wsUrls.first(), a.wsMemory.load())
        assertTrue(a.store.me.value!!.channelJoin.any { it.channelId == ch })

        // 履歴を開き、B の送信を A が WS で受け取る
        a.store.openChannel(ch)
        // 外のサイトに頼らないよう、つながらない宛先にする
        b.store.send(ch, "こんにちは @<$aId> https://example.invalid/a", emptyList(), null)
        val got = eventually { a.store.history(ch).value.messages.firstOrNull { it.userId == bId && !it.isSystemMessage } }
        assertEquals("こんにちは @<$aId> https://example.invalid/a", got.content)
        // メンションが A の通知に入る
        eventually { a.store.inbox.value.firstOrNull { it.message.id == got.id } }

        // リアクション (追加と削除が WS で反映される)
        a.store.toggleReaction(got, "thumbsup")
        val reacted = eventually { a.store.history(ch).value.messages.first { it.id == got.id }.takeIf { m -> m.reactionSummary.any { it.emojiCode == "thumbsup" && it.includingYou } } }
        assertEquals(1, reacted.reactionSummary.first().count)
        assertEquals(listOf(aId), a.api.whoReacted(got.id, "thumbsup"))
        a.store.toggleReaction(reacted, "thumbsup")
        eventually { a.store.history(ch).value.messages.first { it.id == got.id }.takeIf { it.reactionSummary.isEmpty() } }

        // 返信・編集・削除
        a.store.send(ch, "返信です", emptyList(), got.id)
        val reply = eventually { b.store.inbox.value.firstOrNull { it.type == "reply" } }
        assertEquals(got.id, reply.message.replyingMessageId)
        b.api.edit(got.id, "編集後")
        eventually { a.store.history(ch).value.messages.first { it.id == got.id }.takeIf { it.isEdited && it.content == "編集後" } }
        b.api.delete(got.id)
        eventually { if (a.store.history(ch).value.messages.none { it.id == got.id }) true else null }

        // ファイル添付 (画像) と画像サイズ
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAADCAIAAAA2iEnWAAAAEElEQVR4nGP4z8AARAwoFABE0AX7pM/egAAAAABJRU5ErkJggg==")
        val fileId = a.api.uploadFile(ch, UploadFile("dot.png", "image/png", png.toRequestBody("image/png".toMediaType())))
        a.store.send(ch, "", listOf(fileId), null)
        val withFile = eventually { b.store.history(ch).value.messages.firstOrNull { it.files.isNotEmpty() } ?: run { b.store.openChannel(ch); null } }
        assertEquals("dot.png", withFile.files.first().actualFileName)
        val hist = a.api.history(ch)
        assertEquals(2, hist.imageDimensions[fileId]?.width)
        // 添付は、アップロードした順に並んで返る (fileIds の順ではない)。アプリはこれを当てにして、選んだ順に 1 つずつ送る (#324、D-174)。
        // サーバーが fileIds の順で返すようになったら、ここが落ちる。そのときは並行に戻せる
        val inOrder = List(4) { i -> a.api.uploadFile(ch, UploadFile("o$i.txt", "text/plain", "x$i".toRequestBody("text/plain".toMediaType()))) }
        val ordered = a.store.send(ch, "順番", inOrder.reversed(), null)
        assertEquals(inOrder, a.api.history(ch).history.first { it.id == ordered.id }.files.map { it.id })

        // 既読・新着
        a.store.markRead(ch)
        delay(800)
        val rt = a.api.readTimes().first { it.channelId == ch }
        assertEquals(a.store.history(ch).value.messages.first().createdAt.take(19), rt.readTime.take(19))

        // 検索・ユーザー一覧・ミュート・通知設定・セッション
        assertTrue(a.api.search("返信", ch, null, null, null, 1, "desc").any { it.content == "返信です" })
        // 結果の行に付ける印が、サーバーの当たり判定と食い違わない (D-184)。語を分けない・英字だけ大文字小文字を区別しない・全角と半角は別・記号はそのまま
        val texts = listOf("Meeting NOTES", "meeting and notes", "ＡＢＣ", "ａｂｃ", "abc", "ÉCOLE", "école", "カタカナ", "ｶﾀｶﾅ", "100%", "100 円", "a_b", "a\\b", "か\u3099")
        val sent = texts.map { a.api.send(ch, it, emptyList(), null).id }
        for (word in listOf("meeting notes", "notes", "ABC", "ＡＢＣ", "ａｂｃ", "école", "ÉCOLE", "カタカナ", "ｶﾀ", "0%", "a_", "\\", "が", "か")) {
            val byServer = a.api.search(word, ch, null, null, null, 1, "desc").map { it.id }.toSet()
            assertEquals("「$word」", texts.filterIndexed { i, _ -> sent[i] in byServer }, texts.filter { searchSnippet(it, listOf(word)).hits.isNotEmpty() })
        }
        // 語を並べた検索と、添付・URL の有無 (D-217)。サーバーには語を 1 つだけ送り、残りは応答を見てアプリで絞る
        val both = a.api.send(ch, "来週の土曜に箱根へ旅行。宿は駅前", emptyList(), null).id
        a.api.send(ch, "箱根はやめた", emptyList(), null)
        val link = a.api.send(ch, "箱根の地図はhttps://example.invalid/map です", emptyList(), null).id
        val file = a.api.uploadFile(ch, UploadFile("yado.txt", "text/plain", "x".toRequestBody("text/plain".toMediaType())))
        val attached = a.api.send(ch, "箱根 の宿の予約票", listOf(file), null).id
        suspend fun found(text: String, hasUrl: Boolean = false, hasFile: Boolean = false): List<String> {
            val q = SearchQuery(searchWords(text), ch, null, hasUrl, hasFile, asc = true)
            return generateSequence(1) { it + 1 }.map { p -> runBlocking { q.fetch(a.api, p, scan = p > 1) } }.takeWhile { it.isNotEmpty() }
                .flatten().filter { !q.filtersHere || q.matches(it) }.map { it.id }.toList()
        }
        for (text in listOf("箱根 宿", "宿\u3000箱根", " 箱根  宿\u3000")) assertEquals("「$text」", listOf(both, attached), found(text))
        assertEquals("後ろの空白は落とす", 4, found("箱根\u3000").size)
        assertEquals(sent.take(2), found("notes meeting"))
        assertEquals(listOf(attached), found("箱根", hasFile = true))
        assertEquals(setOf(withFile.id, ordered.id, attached), found("", hasFile = true).toSet())
        assertEquals(listOf(link), found("", hasUrl = true))
        // S-15: サーバーが直ったら、送る形に戻せる (SearchQuery の説明)。直ってもほかの確かめを止めないよう、失敗にはしない
        if (runCatching { a.api.search(null, ch, null, null, true, 1, "desc") }.isSuccess) println("S-15: サーバーの「添付あり」が直っている")
        assertTrue(a.api.userList(username = "bob$suffix").any { it.id == bId })
        a.store.setMuted(ch, true); assertTrue(a.api.mutedChannels().any { it.channelId == ch }); a.store.setMuted(ch, false)
        assertEquals("all", a.api.updateNotificationConfig(true, "all").mode)
        assertTrue(a.api.sessions().any { it.thisIsYou })

        // プロフィール更新が WS で他人に届く
        a.api.profileUpdate("Alice$suffix", "よろしく")
        eventually { b.store.users.value[aId]?.takeIf { it.name == "Alice$suffix" } }

        // ロール作成→付与が WS で届く
        admin.api.createRole("tester$suffix")
        val role = eventually { admin.api.roles().firstOrNull { it.name == "tester$suffix" } }
        admin.api.linkRole(aId, role.id)
        eventually { a.store.me.value?.roleLink?.firstOrNull { it.roleId == role.id } }

        // 退出が WS で反映される
        b.api.leaveChannel(ch)
        eventually { if (b.store.me.value!!.channelJoin.none { it.channelId == ch }) true else null }

        // 背面で切断 → その間の新着 → 前面復帰で再接続し、取りこぼしを取り直す
        b.api.joinChannel(ch)
        a.ws.stop()
        val missed = b.api.send(ch, "切断中のメッセージ", emptyList(), null)
        a.ws.start()
        eventually(15_000) { a.store.history(ch).value.messages.firstOrNull { it.id == missed.id } }

        // 起動高速化用スナップショット: 保存→読み込みで履歴と名前が復元される
        val snap = a.store.snapshot()!!
        val json = com.giracle.android.data.net.AppJson.encodeToString(com.giracle.android.data.Snapshot.serializer(), snap)
        val a2 = client("a2"); a2.prefs.token = a.prefs.token
        val restored = a2.store
        restored.restore(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.Snapshot.serializer(), json))
        val h = restored.history(ch).value
        assertTrue(h.loaded && h.fromCache && h.messages.isNotEmpty())
        assertTrue(restored.users.value.containsKey(aId) || restored.me.value?.id == aId)
        // 開くとサーバーから取り直し、fromCache が外れる
        restored.openChannel(ch)
        assertTrue(!restored.history(ch).value.fromCache)

        // 後片付け (通知は S-1 が直る前の backend ではチャンネル削除を 500 にしていたので先に消す。今は無くても消せる。docs/SERVER_CHANGES.md 参照)
        a.store.clearInbox(); b.store.clearInbox()
        admin.api.deleteChannel(ch)
        admin.api.deleteRole(role.id)
        Unit
    }

    /** 管理者によるパスワードのリセット (D-022): 新しいパスワードでログインでき、古いものは使えなくなる */
    /**
     * サーバーの不具合 S-1 (#24): 未読のメンションが残っているチャンネルを削除すると 500 になっていた。
     * backend `244dfe6` (2026-11-24) で直ったので、戻っていないことを確かめる (500 なら失敗)。
     */
    @Test fun deleteChannelWithUnreadMention() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("s1admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        val invite = "s1inv$suffix"
        admin.api.createInvite(invite, 1)
        val u = client("s1user")
        u.api.signUp("carol$suffix", "pass1234", invite)
        val uId = u.api.signIn("carol$suffix", "pass1234").userId
        val ch = admin.api.createChannel("s1-$suffix", "S-1 の確認").channelId
        runCatching { admin.api.joinChannel(ch) }
        u.api.joinChannel(ch)
        admin.api.send(ch, "未読のメンション @<$uId>", emptyList(), null)
        admin.api.deleteChannel(ch)
    }

    /** ホームの「すべて既読」: 未読のチャンネルを、それぞれの最新のメッセージまで既読にする */
    @Test fun markAllRead() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("ra-admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("ra$suffix", 1)
        val d = client("dave")
        d.api.signUp("dave$suffix", "pass1234", "ra$suffix")
        val dId = d.api.signIn("dave$suffix", "pass1234").userId
        val chs = listOf("ra1-$suffix", "ra2-$suffix").map { admin.api.createChannel(it, "すべて既読の確認").channelId }
        try {
            chs.forEach { runCatching { admin.api.joinChannel(it) }; d.api.joinChannel(it) }
            d.store.initialLoad(dId)
            eventually { if (d.ws.state.value == WsClient.State.Connected) true else null }
            val latest = chs.map { admin.api.send(it, "未読 $it", emptyList(), null) }
            // 新着は WebSocket で届く (開いていないので未読になる)
            eventually { if (chs.all { d.store.hasNew.value[it] == true }) true else null }
            assertEquals(0, d.store.markAllRead())
            assertTrue(chs.none { d.store.hasNew.value[it] == true })
            val rts = d.api.readTimes().associate { it.channelId to it.readTime }
            chs.zip(latest).forEach { (ch, m) -> assertEquals(m.createdAt.take(19), rts[ch]?.take(19)) }
            // サーバーから取り直しても未読が残っていない
            assertTrue(chs.none { d.api.hasNew()[it] == true })
        } finally {
            chs.forEach { runCatching { admin.api.deleteChannel(it) } }
        }
    }

    /**
     * ピン留め (backend #183、D-091): ピン/解除・一覧の順とカーソル・WebSocket での反映・履歴の isPinned・
     * 重複の 400 を成功として扱うこと・サーバーが対応していると判定できること
     */
    @Test fun pinMessages(): Unit = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("pin-admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("pin$suffix", 2)
        val a = client("pin-a"); val b = client("pin-b")
        a.api.signUp("pina$suffix", "pass1234", "pin$suffix")
        b.api.signUp("pinb$suffix", "pass1234", "pin$suffix")
        val aId = a.api.signIn("pina$suffix", "pass1234").userId
        val bId = b.api.signIn("pinb$suffix", "pass1234").userId
        val ch = admin.api.createChannel("pin-$suffix", "ピン留めの確認").channelId
        try {
            a.api.joinChannel(ch); b.api.joinChannel(ch)
            val m1 = a.api.send(ch, "一つ目", emptyList(), null)
            val m2 = a.api.send(ch, "二つ目", emptyList(), null)
            val m3 = a.api.send(ch, "三つ目", emptyList(), null)
            a.store.initialLoad(aId); b.store.initialLoad(bId)
            eventually { if (a.ws.state.value == WsClient.State.Connected && b.ws.state.value == WsClient.State.Connected) true else null }
            assertEquals(null, a.store.pinSupported.value)
            a.store.openChannel(ch); b.store.openChannel(ch)
            // 履歴に isPinned が付いているので、対応したサーバーと判定する
            assertEquals(true, a.store.pinSupported.value)
            assertTrue(a.store.history(ch).value.messages.filter { !it.isSystemMessage }.all { it.isPinned == false })

            // 開いたときの問い合わせ: まだピン留めが無い
            a.store.refreshHasPins(ch)
            assertEquals(false, a.store.hasPins.value[ch])

            // A がピン留めすると、手元はすぐに、B には WebSocket で反映される
            a.store.setPinned(m1, true)
            assertTrue(a.store.history(ch).value.messages.first { it.id == m1.id }.pinned)
            eventually { b.store.history(ch).value.messages.first { it.id == m1.id }.takeIf { it.pinned } }
            assertEquals(true, a.store.hasPins.value[ch])
            eventually { b.store.hasPins.value[ch]?.takeIf { it } }
            // 既にピン留めされていても失敗にしない (サーバーは 400 Already pinned)
            b.store.setPinned(m1.copy(isPinned = false), true)
            a.store.setPinned(m3, true)
            a.store.setPinned(m2, true)

            // 一覧はピン留めした順 (新しい順)。カーソルはそれ自身を含まない
            val all = a.api.pinned(ch)
            assertEquals(listOf(m2.id, m3.id, m1.id), all.map { it.message.id })
            assertTrue(all.all { it.message.pinned && it.pinnedBy == aId && it.pinnedAt.isNotEmpty() })
            assertEquals("二つ目", all.first().message.content)
            assertEquals(listOf(m1.id), a.api.pinned(ch, cursorMessageId = m3.id).map { it.message.id })
            assertEquals(listOf(m2.id), a.api.pinned(ch, fetchLength = 1).map { it.message.id })
            // 履歴をサーバーから取り直しても印が付いている
            assertTrue(b.api.history(ch).history.first { it.id == m3.id }.isPinned == true)

            // B が外すと、A に WebSocket で反映され、ピン留めの変化の知らせも流れる
            val ev = async { withTimeout(8000) { a.store.pinEvents.first { it.messageId == m1.id && !it.pinned } } }
            delay(100)
            b.store.setPinned(m1, false)
            ev.await()
            eventually { a.store.history(ch).value.messages.first { it.id == m1.id }.takeIf { !it.pinned } }
            // 既に外れていても失敗にしない (サーバーは 400 Message is not pinned)
            a.store.setPinned(m1, false)
            assertEquals(listOf(m2.id, m3.id), a.api.pinned(ch).map { it.message.id })
            // ピン留めされたメッセージを消すと一覧からも消える
            a.api.delete(m2.id)
            assertEquals(listOf(m3.id), eventually { a.api.pinned(ch).map { it.message.id }.takeIf { it.size == 1 } })
            // 最後の 1 件を外すと「ピン留めが無い」に戻る (アイコンが消える)
            a.store.setPinned(m3, false)
            eventually { a.store.hasPins.value[ch]?.takeIf { !it } }
            eventually { b.store.hasPins.value[ch]?.takeIf { !it } }
        } finally {
            runCatching { admin.api.deleteChannel(ch) }
        }
    }

    /** 絵文字 `:<code>` (Web 版 PR #254、D-095): 送った形のまま WebSocket で届き、通知などの素の文字では絵文字になる */
    /** 素の `@<id>` はサーバーでメンションとして数えられ、ゼロ幅空白を挟んだものは数えられない (D-123) */
    @Test fun rawMentionIsEscaped(): Unit = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("esc-admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("esc$suffix", 2)
        val a = client("esc-a"); val b = client("esc-b")
        a.api.signUp("esca$suffix", "pass1234", "esc$suffix")
        b.api.signUp("escb$suffix", "pass1234", "esc$suffix")
        val aId = a.api.signIn("esca$suffix", "pass1234").userId
        b.api.signIn("escb$suffix", "pass1234")
        val ch = admin.api.createChannel("esc-$suffix", "偽のメンションの確認").channelId
        try {
            a.api.joinChannel(ch); b.api.joinChannel(ch)
            // 対照: 素のまま送ると、a への通知 (受信箱) になる
            val raw = b.api.send(ch, "素 @<$aId>", emptyList(), null)
            eventually { a.api.inbox().firstOrNull { it.messageId == raw.id } }
            // 直して送ると、本文は変わらず見え、通知にならない
            val escaped = com.giracle.android.data.RawMentionEscape.escape("偽 @<$aId>", keepComplete = false)
            val sent = b.api.send(ch, escaped, emptyList(), null)
            assertEquals("偽 @\u200B<$aId>", a.api.history(ch).history.first { it.id == sent.id }.content)
            delay(1500)
            assertTrue(a.api.inbox().none { it.messageId == sent.id })
        } finally {
            runCatching { admin.api.deleteChannel(ch) }
        }
    }

    @Test fun inlineEmoji(): Unit = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("emo-admin")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("emo$suffix", 2)
        val a = client("emo-a"); val b = client("emo-b")
        a.api.signUp("emoa$suffix", "pass1234", "emo$suffix")
        b.api.signUp("emob$suffix", "pass1234", "emo$suffix")
        val aId = a.api.signIn("emoa$suffix", "pass1234").userId
        val bId = b.api.signIn("emob$suffix", "pass1234").userId
        val ch = admin.api.createChannel("emo-$suffix", "絵文字の確認").channelId
        java.io.File("src/main/assets/emoji.tsv").takeIf { it.exists() }?.bufferedReader()?.useLines { com.giracle.android.data.Emojis.install(it) { true } }
        try {
            a.api.joinChannel(ch); b.api.joinChannel(ch)
            a.store.initialLoad(aId); b.store.initialLoad(bId)
            eventually { if (a.ws.state.value == WsClient.State.Connected && b.ws.state.value == WsClient.State.Connected) true else null }
            a.store.openChannel(ch)
            val body = "絵文字 :<smile> :<+1> :<no_such_emoji_x>"
            b.store.send(ch, body, emptyList(), null)
            val got = eventually { a.store.history(ch).value.messages.firstOrNull { it.userId == bId && !it.isSystemMessage } }
            assertEquals(body, got.content)
            assertEquals(body, a.api.history(ch).history.first { it.id == got.id }.content)
            assertEquals("絵文字 😄 👍️ :<no_such_emoji_x>", a.store.plainText(got.content))
        } finally {
            runCatching { admin.api.deleteChannel(ch) }
        }
    }

    @Test fun adminResetsPassword() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("admin-reset")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("rst$suffix", 1)
        val c = client("carol")
        c.api.signUp("carol$suffix", "pass1234", "rst$suffix")
        val cId = c.api.signIn("carol$suffix", "pass1234").userId
        val pw = admin.api.resetPassword(cId)
        assertTrue(pw.length >= 8)
        val c2 = client("carol2")
        assertEquals(cId, c2.api.signIn("carol$suffix", pw).userId)
        val old = runCatching { client("carol3").api.signIn("carol$suffix", "pass1234") }
        assertTrue("古いパスワードでログインできてしまう", old.isFailure)
    }

    /** 管理者によるユーザーの削除 (#43): 削除済みになり、ログイン中のセッションも使えなくなる */
    @Test fun adminDeletesUser() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("admin-del")
        val adminId = admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123").userId
        admin.api.createInvite("del$suffix", 1)
        val d = client("dave")
        d.api.signUp("dave$suffix", "pass1234", "del$suffix")
        val dId = d.api.signIn("dave$suffix", "pass1234").userId
        admin.api.deleteUser(dId)
        assertTrue("削除済みにならない", admin.api.userInfo(dId).isDeleted)
        assertTrue("削除した人のセッションが使えてしまう", runCatching { d.api.verifyToken() }.isFailure)
        assertTrue("削除した人がログインできてしまう", runCatching { client("dave2").api.signIn("dave$suffix", "pass1234") }.isFailure)
        // 自分は消せない (サーバーが断る)
        assertTrue("自分を削除できてしまう", runCatching { admin.api.deleteUser(adminId) }.isFailure)
    }

    /**
     * 古いファイルの削除 (DELETE server/delete-old-files、D-074): 指定より前の添付が消え、使用量が減る。
     * 管理者でないと断られる。サーバー上の、それより前の添付はすべて消える (このテストより前に上げたものも)
     */
    @Test fun adminDeletesOldFiles() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("admin-files")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        val ch = admin.api.createChannel("files$suffix", "古いファイルの削除").channelId
        admin.api.joinChannel(ch)
        try {
            val bytes = "old file\n".repeat(512).toByteArray()
            val fileId = admin.api.uploadFile(ch, UploadFile("old.txt", "text/plain", bytes.toRequestBody("text/plain".toMediaType())))
            admin.api.send(ch, "添付つき", listOf(fileId), null)
            val sent = eventually { admin.api.history(ch).history.firstOrNull { m -> m.files.any { it.id == fileId } } }
            val before = admin.api.storageUsage()
            assertTrue("上げたファイルが使用量に入っていない", before >= bytes.size)
            // サーバーの記録は秒単位で切り捨てなので、上げた後の今を指定すれば必ず含まれる (同じ機械の時計)
            val cutoff = java.time.Instant.now().plusSeconds(1)

            // 管理者でない人は消せない
            admin.api.createInvite("fil$suffix", 1)
            val e = client("erin")
            e.api.signUp("erin$suffix", "pass1234", "fil$suffix")
            e.api.signIn("erin$suffix", "pass1234")
            assertTrue("管理者でない人が削除できてしまう", runCatching { e.api.deleteOldFiles(cutoff) }.isFailure)
            assertTrue(admin.api.history(ch).history.first { it.id == sent.id }.files.isNotEmpty())

            assertEquals(false, admin.api.deleteOldFiles(cutoff))
            val after = admin.api.storageUsage()
            assertTrue("使用量が減っていない ($before → $after)", after <= before - bytes.size)
            // メッセージは残り、添付だけが消える
            val m = admin.api.history(ch).history.first { it.id == sent.id }
            assertEquals("添付つき", m.content)
            assertTrue("添付が残っている", m.files.isEmpty())
        } finally {
            runCatching { admin.api.deleteChannel(ch) }
        }
    }

    /**
     * バナーの変更 (#152、D-126): 変えても URL は同じで、`immutable` のまま、知らせも来ない (ので古いまま残りうる)。
     * [AvatarFreshness] で確かめると、替わったと分かる。置いていない人は 404 で、替わったと扱わない
     */
    @Test fun bannerChangeIsDetected() = runBlocking {
        assumeTrue("GIRACLE_TEST_SERVER 未指定のためスキップ", server != null)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val admin = client("admin-banner")
        admin.api.signIn(System.getenv("GIRACLE_TEST_ADMIN_USER") ?: "admin", System.getenv("GIRACLE_TEST_ADMIN_PASS") ?: "password123")
        admin.api.createInvite("ban$suffix", 1)
        val g = client("grace")
        g.api.signUp("grace$suffix", "pass1234", "ban$suffix")
        val gId = g.api.signIn("grace$suffix", "pass1234").userId
        val url = g.api.bannerUrl(gId)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        // Coil のキャッシュの代わり
        val cache = object : AvatarFreshness.IconCache {
            val disk = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
            @Volatile var reads = 0
            override fun diskBytes(url: String): ByteArray? { reads++; return disk[url] }
            override fun inMemory(url: String) = false
            override fun evict(url: String) { disk.remove(url) }
        }
        val fresh = AvatarFreshness(g.http, scope, cache)
        fun get() = g.http.newCall(okhttp3.Request.Builder().url(url).build()).execute()

        // まだ置いていない: 404。替わったとは扱わない
        assertEquals(404, get().use { it.code })
        fresh.check(url)
        eventually { cache.reads.takeIf { it > 0 } }
        assertEquals(0, fresh.versionOf(url))

        // 1 枚目を置いて、表示した (手元に残った) ことにする
        g.api.changeBanner(UploadFile("a.png", "image/png", png(0xFF0000).toRequestBody("image/png".toMediaType())))
        val first = get().use { res ->
            assertTrue("immutable でなくなっている: ${res.header("cache-control")}", res.header("cache-control")?.contains("immutable") == true)
            res.body.bytes()
        }
        cache.disk[url] = first
        // 2 枚目に変えても URL は同じで、中身だけが変わる
        g.api.changeBanner(UploadFile("b.png", "image/png", png(0x0000FF).toRequestBody("image/png".toMediaType())))
        val second = get().use { it.body.bytes() }
        assertTrue("2 枚目に変えても中身が同じ", !first.contentEquals(second))
        fresh.check(url, force = true)
        eventually { fresh.versionOf(url).takeIf { it >= 1 } }
        assertTrue("古いバナーが手元に残っている", !cache.disk.containsKey(url))
    }

    /** 8x8 の単色の PNG */
    private fun png(rgb: Int): ByteArray {
        fun chunk(type: String, data: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val t = type.toByteArray()
            out.write(java.nio.ByteBuffer.allocate(4).putInt(data.size).array()); out.write(t); out.write(data)
            val crc = java.util.zip.CRC32().apply { update(t); update(data) }.value.toInt()
            out.write(java.nio.ByteBuffer.allocate(4).putInt(crc).array())
            return out.toByteArray()
        }
        val row = byteArrayOf(0) + ByteArray(8 * 3) { i -> (rgb shr (16 - 8 * (i % 3)) and 0xFF).toByte() }
        val raw = ByteArray(0).let { var r = it; repeat(8) { r += row }; r }
        val ihdr = java.nio.ByteBuffer.allocate(13).putInt(8).putInt(8).put(8).put(2).put(0).put(0).put(0).array()
        val deflater = java.util.zip.Deflater().apply { setInput(raw); finish() }
        val buf = ByteArray(1024); val idat = buf.copyOf(deflater.deflate(buf))
        return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + chunk("IHDR", ihdr) + chunk("IDAT", idat) + chunk("IEND", ByteArray(0))
    }

    @Suppress("unused") private fun dummy(m: Message) = m
}
