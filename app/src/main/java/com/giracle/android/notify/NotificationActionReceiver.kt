package com.giracle.android.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.RemoteInput
import com.giracle.android.AppGraph
import com.giracle.android.AppPhase
import com.giracle.android.GiracleApp
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Emojis
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.RawMentionEscape
import com.giracle.android.data.convertShortcodes
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.readable
import com.giracle.android.data.trimSendBody
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * 通知のボタン (返信・既読にする) を受ける (D-022)。アプリを開かずに、通知から直接操作できる。
 * 返信は、通知のメッセージへの返信 (replyingMessageId 付き) として送る。どちらも、そのメッセージを既読にする。
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val channelId = intent.getStringExtra(EXTRA_CHANNEL) ?: return
        if (intent.action == ACTION_DISMISSED) {
            Notifier.forgetChannel(context, channelId)
            return
        }
        val messageId = intent.getStringExtra(EXTRA_MESSAGE)
        val tag = intent.getStringExtra(EXTRA_TAG)
        val reply = replyText(intent)
        val graph = (context.applicationContext as GiracleApp).graph
        val pending = goAsync()
        // 全部の処理で 1 つの締め切り
        val deadline = SystemClock.elapsedRealtime() + limitMs
        graph.scope.launch {
            try {
                val store = graph.store
                if (intent.action == ACTION_REPLY && !reply.isNullOrEmpty()) {
                    // 返信した会話の通知は残す (#38)。この後に既読時刻が進んでも、既読による消去 (#49) の対象にしない
                    Notifier.keepAfterReply(channelId)
                    if (!reply(context, graph, channelId, reply, messageId, tag, deadline)) return@launch
                    if (messageId != null) withTimeoutOrNull(left(deadline)) { runCatching { markRead(graph, store, channelId, messageId) } }
                } else if (messageId != null) {
                    // 回線の失敗は投げて、下で知らせる。サーバーに断られたもの (もっと先まで読んでいるなど) は、既読として扱う
                    try {
                        withTimeoutOrNull(left(deadline)) { markRead(graph, store, channelId, messageId); true } ?: throw IOException("timeout")
                    } catch (e: ApiException) {
                        Log.w(TAG, "mark read refused", e)
                    }
                }
                // 返信したら、通知を消さずに会話へ自分の発言として足す (続けて返信できるように。#38)。
                // 「既読にする」と、元の通知が分からないときは消す (失敗したときは残して、アプリから操作できるようにする)
                val kept = intent.action == ACTION_REPLY && !reply.isNullOrEmpty() && Notifier.appendOwnReply(context, channelId, reply)
                if (!kept) Notifier.cancelChannel(context, channelId)
            } catch (e: Exception) {
                Log.w(TAG, "notification action failed", e)
                Notifier.postError(context, if (intent.action == ACTION_REPLY) "返信を送れませんでした" else "既読にできませんでした", tag)
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * 返信を送る (D-202)。送る前に送信待ちの箱へ書き、送れたら消す (送る途中でプロセスが止まっても、文を失わない)。
     * 回線の失敗なら少し待ってやり直し、[deadline] までに送れなければ、箱に残して知らせる ([OutboxJob] か次の接続で送る)。
     * @return 送れたら true。false なら、もう知らせてある
     */
    private suspend fun reply(context: Context, graph: AppGraph, channelId: String, text: String, messageId: String?, tag: String?, deadline: Long): Boolean {
        // 返信した時点のユーザー (送信の失敗の後だと、ログアウトで消えていることがある、#74)
        val user = graph.store.me.value?.id ?: graph.prefs.userId ?: graph.prefs.kept?.userId ?: throw ApiException(401, "")
        val outbox = graph.outbox
        val body = convertReply(graph.store, text)
        val item = outbox.add(channelId, body, emptyList(), messageId, userId = user)
        // 時間切れでも送るのは止めない (止めると、届いたか分からなくなる)。後から送れたら、知らせは消える
        val sending = graph.scope.async { sendReply(graph, item) }
        val state = withTimeoutOrNull(left(deadline)) { sending.await() } ?: ReplyState.Waiting
        when (state) {
            ReplyState.Sent -> return true
            ReplyState.Waiting -> Notifier.postWaiting(context, item.localId, tag, "返信を送信待ちにしました", "つながったら自動で送ります。送れたら、この知らせは消えます") { outbox.items.value }
            ReplyState.LoginEnded -> Notifier.postWaiting(context, item.localId, tag, "返信はまだ送れていません", "ログインが切れています。書いた文は残してあるので、アプリを開いて入り直してください") { outbox.items.value }
            ReplyState.Rejected -> Notifier.postError(context, "返信を送れませんでした", tag, Notifier.REJECTED_DETAIL)
            ReplyState.Dropped -> Notifier.postError(context, "返信を送れませんでした", tag)
        }
        return false
    }

    private enum class ReplyState { Sent, Waiting, LoginEnded, Rejected, Dropped }

    private suspend fun sendReply(graph: AppGraph, item: OutboxItem): ReplyState {
        val outbox = graph.outbox
        try {
            // ログアウトした後に、残っていた通知から返信した。サーバーの URL はログイン画面で変わっているかもしれないので、送らない (D-186)
            if (graph.phase.value == AppPhase.SignedOut) throw ApiException(401, "")
            outbox.sendFirst(item, graph.outboxSender)
        } catch (e: ApiException) {
            Log.w(TAG, "reply refused", e)
            // ログインの期限が切れていたら、書いた文を失わないよう残す (D-186)
            if (graph.keepsReplyAfter(e)) return ReplyState.LoginEnded
            if (e.isUnauthorized) { outbox.remove(item.localId); return ReplyState.Dropped }
            outbox.reject(item.localId, e.readable())
            return ReplyState.Rejected
        } catch (e: IOException) {
            Log.w(TAG, "reply failed", e)
            for (wait in retryWaitsMs) {
                delay(wait)
                // 前の 1 回が届いていたかもしれないので、履歴で確かめてから送る
                graph.flushOutboxItem(item.localId)
                if (outbox.items.value.none { it.localId == item.localId && it.error == null }) break
            }
        }
        val left = outbox.items.value.firstOrNull { it.localId == item.localId }
        return when {
            left == null -> ReplyState.Sent
            left.error != null -> ReplyState.Rejected
            outbox.refusedLogin -> ReplyState.LoginEnded
            else -> ReplyState.Waiting
        }
    }

    /** 既読の位置を、このメッセージまで進める (今より前には戻さない) */
    private suspend fun markRead(graph: AppGraph, store: ChatStore, channelId: String, messageId: String) {
        store.readInbox(messageId)
        val t = retrying { graph.api.message(messageId).createdAt }
        // 届かなくても、覚えておいて後で送り直す (D-197)。そのままプロセスが終わると忘れるので、届いていなければ知らせる
        if (store.advanceReadTime(channelId, t)) retrying { if (!store.pushReadTimeNow(channelId, t)) throw IOException("read time not sent") }
    }

    /** 回線の失敗なら、間をおいてやり直す (2 度しても害の無い問い合わせだけに使う) */
    private suspend fun <T> retrying(ask: suspend () -> T): T {
        for (wait in retryWaitsMs) {
            try { return ask() } catch (e: IOException) { if (!Outbox.isNetworkFailure(e)) throw e }
            delay(wait)
        }
        return ask()
    }

    /**
     * 返信の `:code:` も、入力欄から送るときと同じく `:<code>` にする (#231、D-118)。
     * 通知から起きた直後は標準絵文字の表を読んでいる途中のことがあるので、少しだけ待つ。
     * カスタム絵文字は、読み込み済みの一覧にあるものだけ (起きた直後で一覧が無ければ変えない)
     */
    private suspend fun convertReply(store: ChatStore, text: String): String {
        if (!text.contains(':')) return text
        kotlinx.coroutines.withTimeoutOrNull(2_000) { Emojis.await() }
        val customs = Emojis.customIndex(store.customEmoji.value.map { it.code })
        return convertShortcodes(text) { Emojis.resolve(it, customs) != null }
    }

    companion object {
        private const val TAG = "GiracleNotifAction"
        /** Android は名前を引けなかった結果を 2 秒覚えるので、それより長くあける (D-200) */
        internal var retryWaitsMs = listOf(2_200L, 2_200L)
        /** 押してから全部の処理を終えるまで。10 秒を超えると OS に止められうる */
        internal var limitMs = 8_000L
        private fun left(deadline: Long) = deadline - SystemClock.elapsedRealtime()
        const val ACTION_REPLY = "com.giracle.android.action.REPLY"
        const val ACTION_MARK_READ = "com.giracle.android.action.MARK_READ"
        const val ACTION_DISMISSED = "com.giracle.android.action.DISMISSED"
        const val KEY_REPLY = "reply"
        const val EXTRA_CHANNEL = "channelId"
        const val EXTRA_MESSAGE = "messageId"
        const val EXTRA_TAG = "tag"

        /**
         * 通知の返信欄に打たれた本文。入力欄から送るときと同じく前後の空行・末尾の空白を削る (D-125。空なら空文字で、送らない)。
         * 返信欄には候補が無く、打った文字はすべて素の文字なので、`@<id>` の形に閉じていても偽のメンションにならないよう直す (D-123)
         */
        internal fun replyText(intent: Intent): String? =
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()
                ?.let { RawMentionEscape.escape(trimSendBody(it), keepComplete = false) }
    }
}
