package com.giracle.android.ui.channel

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** 送信済みメッセージ 1 つの、編集の途中 (D-153) */
@Stable
class EditDraft internal constructor(val messageId: String, original: String, text: String, sentBody: String? = null) {
    /** 編集を始めた (または最後に保存できた) ときの本文 */
    var original by mutableStateOf(original)
        internal set
    /** 打ち直している本文。画面には入力欄 (TextFieldState) が出すので、ここの変化は画面に知らせない */
    var text: String = text
        internal set
    /** 最後に保存を頼んだ本文。応答より先に届く知らせを「ほかの端末での編集」と取り違えないため */
    var sentBody by mutableStateOf(sentBody)
        internal set
    /** 保存の応答を待っている */
    var saving by mutableStateOf(false)
        internal set

    /** 消えると困る中身があるか。空にしただけのもの・直していないものは残さない (開いたときに編集中になっている意味が無い) */
    internal val worthKeeping: Boolean get() = text.isNotBlank() && text != original
}

/**
 * チャンネルの編集の途中 (メッセージごと)。画面より長く生き、端末にも保存する (D-153)。
 * [Drafts.editsOf] から得る。[active] が入力欄に出ているもので、ほかは、返信への切り替えなどで止めたもの
 * (同じメッセージの「編集」をもう一度選ぶと、続きから始まる)。画面のスレッドで使う
 */
@Stable
class ChannelEdits internal constructor(private val ctx: Context, private val channelId: String) {
    private val items = ArrayList<EditDraft>()

    /** 入力欄で編集しているもの (無ければ、入力欄は新しい発言の下書き) */
    var active by mutableStateOf<EditDraft?>(null)
        private set

    init {
        val saved = prefs(ctx).getString(channelId, null)
            ?.let { runCatching { AppJson.decodeFromString(ListSerializer(Saved.serializer()), it) }.getOrNull() }.orEmpty()
        for (s in saved) {
            val e = EditDraft(s.messageId, s.original, s.text, s.sentBody)
            items += e
            if (s.active) active = e
        }
    }

    /** [m] の編集に入る。打ち直した途中のものがあれば、その続きから */
    fun start(m: Message) {
        if (active?.messageId == m.id) return
        active = items.firstOrNull { it.messageId == m.id && it.worthKeeping }
            ?: EditDraft(m.id, m.content, m.content).also { e -> items.removeAll { it.messageId == m.id }; items += e }
    }

    /** 編集を止めて、入力欄を下書きに戻す。打ち直した本文は残す (返信への切り替えなど、捨てるとは言っていないとき) */
    fun pause() { active = null }

    /** [messageId] の編集を捨てる (帯の「取り消す」・そのメッセージを自分で消したとき) */
    fun discard(messageId: String) {
        items.removeAll { it.messageId == messageId }
        if (active?.messageId == messageId) active = null
        persist()
    }

    /**
     * [e] の保存が済んだ。保存を頼んだときの入力 [sentText] のままなら編集を終える。
     * 頼んだ後に続けて打っていたら、その分がまだ保存されていないので、編集を続ける。
     * ほかのメッセージの編集に移っていても、そちらには触らない
     */
    internal fun saved(e: EditDraft, sentText: String, body: String) {
        e.original = body
        if (e.text == sentText) {
            items.remove(e)
            if (active === e) active = null
        }
        persist()
    }

    /** 画面を離れた。直していない編集は、戻ったときに編集中のままにしない */
    internal fun leave() {
        if (active?.worthKeeping == false) active = null
        persist()
    }

    /** 残す値打ちのあるものを端末に書く */
    internal fun persist() {
        // ログアウトで捨てた後に、前の人の本文を書き戻さない (画面が閉じるのは Drafts.clear の後。#74)
        if (!Drafts.isCurrent(channelId, this)) return
        val list = items.filter { it.worthKeeping }.map { Saved(it.messageId, it.original, it.text, it.sentBody, active = it === active) }
        prefs(ctx).edit().apply {
            if (list.isEmpty()) remove(channelId) else putString(channelId, AppJson.encodeToString(ListSerializer(Saved.serializer()), list))
        }.apply()
    }

    @Serializable
    private data class Saved(val messageId: String, val original: String, val text: String, val sentBody: String? = null, val active: Boolean = false)

    companion object {
        internal fun prefs(ctx: Context) = ctx.getSharedPreferences("draft_edits", Context.MODE_PRIVATE)
    }
}
