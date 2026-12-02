package com.giracle.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.Snapshot
import com.giracle.android.data.model.InboxItem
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ホームの行の、自分宛て (受信箱) の数 (D-107)。受信箱の項目を `message.channelId` で数えるだけで、問い合わせは足さない。
 * 数の変わったチャンネルだけが流れる (数の変わらないチャンネルの行は組み直されない)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChatStoreMentionCountTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() { scope.cancel() }

    private fun item(id: Int, ch: String, type: String = "mention") = InboxItem(
        type = type, messageId = "$id",
        message = Message(id = "$id", channelId = ch, userId = "u2", content = "m$id", createdAt = "2026-11-14T00:00:%02d.000Z".format(id)),
    )

    /** 通信しないストア (数えるだけなので、サーバーは要らない) */
    private fun store(items: List<InboxItem> = emptyList()): ChatStore {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val http = buildOkHttp(Prefs(ctx, "test-mention-count"), null)
        val ep = Endpoint.parse("http://127.0.0.1:9/")!!
        return ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, Prefs(ctx, "test-mention-count"), scope)
            .apply { restore(Snapshot(userId = "u1", me = User(id = "u1", name = "me"), inbox = items)) }
    }

    private suspend fun ChatStore.ws(signal: String, data: kotlinx.serialization.json.JsonElement) = handle(WsFrame(signal, data))
    private suspend fun ChatStore.wsAdded(i: InboxItem) = ws("inbox::Added", buildJsonObject {
        put("type", i.type)
        put("message", AppJson.encodeToJsonElement(Message.serializer(), i.message))
    })

    /** チャンネルごとに数える。メンションも返信も数え、受信箱に無いチャンネルは 0 */
    @Test fun countsByChannel() {
        val s = store(listOf(item(1, "a"), item(2, "a", "reply"), item(3, "b")))
        assertEquals(2, s.mentionCountNow("a"))
        assertEquals(1, s.mentionCountNow("b"))
        assertEquals(0, s.mentionCountNow("c"))
        // 「通知」の行の合計と一致する
        assertEquals(s.inbox.value.size, listOf("a", "b", "c").sumOf { s.mentionCountNow(it) })
    }

    /** ミュート中のチャンネルでも数える (Slack と同じ。D-107)。ミュートで数が変わらない */
    @Test fun mutedChannelStillCounts() {
        val s = store(listOf(item(1, "a")))
        s.mutedChannels.value = setOf("a")
        assertEquals(1, s.mentionCountNow("a"))
    }

    /** 受信箱の変化 (増える・既読・全部消す) に追従する。ほかのチャンネルの変化では、流れない */
    @Test fun followsInboxAndEmitsOnlyOnChange() = runBlocking {
        val s = store(listOf(item(1, "a")))
        val seenA = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val seenB = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val ja = scope.launch { s.mentionCount("a").collect { seenA.add(it) } }
        val jb = scope.launch { s.mentionCount("b").collect { seenB.add(it) } }
        awaitUntil { seenA == listOf(1) && seenB == listOf(0) }

        s.wsAdded(item(2, "b"))
        awaitUntil { seenB == listOf(0, 1) }
        s.wsAdded(item(3, "a"))
        awaitUntil { seenA == listOf(1, 2) }
        // 同じ発言の知らせが重ねて届いても、数えなおして増やさない
        s.wsAdded(item(3, "a"))
        // 受信箱の項目を 1 つ消す
        s.ws("inbox::Deleted", buildJsonObject { put("messageId", "1") })
        awaitUntil { seenA == listOf(1, 2, 1) }
        // a の増減で、b には何も流れていない
        assertEquals(listOf(0, 1), seenB.toList())
        s.ws("inbox::Clear", buildJsonObject { })
        awaitUntil { seenA == listOf(1, 2, 1, 0) && seenB == listOf(0, 1, 0) }
        ja.cancel(); jb.cancel()
    }

    private fun awaitUntil(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "待っても揃わない" }
            Thread.sleep(10)
        }
    }
}
