package com.giracle.android.ui.channel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.giracle.android.data.model.PinnedMessage
import com.giracle.android.ui.common.AppIcons
import com.giracle.android.ui.common.Avatar
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.common.exposeTestTags
import com.giracle.android.ui.common.friendlyTime
import com.giracle.android.ui.common.rememberUser
import com.giracle.android.ui.common.toast
import com.giracle.android.ui.common.userMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** 1 回に取る件数 (サーバーの上限も 30) */
private const val PAGE = 30

/**
 * チャンネルのピン留め一覧 (backend #183、D-091)。ピン留めした順 (新しい順) に 30 件ずつ出す。
 * 押すと [onJump] でその位置へ跳ぶ。開いている間にピン留めが変わったら (WebSocket・自分の操作)、
 * 外れたものは消し、増えたときは最初から取り直す (増えたものは先頭に入るため)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PinsSheet(channelId: String, onJump: (String) -> Unit, onDismiss: () -> Unit) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val scope = rememberCoroutineScope()
    val items = remember { mutableStateListOf<PinnedMessage>() }
    var loading by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var end by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun load(reset: Boolean) {
        // 続きを読むのは、何も読んでいないときだけ。取り直し (reset) は読んでいる途中のものを止めてやり直す
        if (!reset && job?.isActive == true) return
        job?.cancel()
        val cursor = if (reset) null else items.lastOrNull()?.message?.id
        // 取り直しで前の job を止めても、その finally は後から走る。進み具合の表示を戻すのは今の job だけにするため、
        // 自分を job に入れてから始める (LAZY)
        val self = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            loading = true; error = null
            try {
                val got = graph.api.pinned(channelId, cursor, PAGE)
                if (reset) items.clear()
                val ids = items.mapTo(HashSet()) { it.message.id }
                items.addAll(got.filter { it.message.id !in ids })
                end = got.size < PAGE
                loaded = true
                got.forEach { store.ensureUser(it.message.userId); store.ensureUser(it.pinnedBy) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            } finally {
                if (job === coroutineContext[Job]) loading = false
            }
        }
        job = self
        self.start()
    }

    // 一覧から外す (Web 版 PR #253 と同じ。D-095)。外れたら pinEvents で一覧から消える
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun unpin(p: PinnedMessage) {
        scope.launch {
            runCatching { store.setPinned(p.message, false) }
                .onSuccess { ctx.toast("ピン留めを外しました") }
                .onFailure { ctx.toast("ピン留めを外せませんでした: ${it.userMessage()}") }
        }
    }

    LaunchedEffect(channelId) { load(true) }
    LaunchedEffect(channelId) {
        store.pinEvents.collect { ev ->
            if (ev.channelId != channelId) return@collect
            if (!ev.pinned) items.removeAll { it.message.id == ev.messageId }
            else if (items.none { it.message.id == ev.messageId }) load(true)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.exposeTestTags().testTag(TestTags.PINS_SHEET)) {
            Text("ピン留め", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.fillMaxWidth()) {
                items(items, key = { it.message.id }) { p ->
                    PinnedRow(p, onClick = { onJump(p.message.id) }, onUnpin = { unpin(p) })
                    HorizontalDivider()
                }
                item(key = "footer") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        when {
                            loading -> CircularProgressIndicator(Modifier.size(24.dp))
                            error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(error!!, color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { load(!loaded) }) { Text("再試行") }
                            }
                            loaded && items.isEmpty() -> Text(
                                "ピン留めされたメッセージはありません。メッセージを長押しすると、ピン留めできます。",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                            )
                            loaded && !end -> TextButton(onClick = { load(false) }, modifier = Modifier.fillMaxWidth()) { Text("さらに読み込む") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PinnedRow(p: PinnedMessage, onClick: () -> Unit, onUnpin: () -> Unit) {
    val store = LocalStore.current
    val m = p.message
    val u = rememberUser(m.userId)
    val by = rememberUser(p.pinnedBy)
    Row(
        Modifier.fillMaxWidth().testTag(TestTags.pinnedItem(m.id)).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top,
    ) {
        Avatar(m.userId, 32.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(u?.name ?: "…", fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text(friendlyTime(m.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m.content.isNotEmpty()) Text(store.plainText(m.content), maxLines = 4, overflow = TextOverflow.Ellipsis)
            if (m.files.isNotEmpty()) Text("添付 ${m.files.size} 件", style = MaterialTheme.typography.labelSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Icon(AppIcons.Pin, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "${by?.name ?: "…"} さん ・ ${friendlyTime(p.pinnedAt)}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onUnpin, modifier = Modifier.testTag(TestTags.unpinItem(m.id))) {
            Icon(Icons.Default.Close, "ピン留めを外す", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
