package com.giracle.android.ui.channel

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.toMutableStateList
import com.giracle.android.AppGraph
import com.giracle.android.data.ImageShrinker
import com.giracle.android.data.Outbox
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.SendLog
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.UploadFile
import com.giracle.android.data.net.WsClient
import com.giracle.android.ui.common.humanSize
import com.giracle.android.ui.common.toast
import com.giracle.android.ui.common.uploadFileFrom
import com.giracle.android.ui.common.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.FileNotFoundException
import java.util.UUID

/** アップロードが済んだ数。[Attachment.uploadedNo] に使う。触るのはメインスレッドだけ */
private var uploadedCount = 0L

/** 写真を縮める所。1 枚で 50MB ほど使うことがあるので、並行に縮めるのは 2 枚まで (D-204) */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val shrinking = Dispatchers.Default.limitedParallelism(2)

/**
 * 添付 [a] を [channelId] へアップロードし始める (やり直しも同じ)。アプリの scope で行い、画面を離れても続ける (D-130)。
 * 送るのは、同じ発言の添付 [list] の中で 1 つずつ。サーバーは届いた順に並べて返すので、並行して送ると小さいものが先に並ぶ (#324、D-174)。
 * 縮めるのは並行に行う ([shrinking])。
 * 結果は [a] の fileId・error・waitingNetwork に入る
 */
internal fun startUpload(graph: AppGraph, channelId: String, list: MutableList<Attachment>, a: Attachment) {
    // 今送っている・待っているものが全部終わってから送る (成功・失敗・外したのどれでも終わりなので、1 つの失敗で後ろは止まらない)。
    // 直前の 1 つだけを待つと、それが外されたときに、その前のものを追い越す
    val before = list.mapNotNull { if (it === a) null else it.job?.takeIf(Job::isActive) }
    val ctx = graph.appContext
    a.waitingNetwork = false
    a.error = null
    a.progress = 0f
    a.job = graph.scope.launch(Dispatchers.Main.immediate) {
        try {
            var base = ctx.uploadFileFrom(a.uri)
            // 写真は送る前に縮める (#28、D-025)。縮めた方が小さいときだけ差し替える
            if (graph.prefs.settings.value.shrinkImages && ImageShrinker.isTarget(base.mime)) {
                val shrunk = withContext(shrinking) {
                    ImageShrinker.shrink(ctx.contentResolver, a.uri, base.mime, a.size, graph.store.serverConfig.value.messageMaxFileSize)
                }
                if (shrunk != null) base = UploadFile(ImageShrinker.jpegName(base.name), "image/jpeg", shrunk.bytes.toRequestBody("image/jpeg".toMediaType()))
            }
            val max = graph.store.serverConfig.value.messageMaxFileSize
            if (base.body.contentLength() >= max) {
                a.error = "ファイルが大きすぎます (上限 ${humanSize(max)})"
                return@launch
            }
            a.queued = before.any { it.isActive }
            before.joinAll()
            a.queued = false
            val counting = UploadFile(base.name, base.mime, ProgressBody(base.body) { a.progress = it })
            a.fileId = graph.api.uploadFile(channelId, counting)
            a.progress = 1f
            a.uploadedNo = ++uploadedCount
            moveAfterUploaded(list, a)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileNotFoundException) {
            // 端末のファイルが読めない。IOException の仲間だが、待っても直らないので電波の失敗にしない
            a.error = "ファイルを読めませんでした"
        } catch (e: Exception) {
            if (Outbox.isNetworkFailure(e)) {
                a.waitingNetwork = true
                a.error = "つながったら自動でやり直します"
            } else a.error = e.userMessage()
        }
    }
}

/**
 * 添付のアップロードが済む前に送信を押した発言 (D-173)。本文・返信先は押した時点で送信待ちの箱 ([Outbox]) に入れて端末に残し、
 * ここにはメモリにしか持てないもの (添付) を持つ。全部済んだら箱から送る (重複・別の人として送らない仕組みは箱のものを使う)。
 * 失敗しても入力欄には勝手に混ぜず、箱に理由を付けて残す。利用者が [restore] で戻す。
 * 触るのはメインスレッドだけ
 */
class WaitingSends(private val graph: AppGraph) {
    class Held(val attachments: MutableList<Attachment>, val replyTo: Message?) {
        var job: Job? = null
        val percent: Int get() = (attachments.sumOf { it.progress.toDouble() } / attachments.size * 100).toInt()
    }

    private val _held = mutableStateMapOf<String, Held>()
    /** 箱の項目の localId → 待っている添付 */
    val held: Map<String, Held> get() = _held

    /** 電波の失敗の後、接続の知らせが無くてもやり直すまでの時間 (倍にして 60 秒まで)。テストで縮める */
    internal var retryDelayMs = 5_000L

    fun submit(channelId: String, body: String, draft: String, attachments: List<Attachment>, replyTo: Message?) {
        val sessionStore = graph.store
        val item = OutboxItem(
            UUID.randomUUID().toString(), channelId, body, replyTo = replyTo?.id, createdAt = System.currentTimeMillis(),
            userId = sessionStore.me.value?.id ?: graph.prefs.userId, uploading = attachments.size, draft = draft,
        )
        val h = Held(attachments.toMutableStateList(), replyTo)
        _held[item.localId] = h
        SendLog.log(0, "wait_upload", "len=${body.length} files=${attachments.size} reply=${replyTo != null}")
        h.job = graph.scope.launch(Dispatchers.Main.immediate) {
            graph.outbox.add(item)
            // 箱を端末に書き終えてから、下書きのほうを消す (間でアプリが終わっても、どちらかに残る)
            if (graph.store === sessionStore) Drafts.finishSend(graph.appContext, channelId)
            try {
                awaitUploads(channelId, h.attachments)
            } catch (e: UploadFailed) {
                if (graph.outbox.uploadFailed(item.localId, e.reason)) graph.appContext.toast("添付を送れませんでした。発言は入力欄の上に残しています")
                return@launch
            }
            if (!graph.outbox.uploaded(item.localId, h.attachments.map { it.fileId!! })) return@launch
            graph.flushOutboxItem(item.localId)
            // 断られたら、入力欄に戻せるよう添付を持ち続ける。送れた・電波で送れなかった (箱が後で送る) なら手放す
            if (graph.outbox.items.value.none { it.localId == item.localId && it.error != null }) _held.remove(item.localId)
        }
    }

    private class UploadFailed(val reason: String) : Exception(reason)

    /** 全部のアップロードが済むまで待つ。電波の失敗はやり直し、直らない失敗があれば [UploadFailed] */
    private suspend fun awaitUploads(channelId: String, list: MutableList<Attachment>) {
        var wait = retryDelayMs
        while (true) {
            list.mapNotNull { it.job }.joinAll()
            list.firstOrNull { it.fileId == null && !it.waitingNetwork }?.let { throw UploadFailed("${it.name}: ${it.error ?: "中断されました"}") }
            val waiting = list.filter { it.waitingNetwork }
            if (waiting.isEmpty()) return
            // つながった知らせだけに頼らない (接続したまま一瞬切れることがある。D-064)
            withTimeoutOrNull(wait) { graph.ws.state.drop(1).first { it == WsClient.State.Connected } }
            wait = (wait * 2).coerceAtMost(60_000L)
            waiting.forEach { startUpload(graph, channelId, list, it) } // 選んだ順のまま
        }
    }

    /**
     * 本文・添付・返信先を入力欄に戻す (待つのをやめるときも、失敗したときも)。今の下書きは消さずに後ろへ残す。
     * アプリが終わった後は添付が無いので、本文と返信先だけを戻す
     */
    fun restore(item: OutboxItem) {
        val sessionStore = graph.store
        graph.scope.launch(Dispatchers.Main.immediate) {
            val ctx = graph.appContext
            var replyLost = false
            val reply = item.replyTo?.let { id ->
                _held[item.localId]?.replyTo ?: try {
                    graph.api.message(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 返信先を黙って外さない。読めるようになってから戻してもらう
                    if (Outbox.isNetworkFailure(e) || (e as? ApiException)?.code?.let { it >= 500 } == true) {
                        ctx.toast("返信先を読み込めませんでした。つながってから戻してください")
                        return@launch
                    }
                    replyLost = true
                    null
                }
            }
            if (graph.store !== sessionStore) return@launch
            val taken = graph.outbox.takeBack(item.localId) ?: return@launch // 2 回押した・その間に送り始めた
            val h = _held.remove(item.localId)
            h?.job?.cancel() // 待つのをやめる。アップロードは入力欄の添付として続く
            // 編集の途中なら止めて (本文は残る) 下書きを出す
            Drafts.editsOf(ctx, taken.channelId).pause()
            Drafts.failSend(ctx, taken.channelId, taken.draft ?: taken.text, h?.attachments.orEmpty())
            val list = Drafts.attachmentsOf(taken.channelId)
            sortUploaded(list) // 待つ間に選んだ添付が、先に済んでいることがある
            h?.attachments?.filter { it.waitingNetwork }?.forEach { startUpload(graph, taken.channelId, list, it) }
            if (reply != null) Drafts.replyOf(ctx, taken.channelId).set(reply)
            if (replyLost) ctx.toast("返信先のメッセージが見つからないため、返信ではなくなりました")
            graph.outbox.saveNow() // 下書きに書いてから、箱のほうを消す
        }
    }

    /** ログアウト。待つのもアップロードも止める (箱は呼び出し側が空にする) */
    fun clear() {
        _held.values.forEach { h -> h.job?.cancel(); h.attachments.forEach { it.job?.cancel() } }
        _held.clear()
    }
}
