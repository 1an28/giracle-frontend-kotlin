package com.giracle.android.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import com.giracle.android.AppPhase
import com.giracle.android.GiracleApp
import com.giracle.android.data.ChatStore
import com.giracle.android.data.Emojis
import com.giracle.android.data.Outbox
import com.giracle.android.data.RawMentionEscape
import com.giracle.android.data.convertShortcodes
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.trimSendBody
import kotlinx.coroutines.launch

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
        graph.scope.launch {
            try {
                val store = graph.store
                // 送信待ちに入れるときのユーザー。返信した時点で読む (送信の失敗の後だと、ログアウトで消えていることがある、#74)
                val replyUser = store.me.value?.id ?: graph.prefs.userId ?: graph.prefs.kept?.userId
                if (intent.action == ACTION_REPLY && !reply.isNullOrEmpty()) {
                    // 返信した会話の通知は残す (#38)。この後に既読時刻が進んでも、既読による消去 (#49) の対象にしない
                    Notifier.keepAfterReply(channelId)
                    val body = convertReply(store, reply)
                    try {
                        // ログアウトした後に、残っていた通知から返信した。サーバーの URL はログイン画面で変わっているかもしれないので、送らない (D-186)
                        if (graph.phase.value == AppPhase.SignedOut) throw ApiException(401, "")
                        store.send(channelId, body, emptyList(), messageId)
                    } catch (e: Exception) {
                        // ログインの期限が切れていたら、書いた文を失わないよう送信待ちに入れる (D-186)
                        if (replyUser != null && graph.keepsReplyAfter(e)) {
                            graph.outbox.add(channelId, body, emptyList(), messageId, userId = replyUser)
                            Notifier.postError(context, "返信はまだ送れていません", tag, "ログインが切れています。書いた文は残してあるので、アプリを開いて入り直してください")
                            return@launch
                        }
                        if (!Outbox.isNetworkFailure(e)) throw e
                        // 電波が無いときは送信待ちに入れ、次につながったときに送る (#30)
                        graph.outbox.add(channelId, body, emptyList(), messageId, userId = replyUser)
                        Notifier.postError(context, "返信を送信待ちにしました", tag, "次にアプリがつながったときに送ります")
                        return@launch
                    }
                }
                if (messageId != null) {
                    store.readInbox(messageId)
                    // 既読の位置を、このメッセージまで進める (今より前には戻さない)
                    runCatching {
                        val t = graph.api.message(messageId).createdAt
                        if (store.advanceReadTime(channelId, t)) graph.api.updateReadTime(channelId, t)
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
