package com.giracle.android.notify

import com.giracle.android.data.ChatStore
import com.giracle.android.data.Outbox
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.GiracleApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    /** 1 件の問い合わせの答え。[networkFailed] は、回線の失敗でサーバーに届かなかった (もう一度聞けば分かるかもしれない) とき */
    private class Answer<T>(val value: T?, val networkFailed: Boolean = false)

    class Result private constructor(private val msg: Answer<Message>, private val ch: Answer<String>, private val read: Answer<String>, localReadTime: String?) {
        val message: Message? get() = msg.value
        val channelName: String? get() = ch.value
        val serverRead: String? get() = read.value
        /** 既に読まれていると分かったとき true。分からないときは false (通知を出す方に倒す) */
        val alreadyRead: Boolean = isRead(message?.createdAt, localReadTime) || isRead(message?.createdAt, serverRead)
        val networkFailed: Boolean get() = msg.networkFailed || ch.networkFailed || read.networkFailed

        companion object {
            /** [prev] を渡したら、回線の失敗で分からなかったものだけを聞き直す */
            suspend fun ask(
                api: GiracleApi, channelId: String?, messageId: String?, knownChannelName: String?, localReadTime: String?, timeoutMs: Long, prev: Result?,
            ): Result = coroutineScope {
                val msgReq = async { again(prev?.msg) { messageId?.let { api.message(it) } } }
                val chReq = async { again(prev?.ch) { knownChannelName ?: channelId?.let { api.channelInfo(it).name } } }
                // 手元の既読時刻は古いことがある (閉じている間に Web 版で読んだなど)。サーバーにも問い合わせる。
                // メッセージの時刻を待ってからだと遅れるので、初めから並べる
                val readReq = async { again(prev?.read) { channelId?.let { id -> api.readTimes().firstOrNull { it.channelId == id }?.readTime } } }
                withTimeoutOrNull(timeoutMs) { joinAll(msgReq, chReq, readReq) }
                Result(msgReq.doneOrCancel(), chReq.doneOrCancel(), readReq.doneOrCancel(), localReadTime)
            }

            private suspend fun <T> again(prev: Answer<T>?, ask: suspend () -> T?): Answer<T> {
                if (prev != null && !prev.networkFailed) return prev
                return try {
                    Answer(ask())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // サーバーまで届いた失敗 (4xx・429・5xx) は聞き直さない
                    Answer(null, networkFailed = Outbox.isNetworkFailure(e))
                }
            }

            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            private fun <T> Deferred<Answer<T>>.doneOrCancel(): Answer<T> =
                if (isCompleted) getCompleted() else Answer<T>(null).also { cancel() }
        }
    }

    suspend fun resolve(
        api: GiracleApi,
        channelId: String?,
        messageId: String?,
        knownChannelName: String?,
        localReadTime: String?,
        timeoutMs: Long,
    ): Result = Result.ask(api, channelId, messageId, knownChannelName, localReadTime, timeoutMs, prev = null)

    /**
     * 聞き直すまでの間 (D-200)。プッシュで起こされた直後は、OS がまだアプリの通信を止めていることがある。
     * 2 秒より短くしない: Android は、名前を引けなかった結果を 2 秒覚えていて、その間は聞き直しても必ず失敗する (libcore の AddressCache)。
     * 圏外なら 3 回で諦める。テストで縮めるために書き換えられる
     */
    internal var retryWaitsMs = listOf(2_200L, 2_200L, 2_200L)
    /** 聞き直しに使う時間の上限。この後に写真 (10 秒まで) を取っても、プッシュの処理に使える時間 (20 秒ほど) に収まるように */
    private const val RETRY_TOTAL_MS = 8_000L

    /** 回線の失敗で分からなかったものを、間をおいて聞き直す。新しく分かったものが無ければ null */
    suspend fun retry(first: Result, api: GiracleApi, channelId: String?, messageId: String?, localReadTime: String?, timeoutMs: Long): Result? {
        var r = first
        withTimeoutOrNull(RETRY_TOTAL_MS) {
            for (wait in retryWaitsMs) {
                if (!r.networkFailed) break
                delay(wait)
                r = Result.ask(api, channelId, messageId, first.channelName, localReadTime, timeoutMs, prev = r)
            }
        }
        return r.takeIf { it.message != first.message || it.channelName != first.channelName || it.alreadyRead }
    }

    /** メッセージ (時刻 [createdAt]) が、既読時刻 [readTime] までに含まれるか。どちらかが分からなければ false */
    fun isRead(createdAt: String?, readTime: String?): Boolean {
        if (createdAt == null || readTime.isNullOrEmpty()) return false
        // 既読による通知の消去 (#49、Notifier.cancelRead) と同じ比べ方: 既読時刻がメッセージ以降なら既読
        return !ChatStore.isAfter(createdAt, readTime)
    }
}
