package com.giracle.android.ui.search

import android.icu.text.BreakIterator

/** 検索の結果の行に出す文と、当たった語の位置 (D-184)。[hits] は [text] の中の、重ならない昇順の範囲 */
internal data class SearchSnippet(val text: String, val hits: List<IntRange>)

/** 語より前がこの長さまでなら、切り出さずに先頭から見せる。文字の大きさが標準で、幅の狭い画面の 2〜3 行ぶん */
private const val LEAD = 40

/** 切り出した所から後ろに残す長さ。見えるのは 4 行なので、長い発言の残りまで並べない */
private const val KEEP = 400

/**
 * 当たった語が見える所を [text] から切り出す。語が [text] に無いとき (メンションの ID に当たったなど) は先頭から見せる。
 * [fontScale] は文字の倍率。大きいほど 1 行に入る字が減るので、語の前に残す長さを縮める
 */
internal fun searchSnippet(text: String, query: String, fontScale: Float = 1f): SearchSnippet {
    val first = if (query.isBlank()) -1 else text.indexOfLikeServer(query, 0)
    if (first < 0 && text.length <= KEEP) return SearchSnippet(text, emptyList())
    // 絵文字や、濁点を別に持つ文字の途中で、切ったり印を付け始めたりしない
    val chars = BreakIterator.getCharacterInstance().apply { setText(text) }
    fun floor(i: Int) = if (i <= 0) 0 else if (i >= text.length) text.length else if (chars.isBoundary(i)) i else chars.preceding(i)
    fun ceil(i: Int) = if (i <= 0) 0 else if (i >= text.length) text.length else if (chars.isBoundary(i)) i else chars.following(i)

    val start = if (first < 0) 0 else floor(cutAt(text, first, (LEAD / fontScale).toInt().coerceIn(8, LEAD)))
    val end = floor((if (first < 0) 0 else first + query.length) + KEEP)
    val prefix = if (start > 0) "…" else ""
    val shift = prefix.length - start

    val hits = ArrayList<IntRange>()
    var at = first
    while (at in 0 until end) {
        val from = floor(at) + shift
        val to = minOf(ceil(at + query.length), end) + shift
        val last = hits.lastOrNull()
        // 続いた当たり (「ああああ」を「あ」で探したときなど) は 1 つの印にまとめる
        if (last != null && from <= last.last + 1) hits[hits.lastIndex] = last.first until maxOf(to, last.last + 1)
        else hits += from until to
        at = text.indexOfLikeServer(query, at + query.length)
    }
    return SearchSnippet(prefix + text.substring(start, end) + if (end < text.length) "…" else "", hits)
}

/** 語 ([hit] から始まる) が 4 行の中に入るように、どこから見せるか。先頭から見せて足りるなら 0 */
private fun cutAt(text: String, hit: Int, lead: Int): Int {
    if (hit <= lead && text.substring(0, hit).count { it == '\n' } <= 1) return 0
    val from = maxOf(0, hit - lead / 2)
    // 語より前の改行は 1 つまで。短い行が続くときは、直前の行の頭から見せる
    val line = text.lastIndexOf('\n', hit - 1)
    val before = if (line > 0) text.lastIndexOf('\n', line - 1) else -1
    var start = from
    if (before >= from) start = before + 1
    else if (from > 0) {
        // 英文などの単語の途中で切らないよう、空白の次から
        val space = text.indexOf(' ', from - 1)
        if (space in 0 until hit) start = space + 1
    }
    while (start < hit && text[start] == '\n') start++
    return start
}

/**
 * サーバーの当たり判定 (SQLite の `LIKE '%語%'`) と同じ規則で [query] を探す。空白で語に分けず、続いた 1 つの文として探し、
 * 大文字と小文字を同じとみなすのは英字 (ASCII) だけ。`ignoreCase` は「É」「Ａ」なども同じとみなすので使わない
 */
private fun String.indexOfLikeServer(query: String, from: Int): Int {
    for (i in from..length - query.length) {
        var k = 0
        while (k < query.length && this[i + k].asciiLower() == query[k].asciiLower()) k++
        if (k == query.length) return i
    }
    return -1
}

private fun Char.asciiLower(): Char = if (this in 'A'..'Z') this + 32 else this
