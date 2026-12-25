package com.giracle.android.ui.channel

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import com.giracle.android.data.ChatStore
import com.giracle.android.data.HistoryState
import com.giracle.android.data.ReadingSpan

/** 前に描いた一覧。変わったことに気づくためだけに覚えるので、State にはしない (D-196) */
internal class ShownHistory(var history: HistoryState)

/** 見えている発言の時刻。送信中の仮のものは、時刻が端末の時計なので使わない。一覧がまだ並んでいなければ null (D-196) */
internal fun LazyListLayoutInfo.readingSpan(history: HistoryState): ReadingSpan? {
    val keys = visibleItemsInfo.mapTo(HashSet()) { it.key }
    val shown = history.messages.filter { !it.pending && it.id in keys }
    if (shown.isEmpty()) return null
    return ReadingSpan(shown.first().createdAt, shown[shown.size / 2].createdAt, shown.last().createdAt)
}

/**
 * [old] を並べている今の画面と同じ所が、取り直した [new] の一覧の何番目か (番号と、下端が隠れている量)。
 * 見えていた行のうち、残っているいちばん下の行を、画面の同じ高さに置く。見えていたものがすべて消されていたら、その次に古い発言
 * (それも無ければ、残っているいちばん古いもの) を下端に置く。
 * null なら動かさなくてよい: 一番下の行が残っていて番号も近ければ、一覧が自分でその行に留まる (指で動かしている途中でも止めない)
 */
internal fun LazyListLayoutInfo.samePlaceIn(old: HistoryState, new: HistoryState): Pair<Int, Int>? {
    val from = if (new.atEnd) 0 else 1
    val indexOf = HashMap<Any, Int>(new.messages.size * 2)
    new.messages.forEachIndexed { i, m -> indexOf[m.id] = i + from }
    for (row in visibleItemsInfo) {
        val i = indexOf[row.key] ?: continue
        val stays = row === visibleItemsInfo.first() && kotlin.math.abs(i - row.index) <= KEPT_BY_LIST
        return if (stays) null else i to -row.offset
    }
    val times = old.messages.associate { it.id to it.createdAt }
    val bottom = visibleItemsInfo.firstNotNullOfOrNull { times[it.key] } ?: return null
    if (new.messages.isEmpty()) return null
    val next = new.messages.indexOfFirst { !ChatStore.isAfter(it.createdAt, bottom) }
    return (if (next >= 0) next else new.messages.lastIndex) + from to 0
}

/** 一覧 (LazyColumn) が、番号が変わった行を自分で探し当てる範囲。今は前後 100 行ほどなので、余裕を見て小さくする */
private const val KEPT_BY_LIST = 90
