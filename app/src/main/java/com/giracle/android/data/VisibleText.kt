package com.giracle.android.data

import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.CustomEmoji
import com.giracle.android.data.model.User

/**
 * 本文の記法を、画面で見えている文字にする (D-163)。部品ごとの文字は、本文を描く側 (`MessageText`) もここから取る。
 * 描いたものと、範囲を選んでコピーしたものが食い違わないように
 */
object VisibleText {
    fun mention(userId: String, name: String?): String = "@" + (name ?: userId.take(8))
    fun channel(name: String?): String = "#" + (name ?: "不明なチャンネル")
    fun messageLink(channelName: String?): String = "#${channelName ?: "チャンネル"} のメッセージ"

    /** カスタム絵文字は、画面では画像なので `:code:` (通知・本文のコピーと同じ。D-095) */
    fun emoji(code: String, e: InlineEmoji?): String = when (e) {
        is InlineEmoji.Custom -> ":${e.code}:"
        is InlineEmoji.Unicode -> if (e.drawable) e.char else ":$code:"
        null -> ":<$code>"
    }

    fun of(content: String, users: Map<String, User>, channels: List<Channel>, customEmoji: List<CustomEmoji>): String {
        val customs by lazy { Emojis.customIndex(customEmoji.map { it.code }) }
        fun channelName(id: String) = channels.firstOrNull { it.id == id }?.name
        return MessageParser.parse(content).joinToString("") { s ->
            when (s) {
                is Segment.Text -> s.text
                is Segment.Link -> s.url
                is Segment.Code -> s.code
                is Segment.Mention -> mention(s.userId, users[s.userId]?.name)
                is Segment.ChannelRef -> channel(channelName(s.channelId))
                is Segment.MessageLink -> messageLink(channelName(s.channelId))
                is Segment.Emoji -> emoji(s.code, Emojis.resolve(s.code, customs))
            }
        }
    }
}
