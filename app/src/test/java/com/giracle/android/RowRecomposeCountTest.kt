package com.giracle.android

import android.content.Context
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Prefs
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.Endpoint
import com.giracle.android.data.net.GiracleApi
import com.giracle.android.data.net.WsClient
import com.giracle.android.data.net.buildOkHttp
import com.giracle.android.ui.channel.MessageCallbacks
import com.giracle.android.ui.channel.MessageItem
import com.giracle.android.ui.channel.sameSender
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.sameDay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * メッセージ一覧に 1 行増えたとき、見えている行のうちいくつが組み立て直されるかを数える (D-142)。
 * 一覧の組み立ては ChannelScreen の `itemsIndexed` の中身と同じ形にしてある (ChannelScreen そのものはサーバーが要るので使わない)。
 * 数え方: Compose の `CompositionObserver` で、組み立てに入った範囲 (RecomposeScope) ごとに呼び出し元の関数名を取る。
 * `MessageItem` は中身を飛ばす (skip) ときも範囲には入るので、中身を組み立てたかは、中の `SwipeToReply` に入ったかで見る
 */
@OptIn(ExperimentalComposeRuntimeApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class RowRecomposeCountTest {
    @get:Rule val rule = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() { scope.cancel() }

    private val counts = HashMap<String, Int>()
    @Volatile private var counting = false
    /** いま組み立てている行。MessageItem の中身は呼んだその場で組み立てられるので、呼ぶ直前に入れておけば分かる */
    private var currentId = ""
    /** 中身を組み立てた行の id */
    private val bodies = HashSet<String>()
    /** 一覧の 1 行ぶんの式 (itemsIndexed に渡す中身) が走った回数 */
    private var itemRuns = 0

    /** 範囲に入ったときの呼び出し元 (Compose の runtime の外で最初の関数) の名前 */
    private fun caller(): String {
        val st = Throwable().stackTrace
        val f = st.firstOrNull {
            !it.className.startsWith("androidx.compose.runtime") && !it.className.startsWith(RowRecomposeCountTest::class.java.name)
        } ?: return "?"
        return f.className.substringAfterLast('.') + "." + f.methodName
    }

    private val observer = object : CompositionObserver {
        override fun onBeginComposition(composition: ObservableComposition) {}
        override fun onScopeEnter(scope: RecomposeScope) {
            if (!counting) return
            var c = caller()
            if (c.endsWith("SwipeToReply") || c.endsWith("SystemMessage")) bodies += currentId
            counts[c] = (counts[c] ?: 0) + 1
        }
        override fun onReadInScope(scope: RecomposeScope, value: Any) {}
        override fun onScopeExit(scope: RecomposeScope) {}
        override fun onEndComposition(composition: ObservableComposition) {}
        override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) {}
        override fun onScopeDisposed(scope: RecomposeScope) {}
    }

    private fun msg(i: Int, user: String) = Message(
        id = "m$i", channelId = "c", userId = user, content = "本文 $i",
        createdAt = Instant.parse("2026-12-18T00:00:00Z").plusSeconds(i * 400L).toString(),
    )

    @Test fun countRowsRecomposedWhenOneMessageIsAdded() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx, "test-row-recompose")
        val ep = Endpoint.parse("http://127.0.0.1:9/")!!
        val http = buildOkHttp(prefs, null)
        val st = ChatStore(GiracleApi(http, ep), WsClient(http, scope) { ep }, prefs, scope)
        val cb = MessageCallbacks(
            onLongPress = {}, onUserClick = {}, onChannelClick = {}, onMessageLink = { _, _ -> },
            onToggleReaction = { _, _ -> }, onReactionLongPress = { _, _ -> }, onImageClick = {}, onFileOpen = {}, onFileDownload = {}, onExpand = { _, _, _ -> },
            onSwipeReply = {},
        )
        // 新しいものが先頭 (ChannelScreen の history.messages と同じ並び)。2 人が交互に送る
        var messages by mutableStateOf((60 downTo 1).map { msg(it, if (it % 3 == 0) "a" else "b") })
        var registered = false
        rule.setContent {
            if (!registered) {
                registered = true
                // 一覧の行は子の組み立て (subcomposition)。親に付けた観測が子にも及ぶ (行の中の関数が数えられたことで確かめた)
                (currentComposer.composition as Composition).setObserver(observer)
            }
            CompositionLocalProvider(LocalStore provides st, LocalGraph provides ApplicationProvider.getApplicationContext<GiracleApp>().graph) {
                MaterialTheme {
                    val listState = rememberLazyListState()
                    LazyColumn(state = listState, reverseLayout = true, modifier = Modifier) {
                        val list = messages
                        itemsIndexed(list, key = { _, m -> m.id }, contentType = { _, m -> if (m.isSystemMessage) "sys" else "msg" }) { i, m ->
                            val older = list.getOrNull(i + 1)
                            currentId = m.id
                            if (counting) itemRuns++
                            MessageItem(
                                m = m,
                                showHeader = !sameSender(m, older) || m.replyingMessageId != null,
                                showDate = older == null || !sameDay(m.createdAt, older.createdAt),
                                newLineBelow = false,
                                highlighted = false,
                                gap = 1,
                                cb = cb,
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        counting = true
        rule.runOnIdle { messages = listOf(msg(61, "a")) + messages }
        rule.waitForIdle()
        counting = false
        val sorted = counts.entries.sortedByDescending { it.value }
        println("ROW_RECOMPOSE added=1 itemRuns=$itemRuns bodies=$bodies scopes=${counts.values.sum()}")
        sorted.take(40).forEach { println("ROW_RECOMPOSE ${it.value} ${it.key}") }
        // 見えている行の式は走り直す (番号 i がずれるため) が、行の中身を組み立てるのは増えた行だけ
        assertTrue("見えている行の式が走り直していない: $itemRuns", itemRuns > 1)
        assertEquals(setOf("m61"), bodies)
    }
}
