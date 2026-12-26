package com.giracle.android.data

import androidx.compose.runtime.Immutable
import com.giracle.android.data.model.NotificationConfig

/** チャンネルごとの通知の範囲 (D-218) */
enum class NotifyLevel { All, ForMe, Muted }

/**
 * チャンネル情報の通知の選び方。全体の設定 (サーバー) と端末の設定を合わせて、書いてあるとおりに知らせが届くようにする (D-218)。
 * [allSelectable] が false なら「すべて」は届かないので選ばせない。[warning] はどれを選んでも関わること
 */
@Immutable
data class NotifyChoices(
    val selected: NotifyLevel,
    val allSelectable: Boolean,
    val allNote: String,
    val forMeNote: String,
    val warning: String?,
    /** 全体の設定を変えないと変わらないことがある (設定への道を出す) */
    val showSettings: Boolean,
) {
    companion object {
        const val ALL_NOTE = "新着を全部知らせます"
        const val FOR_ME_NOTE = "メンションと返信だけ知らせます。この端末だけの設定です"
        const val BY_SERVER_NOTE = "メンションと返信だけ知らせます。全体の設定のとおりです"

        fun of(cfg: NotificationConfig, s: ClientSettings, muted: Boolean, forMeOnly: Boolean): NotifyChoices {
            val known = cfg.userId.isNotEmpty()
            val off = known && (!cfg.enabled || cfg.mode == "off")
            // 全体が「メンション・返信のみ」。「すべての新着を通知する」が入っていれば、つながっている間だけは全部届く
            val mentionMode = known && cfg.mode != "all" && cfg.mode != "off"
            val allSelectable = !mentionMode || s.notifyAll
            return NotifyChoices(
                selected = when {
                    muted -> NotifyLevel.Muted
                    forMeOnly || !allSelectable -> NotifyLevel.ForMe
                    else -> NotifyLevel.All
                },
                allSelectable = allSelectable,
                allNote = when {
                    !mentionMode -> ALL_NOTE
                    s.notifyAll -> "新着を全部知らせるのは、アプリがつながっている間だけです (全体の設定が「メンション・返信のみ」のため)"
                    else -> "全体の設定が「メンション・返信のみ」なので選べません"
                },
                // 選んでいないのに「自分宛てだけ」になっているのは、全体の設定のため
                forMeNote = (if (!muted && !forMeOnly && !allSelectable) BY_SERVER_NOTE else FOR_ME_NOTE) + if (s.notifyInbox) "" else "。アプリがつながっている間は知らせません (「メンション・返信を通知する」がオフのため)",
                warning = when {
                    !known -> "全体の通知設定を確かめられていません。設定によっては、選んだとおりに届きません"
                    off -> "全体の通知がオフなので、どれを選んでも届きません"
                    else -> null
                },
                showSettings = !known || off || mentionMode || !s.notifyInbox,
            )
        }
    }
}
