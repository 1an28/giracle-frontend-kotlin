package com.giracle.android.ui.channel

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.giracle.android.data.Outbox
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.WsClient
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * チャンネルの下書きの返信先 (D-187)。画面より長く生き、端末にも保存する。[Drafts.replyOf] から得る。
 * 圏外で開いても帯を出せるよう、ID だけでなく発言ごと持つ。画面のスレッドで使う
 */
@Stable
class ReplyDraft internal constructor(private val ctx: Context, private val channelId: String) {
    var target by mutableStateOf<Message?>(null)
        private set

    init {
        val saved = prefs(ctx).getString(channelId, null)
        // アプリが終わった後は、本文があるときだけ戻す。帯だけが残っていると、後で別のことを打って返信にしかねない
        if (saved != null && Drafts.get(ctx, channelId).isNotBlank()) target = runCatching { AppJson.decodeFromString(Message.serializer(), saved) }.getOrNull()
        if (saved != null && target == null) prefs(ctx).edit().remove(channelId).apply()
    }

    /** 返信先を選ぶ。null で外す */
    fun set(m: Message?) {
        if (target == m) return
        target = m
        persist()
    }

    /** 送信を始めた。本文と同じく、端末からはまだ消さない ([Drafts.startSend]) */
    internal fun startSend() { target = null }

    internal fun persist() {
        // ログアウトで捨てた後に、前の人の返信先を書き戻さない (#74)
        if (!Drafts.isCurrent(channelId, this)) return
        val m = target
        prefs(ctx).edit().apply {
            if (m == null) remove(channelId)
            else putString(channelId, AppJson.encodeToString(Message.serializer(), m.copy(urlPreviews = emptyList(), reactionSummary = emptyList())))
        }.apply()
    }

    companion object {
        internal fun prefs(ctx: Context) = ctx.getSharedPreferences("draft_replies", Context.MODE_PRIVATE)
    }
}

/**
 * 返信先が消されていたら外して知らせ、編集されていたら帯の文を合わせる。消された発言への返信は、サーバーが断る。
 * 手元の履歴に無ければ 1 件取って確かめ、つながらなければ、つながってからもう一度確かめる
 */
@Composable
internal fun KeepReplyFresh(channelId: String, reply: ReplyDraft) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val id = reply.target?.id
    LaunchedEffect(store, reply, id) {
        if (id == null) return@LaunchedEffect
        fun lost() {
            if (reply.target?.id != id) return
            reply.set(null)
            ctx.toast("返信先のメッセージが見つからないため、返信ではなくなりました")
        }
        fun update(m: Message) { if (reply.target?.let { it.id == id && it.content != m.content } == true) reply.set(m) }
        launch {
            store.history(channelId).collect { h ->
                if (store.isDeleted(id)) lost()
                else if (!h.fromCache) h.messages.firstOrNull { it.id == id }?.let(::update)
            }
        }
        val h = store.history(channelId).first { it.loaded && !it.fromCache }
        if (h.messages.any { it.id == id }) return@LaunchedEffect
        while (true) {
            try {
                update(graph.api.message(id))
                return@LaunchedEffect
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if ((e as? ApiException)?.code == 404) return@LaunchedEffect lost()
                if (!Outbox.isNetworkFailure(e)) return@LaunchedEffect // 確かめられないだけなので、残す
            }
            graph.ws.state.first { it != WsClient.State.Connected }
            graph.ws.state.first { it == WsClient.State.Connected }
        }
    }
}
