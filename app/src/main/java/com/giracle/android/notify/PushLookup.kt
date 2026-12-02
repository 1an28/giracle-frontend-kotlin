package com.giracle.android.notify

import com.giracle.android.data.ChatStore
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.GiracleApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/**
 * プッシュを受け取ったときに、通知に足りない情報をサーバーに問い合わせる (#26・#192、D-101)。
 * - メッセージ (送信者の ID と送信時刻。プッシュの中身には無い。S-7)
 * - チャンネル名 (手元に無ければ)
 * - 既読時刻 (手元の値で既読と分からなければ。ほかの端末や Web 版で読んだかを見る)
 *
 * 問い合わせは並べて行い、合わせて [timeoutMs] までしか待たない。間に合わなかったものは分からないとして扱う。
 */
internal object PushLookup {
    class Result(
        val message: Message?,
        val channelName: String?,
        /** 既に読まれていると分かったとき true。分からないときは false (通知を出す方に倒す) */
        val alreadyRead: Boolean,
    )

    suspend fun resolve(
        api: GiracleApi,
        channelId: String?,
        messageId: String?,
        knownChannelName: String?,
        localReadTime: String?,
        timeoutMs: Long,
    ): Result = coroutineScope {
        val msgReq = async { messageId?.let { id -> runCatching { api.message(id) }.getOrNull() } }
        val chReq = async {
            knownChannelName ?: channelId?.let { id -> runCatching { api.channelInfo(id).name }.getOrNull() }
        }
        // 手元の既読時刻は古いことがある (閉じている間に Web 版で読んだなど)。サーバーにも問い合わせる。
        // メッセージの時刻を待ってからだと遅れるので、初めから並べる
        val readReq = async {
            channelId?.let { id -> runCatching { api.readTimes().firstOrNull { it.channelId == id }?.readTime }.getOrNull() }
        }
        withTimeoutOrNull(timeoutMs) { joinAll(msgReq, chReq, readReq) }
        val msg = msgReq.doneOrCancel()
        val chName = chReq.doneOrCancel()
        val serverRead = readReq.doneOrCancel()
        Result(msg, chName, alreadyRead = isRead(msg?.createdAt, localReadTime) || isRead(msg?.createdAt, serverRead))
    }

    /** メッセージ (時刻 [createdAt]) が、既読時刻 [readTime] までに含まれるか。どちらかが分からなければ false */
    fun isRead(createdAt: String?, readTime: String?): Boolean {
        if (createdAt == null || readTime.isNullOrEmpty()) return false
        // 既読による通知の消去 (#49、Notifier.cancelRead) と同じ比べ方: 既読時刻がメッセージ以降なら既読
        return !ChatStore.isAfter(createdAt, readTime)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> Deferred<T?>.doneOrCancel(): T? =
        if (isCompleted) getCompleted() else null.also { cancel() }
}
