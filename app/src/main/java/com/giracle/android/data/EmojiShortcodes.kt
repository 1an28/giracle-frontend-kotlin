package com.giracle.android.data

/*
 * 打った (貼った) `:code:` を、本文の絵文字の記法 `:<code>` に変える (#231、D-118)。
 * 受け取る側 (Web 版・アプリ) が絵文字として描くのは `:<code>` だけなので、送る前に変える。
 * 変えるのは、コードが分かっている絵文字 (カスタム絵文字か、標準絵文字のショートコード) のときだけ。
 */

/** `:code:`。コードに使える文字と長さは、候補で入れる `:<code>` (Web 版 pmSchema の EMOJI_CODE_PATTERN) と同じ */
private val SHORTCODE = Regex(""":([A-Za-z0-9_+-]{1,64}):""")

private fun isAsciiWord(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

/** 変えられる `:code:` 1 つ。[start]..[end] は `:code:` の範囲 (end は閉じの `:` の次) */
internal data class Shortcode(val start: Int, val end: Int, val code: String)

/**
 * [text] の中の、`:<code>` に変えられる `:code:` を前から返す。
 * - [isKnown] が false のコード (知らない絵文字) は変えない
 * - 開きの `:` の直前が ASCII の英数字・`_` なら変えない (`12:30:`・`foo:bar:`。候補を出す境い目と同じ、D-088)
 * - インラインコード (`` `...` ``) と URL の中は変えない (受け取る側でも、絵文字ではなくコード・リンクとして描くため)
 * - [unclosedCodeIsCode] = true なら、閉じていない `` ` `` より後ろも変えない
 *   (打っている途中は、後から閉じのバッククォートを打ってコードになるかもしれないため。入力欄で使う)
 */
internal fun findShortcodes(text: CharSequence, isKnown: (String) -> Boolean, unclosedCodeIsCode: Boolean = false): List<Shortcode> {
    if (text.indexOf(':') < 0) return emptyList()
    val s = text.toString()
    val code = MessageParser.CODE.findAll(s).map { it.range }.toList()
    val protected = code + MessageParser.URL.findAll(s).map { it.range }
    // 対になっていない最初のバッククォート
    val unclosed = if (!unclosedCodeIsCode) -1 else {
        var i = s.indexOf('`')
        while (i >= 0 && code.any { i in it }) i = s.indexOf('`', i + 1)
        i
    }
    val out = ArrayList<Shortcode>()
    var from = 0
    while (from < s.length) {
        val m = SHORTCODE.find(s, from) ?: break
        val start = m.range.first
        val end = m.range.last + 1
        val ok = (start == 0 || !isAsciiWord(s[start - 1])) &&
            (unclosed < 0 || start < unclosed) &&
            protected.none { start <= it.last && end - 1 >= it.first } &&
            isKnown(m.groupValues[1])
        if (ok) {
            out += Shortcode(start, end, m.groupValues[1])
            from = end
        } else {
            // 見送ったときは 1 文字先から探す (閉じの `:` が、次の `:code:` の開きのこともあるため)
            from = start + 1
        }
    }
    return out
}

/** [text] の `:code:` のうち変えられるもの ([findShortcodes]) を `:<code>` にした本文。変えるものが無ければ [text] をそのまま返す */
internal fun convertShortcodes(text: String, isKnown: (String) -> Boolean): String {
    val found = findShortcodes(text, isKnown)
    if (found.isEmpty()) return text
    val sb = StringBuilder(text.length + found.size)
    var pos = 0
    for (c in found) {
        sb.append(text, pos, c.start).append(":<").append(c.code).append('>')
        pos = c.end
    }
    return sb.append(text, pos, text.length).toString()
}

/**
 * 送るときの本文の長さ ([convertShortcodes] の後の長さ)。上限 [limit] と比べるために使う。
 * `:code:` を変えると 1 つにつき 1 文字長くなるので、変換前の長さで比べると、送れる表示のままサーバーに断られる。
 * 増えうる分を足しても上限以下なら、本文を調べずに変換前の長さを返す (打つたびに本文全体を調べないため。上限との比べ方は同じになる)
 */
internal fun sendLength(text: String, limit: Int, isKnown: (String) -> Boolean): Int {
    if (text.length + text.count { it == ':' } / 2 <= limit) return text.length
    return text.length + findShortcodes(text, isKnown).size
}
