package com.giracle.android.notify

import android.os.Build
import android.util.Log
import com.giracle.android.GiracleApp
import com.giracle.android.data.ChatStore
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.model.PushPayload
import com.giracle.android.data.net.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * UnifiedPush でプッシュ通知を受け取るサービス。
 *
 * Giracle のサーバーは Web Push (VAPID + RFC 8291 暗号化) で通知を送る。UnifiedPush の宛先は
 * Web Push と同じ形式なので、この端末を platform="web" の端末として登録すれば、
 * サーバー側のコードを変えずに Android へ通知が届く。
 * 端末には配信アプリ (例: ntfy) が必要。暗号の解読はライブラリが行う。
 */
class PushServiceImpl : PushService() {
    private val graph get() = (application as GiracleApp).graph

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        Log.i(TAG, "new endpoint: ${endpoint.url.substringBefore("/fcm/send/").take(60)}")
        val g = graph
        // 登録を頼んでいる間に、無効にした・ログアウトしたなら、遅れて届いた宛先は使わずに解く (D-077)
        if (g.prefs.pushOptOut || g.prefs.userId == null) {
            Log.i(TAG, "endpoint after opt-out or sign-out: unregister")
            g.pushRetry.reset()
            g.scope.launch(Dispatchers.IO) { runCatching { UnifiedPush.unregister(applicationContext) } }
            return
        }
        val keys = endpoint.pubKeySet ?: run {
            Log.w(TAG, "endpoint without keys")
            g.pushRetry.serverFailed()
            return
        }
        g.scope.launch {
            runCatching {
                g.prefs.pushEndpoint?.takeIf { it != endpoint.url }?.let { old -> g.api.deviceUnregister(old) }
                g.api.deviceRegister(endpoint.url, keys.pubKey, keys.auth, "Android ${Build.MODEL} (Giracle Native)")
                g.prefs.pushEndpoint = endpoint.url
            }.onSuccess {
                // 宛先を保存してから状態を戻す (先に戻すと、サーバーへの登録の間「無効」と出る)
                g.pushRetry.succeeded()
            }.onFailure {
                Log.w(TAG, "register failed", it)
                if (it is kotlinx.coroutines.CancellationException) throw it
                g.pushRetry.serverFailed()
            }
        }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        Log.i(TAG, "message: decrypted=${message.decrypted} bytes=${message.content.size}")
        if (!message.decrypted) return
        val p = runCatching { AppJson.decodeFromString(PushPayload.serializer(), message.content.decodeToString()) }
            .onFailure { Log.w(TAG, "payload decode failed", it) }.getOrNull() ?: return
        // 前面にいてリアルタイム接続があるなら、画面内の通知で足りる
        if (graph.store.appInForeground && graph.ws.state.value == com.giracle.android.data.net.WsClient.State.Connected) {
            Log.i(TAG, "skip: in foreground")
            return
        }
        Log.i(TAG, "post notification (canPost=${Notifier.canPost(this)})")
        // 題は「<名前> さんからのメンション」の形 (giracle-backend の SendMessageNotifications.ts)。名前を取り出して会話の形にする
        val sender = SENDER.find(p.title)?.groupValues?.get(1)
        val g = graph
        val ctx = applicationContext
        g.scope.launch {
            // プッシュの中身には送信者の ID と送信時刻が無い (S-7) ので、メッセージを取って調べる。
            // あわせて、ほかの端末で既に読んだかを既読時刻で調べる (#192)。
            // 間に合わなければ分かった分だけで出す (通知を遅らせすぎない。#26)
            val chId = p.data?.channelId
            val r = PushLookup.resolve(
                g.api, chId, p.data?.messageId,
                knownChannelName = chId?.let { id -> g.store.channels.value.firstOrNull { it.id == id }?.name },
                localReadTime = chId?.let { g.store.readTimes.value[it] },
                timeoutMs = LOOKUP_TIMEOUT_MS,
            )
            // 遅れて届いたプッシュで、もう読んだメッセージなら出さない (#192、D-101)。分からないときは出す
            if (r.alreadyRead) {
                Log.i(TAG, "skip: already read")
                return@launch
            }
            val msg = r.message
            val senderId = msg?.userId
            val chName = r.channelName
            // 添付だけの発言は、プッシュの本文が空。取れたメッセージの添付から文を作る (D-170)
            val body = if (p.body.isNotBlank()) g.store.plainText(p.body) else msg?.let(g.store::summaryOf) ?: ChatStore.NO_BODY
            Notifier.post(
                ctx,
                InAppNotice(p.title, body, chId, p.data?.messageId, sender = sender, senderId = senderId, channelName = chName, createdAt = msg?.createdAt, forMe = p.data?.forMe ?: true, photo = msg?.let(ChatStore::photoOf)),
                tag = p.data?.messageId ?: p.tag,
            )
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "registration failed: $reason")
        // 一時的な失敗なら、間をおいてやり直す (#93、D-077)
        val retry = graph.pushRetry
        retry.failed(reason)
        Log.i(TAG, "retry state: ${retry.state.value}")
    }

    override fun onUnregistered(instance: String) {
        val g = graph
        val ep = g.prefs.pushEndpoint ?: return
        g.scope.launch {
            runCatching { g.api.deviceUnregister(ep) }
            g.prefs.pushEndpoint = null
        }
    }

    private companion object {
        const val TAG = "GiraclePush"
        val SENDER = Regex("^(.+) さんからの")
        const val LOOKUP_TIMEOUT_MS = 3000L
    }
}
