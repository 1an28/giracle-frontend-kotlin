package com.giracle.android.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.ui.channel.Drafts
import com.giracle.android.ui.channel.filesOnly
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** ホームの行の 2 段目に、最後の発言の代わりに出すもの (D-211)。[stopped] は、止まっていて自動では届かない発言 */
@Immutable
internal data class RowNote(val label: String, val text: String, val stopped: Boolean) {
    fun styled(labelColor: Color): AnnotatedString = buildAnnotatedString {
        withStyle(SpanStyle(color = labelColor, fontWeight = FontWeight.Medium)) { append("$label: ") }
        append(text)
    }
}

private fun draftNote(line: String) = RowNote("下書き", line, stopped = false)

/** [channelId] の下書き。行ごとに購読し、その行の文が変わったときだけ流れる */
@Composable
internal fun rememberDraftNote(channelId: String): State<RowNote?> {
    val store = LocalStore.current
    val flow = remember(store, channelId) { store.lineOf(Drafts.marks.map { it[channelId] }).map { it?.let(::draftNote) } }
    return flow.collectAsStateWithLifecycle(remember(store, channelId) { Drafts.marks.value[channelId]?.let { draftNote(store.lineNow(it)) } })
}

/** [channelId] の、止まっている発言 (いくつもあれば、いちばん新しいもの)。電波待ちのものは、つながれば届くので出さない */
@Composable
internal fun rememberStoppedNote(channelId: String): State<RowNote?> {
    val store = LocalStore.current
    val outbox = LocalGraph.current.outbox
    val flow = remember(store, outbox, channelId) { stoppedNote(outbox, store, channelId) }
    return flow.collectAsStateWithLifecycle(
        remember(store, outbox, channelId) {
            stoppedIn(outbox.items.value, channelId, store.me.value?.id)?.let { RowNote(it.stoppedLabel, store.lineNow(it.shownText()), stopped = true) }
        },
    )
}

private fun stoppedNote(outbox: Outbox, store: ChatStore, channelId: String): Flow<RowNote?> {
    val item = combine(outbox.items, store.me) { l, me -> stoppedIn(l, channelId, me?.id) }.distinctUntilChanged()
    return combine(item.map { it?.stoppedLabel }, store.lineOf(item.map { it?.shownText() })) { label, line ->
        // 2 つは別々に届くので、片方だけ変わった間は、もう片方が前のもののことがある。すぐ揃う
        if (label == null || line == null) null else RowNote(label, line, stopped = true)
    }.distinctUntilChanged()
}

internal fun stoppedIn(items: List<OutboxItem>, channelId: String, myId: String?): OutboxItem? =
    items.lastOrNull { it.channelId == channelId && it.error != null && it.isOf(myId) }

/** 打ったままの本文 (送るために直した文ではなく) */
private fun OutboxItem.shownText(): String = (draft ?: text).ifBlank { filesOnly(fileIds.size + uploading) }
