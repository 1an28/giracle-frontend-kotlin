package com.giracle.android.data

/**
 * 送る前に本文の前後を詰める (D-125)。入力欄と通知からの返信の両方で使う。
 * - 先頭の空行 (空白だけの行と、その改行) を削る。最初に文字のある行の行頭の空白 (字下げ・揃えの空白) は残す
 * - 末尾の空白・改行はすべて削る (最後の行の行末の空白も、見えないので削る)
 * - 間の空行・空白は触らない
 * 空白は [Char.isWhitespace] (全角空白を含む)。ゼロ幅空白 (U+200B) は空白に数えない (D-123 で挟んだものを消さないため)。
 * 削った結果が空なら空文字を返す (送らない扱いは呼ぶ側でそろえる)
 */
internal fun trimSendBody(text: String): String {
    val end = text.indexOfLast { !it.isWhitespace() } + 1
    if (end == 0) return ""
    // 最初に文字のある行の頭 (その前の最後の改行の次) から始める
    val firstChar = text.indexOfFirst { !it.isWhitespace() }
    val start = text.lastIndexOf('\n', firstChar) + 1
    return if (start == 0 && end == text.length) text else text.substring(start, end)
}
