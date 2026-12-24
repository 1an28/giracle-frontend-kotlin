package com.giracle.android.ui.channel

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.giracle.android.data.ChatStore
import com.giracle.android.data.HistoryState
import com.giracle.android.data.model.Message

/**
 * 引用・リンク・ピン留めから跳ぶ前に読んでいた所 (D-182)。
 * [id] は一番下に見えていた発言、[offset] はその下端が画面の下に隠れている量 (px)。
 * [below] は、跳んだ先から見て下 (新しい側) にあるか
 */
internal data class JumpPoint(val id: String, val createdAt: String, val offset: Int, val below: Boolean = true)

/** 跳ぶ前の所の積み重ね。続けて跳んだら 1 つずつ戻る */
internal class JumpBack(points: List<JumpPoint> = emptyList()) {
    private var points by mutableStateOf(points)
    val last: JumpPoint? get() = points.lastOrNull()

    /** [from] から跳び終えた。跳んだ先でもまだ見えていれば、覚えない */
    fun jumped(from: JumpPoint, info: LazyListLayoutInfo, history: HistoryState) {
        val side = info.sideOf(from, history) ?: return
        if (side != 0) points = (points + from.copy(below = side > 0)).takeLast(MAX)
    }

    /** 自分で読み進めて、最後に覚えた所に着いたか、通り過ぎたか */
    fun reached(info: LazyListLayoutInfo, history: HistoryState): Boolean {
        val p = last ?: return false
        val side = info.sideOf(p, history) ?: return false
        return side == 0 || (side > 0) != p.below
    }

    fun drop(p: JumpPoint) { points = points - p }
    fun clear() { points = emptyList() }

    companion object {
        private const val MAX = 10
        val saver = Saver<JumpBack, ArrayList<Any>>(
            save = { s -> s.points.flatMapTo(ArrayList()) { listOf(it.id, it.createdAt, it.offset, it.below) } },
            restore = { v -> JumpBack(v.chunked(4).map { JumpPoint(it[0] as String, it[1] as String, it[2] as Int, it[3] as Boolean) }) },
        )
    }
}

/** 見えている発言 (下から)。一覧がまだ [history] の中身で並んでいなければ空 */
private fun LazyListLayoutInfo.messages(history: HistoryState): List<Pair<Message, Int>> {
    val from = if (history.atEnd) 0 else 1
    return visibleItemsInfo.mapNotNull { row -> history.messages.getOrNull(row.index - from)?.takeIf { it.id == row.key }?.let { it to row.offset } }
}

/** 今読んでいる所。送信中の仮のものは、id と時刻が後で変わるので使わない */
internal fun LazyListLayoutInfo.jumpPoint(history: HistoryState): JumpPoint? =
    messages(history).firstOrNull { !it.first.pending }?.let { (m, offset) -> JumpPoint(m.id, m.createdAt, -offset) }

/** [p] が、見えている範囲の下 (新しい側) なら 1、上なら -1、中なら 0。消された発言・読み込んだ範囲の外でも分かるよう、時刻で比べる */
private fun LazyListLayoutInfo.sideOf(p: JumpPoint, history: HistoryState): Int? {
    val shown = messages(history).filterNot { it.first.pending }
    if (shown.isEmpty()) return null
    return when {
        shown.any { it.first.id == p.id } -> 0
        ChatStore.isAfter(p.createdAt, shown.first().first.createdAt) -> 1
        ChatStore.isAfter(shown.last().first.createdAt, p.createdAt) -> -1
        else -> 0
    }
}
