package com.giracle.android.ui.search

import android.icu.text.BreakIterator

/** 検索の結果の行に出す文と、当たった語の位置 (D-184)。[hits] は [text] の中の、重ならない昇順の範囲 */
internal data class SearchSnippet(val text: String, val hits: List<IntRange>)

/** 語より前がこの長さまでなら、切り出さずに先頭から見せる。文字の大きさが標準で、幅の狭い画面の 2〜3 行ぶん */
private const val LEAD = 40

/** 語が 2 つ以上のとき、1 つの行の中に一緒に見せられるとみる長さ。[LEAD] を足して 4 行に収まるくらい */
private const val SPAN = 36

/** 切り出した所から後ろに残す長さ。見えるのは 4 行なので、長い発言の残りまで並べない */
private const val KEEP = 400

/**
 * 当たった語 ([words]) が見える所を [text] から切り出す。語が 2 つ以上なら、近くに集まっている所を選ぶ (D-217)。語が [text] に無いとき (メンションの ID に当たったなど) は先頭から見せる。
 * [fontScale] は文字の倍率。大きいほど 1 行に入る字が減るので、語の前に残す長さを縮める
 */
internal fun searchSnippet(text: String, words: List<String>, fontScale: Float = 1f): SearchSnippet {
    val (first, last) = bestHit(text, words, (SPAN / fontScale).toInt()) ?: (-1 to 0)
    if (first < 0 && text.length <= KEEP) return SearchSnippet(text, emptyList())
    // 絵文字や、濁点を別に持つ文字の途中で、切ったり印を付け始めたりしない
    val chars = BreakIterator.getCharacterInstance().apply { setText(text) }
    fun floor(i: Int) = if (i <= 0) 0 else if (i >= text.length) text.length else if (chars.isBoundary(i)) i else chars.preceding(i)
    fun ceil(i: Int) = if (i <= 0) 0 else if (i >= text.length) text.length else if (chars.isBoundary(i)) i else chars.following(i)

    val start = if (first < 0) 0 else floor(cutAt(text, first, if (words.size == 1) first else last, (LEAD / fontScale).toInt().coerceIn(8, LEAD)))
    val end = floor(last + KEEP)
    val prefix = if (start > 0) "…" else ""
    val shift = prefix.length - start

    val hits = ArrayList<IntRange>()
    val found = if (first < 0) emptyList() else words.flatMap { w -> text.hits(w, start).takeWhile { it < end }.map { it to w.length } }.sortedBy { it.first }
    for ((at, length) in found) {
        val from = floor(at) + shift
        val to = minOf(ceil(at + length), end) + shift
        val last = hits.lastOrNull()
        // 続いた当たり (「ああああ」を「あ」で探したときなど) は 1 つの印にまとめる
        if (last != null && from <= last.last + 1) hits[hits.lastIndex] = last.first until maxOf(to, last.last + 1)
        else hits += from until to
    }
    return SearchSnippet(prefix + text.substring(start, end) + if (end < text.length) "…" else "", hits)
}

/**
 * どこを見せるか。違う語がいちばん多く、[span] 字・改行 2 つまでの中に集まっている所 (同じ数なら前のほう) を、最初の語の頭から最後の語の終わり (含まない) までで返す。
 * どの語も無ければ null
 */
private fun bestHit(text: String, words: List<String>, span: Int): Pair<Int, Int>? {
    if (words.size == 1) return text.indexOfLikeServer(words[0], 0).takeIf { it >= 0 }?.let { it to it + words[0].length }
    val all = words.flatMapIndexed { w, word -> text.hits(word, 0).map { it to w }.toList() }.sortedBy { it.first }
    var best: Pair<Int, Int>? = null
    var most = 0
    for (i in all.indices) {
        val from = all[i].first
        val seen = HashSet<Int>()
        var end = from
        var lines = 0
        for (j in i until all.size) {
            val (at, w) = all[j]
            if (j > i) {
                for (k in all[j - 1].first until at) if (text[k] == '\n') lines++
                if (at + words[w].length - from > span || lines > 2) break
            }
            if (seen.add(w)) end = maxOf(end, at + words[w].length)
            if (seen.size == words.size) break
        }
        if (seen.size > most) { most = seen.size; best = from to end }
        if (most == words.size) break
    }
    return best
}

/** 語 ([hit] から始まり、一緒に見せる語が [end] で終わる) が 4 行の中に入るように、どこから見せるか。先頭から見せて足りるなら 0 */
private fun cutAt(text: String, hit: Int, end: Int, lead: Int): Int {
    // 一緒に見せる語が後ろにあるときは、その分だけ前を短くする (語が 1 つなら、今までどおり)
    if (hit <= lead && (end - hit <= lead / 2 || end <= lead * 3 / 2) && text.substring(0, hit).count { it == '\n' } <= 1) return 0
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
 * サーバーの当たり判定 (SQLite の `LIKE '%語%'`。`%` `_` `\` はただの文字にしている) と同じ規則で、語を 1 つ探す。
 * 大文字と小文字を同じとみなすのは英字 (ASCII) だけ。`ignoreCase` は「É」「Ａ」なども同じとみなすので使わない
 */
internal fun String.indexOfLikeServer(query: String, from: Int): Int {
    for (i in from..length - query.length) {
        var k = 0
        while (k < query.length && this[i + k].asciiLower() == query[k].asciiLower()) k++
        if (k == query.length) return i
    }
    return -1
}

/** [word] に当たる位置を、[from] から順に、重ならないように */
private fun String.hits(word: String, from: Int): Sequence<Int> =
    generateSequence(indexOfLikeServer(word, from)) { indexOfLikeServer(word, it + word.length) }.takeWhile { it >= 0 }

internal fun Char.asciiLower(): Char = if (this in 'A'..'Z') this + 32 else this
