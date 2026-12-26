package com.giracle.android.data

import android.util.Log
import androidx.compose.runtime.Immutable
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.readable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** 電波が無くて送れなかったメッセージ (#30)。つながったら送り直す */
@Immutable
@Serializable
data class OutboxItem(
    val localId: String,
    val channelId: String,
    val text: String,
    val fileIds: List<String> = emptyList(),
    val replyTo: String? = null,
    /** 最初に送ろうとした時刻 (エポックミリ秒) */
    val createdAt: Long,
    /** サーバーに断られたときの理由。これがあるものは自動では送り直さない */
    val error: String? = null,
    /**
     * 入れたときのユーザー。今のユーザーと違えば送らずに捨てる (#74)。
     * ログアウトの片付け (clear) と入れるのが重なると、前のアカウントの本文が残り、次のアカウントで送られうるため。
     * これより前に保存されたものは null (確かめようがないので、これまでどおり送る)
     */
    val userId: String? = null,
    /**
     * アップロードがまだ済んでいない添付の数 (D-173)。0 でない間は送らない (添付の抜けた発言にしないため)。
     * 添付そのものはメモリにしか無いので、アプリが終わったら送れなくなる ([Outbox.load] で [error] を付ける)
     */
    val uploading: Int = 0,
    /** 入力欄に戻すときの、打ったままの本文 ([text] は送るために直したもの)。[uploading] で入れたものだけが持つ */
    val draft: String? = null,
) {
    /** 今のユーザー [myId] のものか。前のアカウントで入れたものは出さない (送るときにも捨てる、#74)。どちらかが分からなければ出す */
    fun isOf(myId: String?): Boolean = userId == null || myId == null || userId == myId

    /** 止まっているもの ([error] がある) の状態を短く言う */
    val stoppedLabel: String get() = if (error == Outbox.HELD_OLD) "まだ送っていません" else "送れませんでした"
}

/**
 * 送信待ちの箱 (#30、D-029)。アプリを閉じても残るよう、端末のファイルに保存する。
 * - ネットワークの失敗で送れなかったものだけを入れる (サーバーに断られたものは入れない)
 * - つながったら (WebSocket の接続) 古い順に送る。途中でまたネットワークで失敗したら、そこで止める
 * - サーバーには送信の重複を防ぐ仕組みが無い (S-8) ので、送り直す前に最近の履歴を見て、
 *   同じものがその後に自分から送られていれば「届いていた」とみなして送らない ([findDelivered]、#66)
 * - 添付のアップロードを待つ発言も入れる ([OutboxItem.uploading]、D-173)。済むまでは [flush] の対象にしない
 * - 保存は [SafeFile] で 1 本にまとめ、メインスレッドの外で書く (#67)。書くのは書く時点の最新の中身
 */
class Outbox(file: File) {
    private val file = SafeFile(file)
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<OutboxItem>> = _items
    private val mutex = Mutex()
    /** 前回の [flush] が、ログインを断られて止まったか。時間をおいても送れないので、自動でやり直さない */
    @Volatile var refusedLogin = false
        private set
    private val usedFile = SafeFile(File(file.path + ".used"))
    /**
     * 送信待ちの箱が「届いていた」とみなした・送ったメッセージの ID (新しいものが後)。
     * 次の送り直しで、同じメッセージをほかの項目に当てないために、送り直しをまたいで (ファイルにも) 残す (#66)
     */
    private val used: LinkedHashSet<String> = loadUsed()

    /** 送る処理 (差し替えはテスト用) */
    interface Sender {
        /** @return 送ったメッセージの ID */
        suspend fun send(item: OutboxItem): String
        /** そのチャンネルの最近のメッセージ (新しい順でなくてよい) */
        suspend fun recent(channelId: String): List<Message>
        val myUserId: String?
    }

    suspend fun add(channelId: String, text: String, fileIds: List<String>, replyTo: String?, userId: String?, now: Long = System.currentTimeMillis()): OutboxItem {
        val item = OutboxItem(UUID.randomUUID().toString(), channelId, text, fileIds, replyTo, now, userId = userId)
        add(item)
        return item
    }

    /** 一覧に出すのは呼んだその場、戻るのは端末に書き終えてから */
    suspend fun add(item: OutboxItem) {
        _items.update { it + item }
        save()
    }

    /** 添付のアップロードが全部済んだ。以後は [flush] で送れる。取りやめ・ログアウトで無くなっていたら false */
    suspend fun uploaded(localId: String, fileIds: List<String>): Boolean =
        change(localId, { it.uploading > 0 && it.error == null }) { it.copy(fileIds = fileIds, uploading = 0) } != null

    /** 添付をアップロードできなかった。自動では送らない。取りやめ・ログアウトで無くなっていたら false */
    suspend fun uploadFailed(localId: String, reason: String): Boolean =
        change(localId, { it.uploading > 0 }) { it.copy(error = reason) } != null

    /** ログインが切れた (D-186)。待っている添付はメモリにしか無く、もう送れないので、本文だけを理由を付けて残す。保存は [saveNow] */
    fun detachUploads() =
        _items.update { l -> l.map { if (it.uploading > 0 && it.error == null) it.copy(error = SIGNED_OUT_ATTACHMENTS) else it } }

    /**
     * ログインが切れて、入り直した (D-186)。書いてから [HOLD_AFTER_MS] より経ったものは、自動では送らない。
     * 何日も前の「今から行く」が、入り直したとたんに届かないよう、理由を付けて残し、送るかを本人に決めてもらう
     */
    suspend fun holdOld(now: Long = System.currentTimeMillis()) {
        _items.update { l -> l.map { if (it.error == null && now - it.createdAt > HOLD_AFTER_MS) it.copy(error = HELD_OLD) else it } }
        save()
    }

    /** [ok] を満たす項目を書き換えて保存する。満たすものが無ければ null */
    private suspend fun change(localId: String, ok: (OutboxItem) -> Boolean, f: (OutboxItem) -> OutboxItem): OutboxItem? {
        var hit: OutboxItem? = null
        _items.update { l ->
            hit = null
            l.map { if (it.localId == localId && ok(it)) f(it).also { n -> hit = n } else it }
        }
        if (hit != null) save()
        return hit
    }

    /**
     * 入力欄に戻すために一覧から外す。外せるのは、送られることのないもの (添付を待っている・失敗した) だけで、送っている最中のものは外さない
     * (外して戻すと、もう一度送れてしまう)。端末のファイルからは [saveNow] で消す (先に下書きへ書けるように)
     */
    fun takeBack(localId: String): OutboxItem? {
        var hit: OutboxItem? = null
        _items.update { l ->
            val item = l.firstOrNull { it.localId == localId && (it.uploading > 0 || it.error != null) }
            hit = item
            if (item == null) l else l - item
        }
        return hit
    }

    suspend fun saveNow() = save()

    suspend fun remove(localId: String) {
        _items.update { l -> l.filterNot { it.localId == localId } }
        save()
    }

    /** ログアウトのときに呼ぶ。後から走る保存は空の一覧を書くので、前の内容は戻らない */
    fun clear() {
        _items.value = emptyList()
        file.delete()
        used.clear()
        usedFile.delete()
    }

    /**
     * [add] で入れた [item] の 1 回目の送信 (D-202)。送る前に箱へ書いておくので、途中でプロセスが終わっても失わない。
     * まだ一度も送っていないので、[flush] と違って、届いているかを履歴で確かめない (「了解」のような同じ文を取り違えず、問い合わせも増えない)。
     * 失敗は投げ、[item] は箱に残る。[flush] が先に送っていたら何もしない
     */
    suspend fun sendFirst(item: OutboxItem, sender: Sender): Unit = mutex.withLock {
        if (_items.value.none { it.localId == item.localId && it.error == null }) return
        markUsed(sender.send(item))
        remove(item.localId)
    }

    /** サーバーに断られた。自動では送らず、[reason] を付けて残す */
    suspend fun reject(localId: String, reason: String) {
        change(localId, { true }) { it.copy(error = reason) }
    }

    /**
     * 送信待ちを古い順に送る。[only] を指定したときはそれだけを送る (断られたものも含めて、利用者が「今すぐ送る」を選んだとき)。
     * @return 送れた (または届いていたと分かった) 件数
     */
    suspend fun flush(sender: Sender, only: String? = null): Int = mutex.withLock {
        var done = 0
        refusedLogin = false
        val targets = _items.value.filter { it.uploading == 0 && if (only != null) it.localId == only else it.error == null }
        val recentByChannel = HashMap<String, List<Message>>()
        for (item in targets) {
            val me = sender.myUserId
            if (item.userId != null && me != null && item.userId != me) {
                // 前のアカウントで入れたもの。送らずに捨てる (#74)
                Log.i(TAG, "dropped (other account): ${item.localId}")
                remove(item.localId)
                continue
            }
            try {
                val recent = recentByChannel.getOrPut(item.channelId) { sender.recent(item.channelId) }
                // 一致に使ったもの・送ったものは、ほかの項目に当てない (#66)
                val delivered = findDelivered(item, recent, sender.myUserId, used)
                if (delivered != null) {
                    Log.i(TAG, "already delivered: ${item.localId} as ${delivered.id}")
                    markUsed(delivered.id)
                } else {
                    markUsed(sender.send(item))
                    Log.i(TAG, "sent: ${item.localId}")
                }
                remove(item.localId)
                done++
            } catch (e: ApiException) {
                if (e.isUnauthorized) { Log.i(TAG, "unauthorized: ${item.localId}"); refusedLogin = true; break }
                // 応答を失って OkHttp が内側で送り直すと、サーバーは「添付済みのファイル」として断る。1 回目が届いていれば、断られたのではない (D-173)
                val delivered = if (item.fileIds.isEmpty()) null else try {
                    findDelivered(item, sender.recent(item.channelId), sender.myUserId, used)
                } catch (_: IOException) { null } // 確かめられなければ、断られたものとして残す (ApiException も IOException の仲間)
                if (delivered != null) {
                    Log.i(TAG, "already delivered (after HTTP ${e.code}): ${item.localId} as ${delivered.id}")
                    markUsed(delivered.id)
                    remove(item.localId)
                    done++
                    continue
                }
                // サーバーに断られた (削除されたチャンネルなど)。自動では送り直さず、利用者に選んでもらう
                Log.i(TAG, "rejected: ${item.localId} HTTP ${e.code}")
                _items.update { l -> l.map { if (it.localId == item.localId) it.copy(error = e.readable()) else it } }
                save()
            } catch (e: IOException) {
                // まだつながらない。後の分も送れないので止める
                Log.i(TAG, "still offline: $e")
                break
            }
        }
        done
    }

    private fun load(): List<OutboxItem> = runCatching {
        file.readText()?.let { AppJson.decodeFromString(ListSerializer(OutboxItem.serializer()), it) } ?: emptyList()
    }.map { l ->
        // 前のプロセスで添付を待っていたもの。添付は残っていないので送れない。黙って消さず、理由を付けて残す (D-173)
        l.map { if (it.uploading > 0 && it.error == null) it.copy(error = LOST_ATTACHMENTS) else it }
    }.onFailure { Log.w(TAG, "load failed", it) }.getOrDefault(emptyList())

    private fun loadUsed(): LinkedHashSet<String> = runCatching {
        usedFile.readText()?.let { LinkedHashSet(AppJson.decodeFromString(ListSerializer(String.serializer()), it)) } ?: LinkedHashSet()
    }.onFailure { Log.w(TAG, "load used failed", it) }.getOrDefault(LinkedHashSet())

    /** [flush] の中 (mutex の内側) からだけ呼ぶ */
    private suspend fun markUsed(messageId: String) {
        used.remove(messageId)
        used += messageId
        // 比べる相手は最近 30 件なので、古いものは捨ててよい
        while (used.size > MAX_USED) used.remove(used.first())
        val snapshot = used.toList()
        withContext(Dispatchers.IO) {
            try {
                usedFile.write { AppJson.encodeToString(ListSerializer(String.serializer()), snapshot) }
            } catch (e: IOException) {
                Log.w(TAG, "save used failed", e)
            }
        }
    }

    /** 今の一覧を保存する。同時に呼ばれても [SafeFile] が順に書き、書く直前の最新の一覧を書く */
    private suspend fun save() = withContext(Dispatchers.IO) {
        try {
            file.write { AppJson.encodeToString(ListSerializer(OutboxItem.serializer()), _items.value) }
        } catch (e: IOException) {
            Log.w(TAG, "save failed", e)
        }
    }

    companion object {
        private const val TAG = "Outbox"
        const val LOST_ATTACHMENTS = "アプリが終了したため、添付が外れました"
        const val SIGNED_OUT_ATTACHMENTS = "ログインが切れたため、添付が外れました"
        const val HELD_OLD = "1 日より前に書いたものです"
        const val HOLD_AFTER_MS = 24 * 60 * 60 * 1000L
        /** 端末とサーバーの時計のずれを見込む幅 */
        private const val CLOCK_SLACK_MS = 2 * 60 * 1000L
        private const val MAX_USED = 100

        /**
         * 送ったが応答が返らなかった場合に、すでに届いているか。届いていれば、そのメッセージを返す (#66)。
         * - 送信者と返信先が一致し、[used] (ほかの項目の一致に使ったもの) に入っていないこと
         * - 添付があるものは、添付の ID の組が一致すること。アップロードの ID は一意で、サーバーは添付済みのファイルの再利用を断るので、
         *   これで確実に判定できる (時刻は見ない)
         * - 添付が無いものは、添付の無いメッセージで本文が一致し、「最初に送ろうとした時刻 - 2 分」以降に送られていること。
         *   同じ本文 (「了解」など) を続けて送った場合の取り違えは、送信の重複を防ぐ ID (S-8) が無い限り残る
         */
        fun findDelivered(item: OutboxItem, recent: List<Message>, myUserId: String?, used: Set<String> = emptySet()): Message? {
            val fileIds = item.fileIds.toSet()
            return recent.firstOrNull { m ->
                m.id !in used && m.userId == myUserId && m.replyingMessageId == item.replyTo &&
                    if (fileIds.isNotEmpty()) {
                        m.files.mapTo(HashSet()) { it.id } == fileIds
                    } else {
                        m.files.isEmpty() && m.content == item.text &&
                            (runCatching { Instant.parse(m.createdAt).toEpochMilli() }.getOrNull() ?: 0L) >= item.createdAt - CLOCK_SLACK_MS
                    }
            }
        }

        /** 送信の失敗が、送信待ちに入れるべきもの (ネットワークの失敗) か。サーバーに断られたものは入れない */
        fun isNetworkFailure(e: Throwable): Boolean = e is IOException && e !is ApiException
    }
}
