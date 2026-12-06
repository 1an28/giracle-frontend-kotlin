package com.giracle.android

import com.giracle.android.data.Shortcode
import com.giracle.android.data.convertShortcodes
import com.giracle.android.data.findShortcodes
import com.giracle.android.data.sendLength
import org.junit.Assert.assertEquals
import org.junit.Test

/** 打った `:code:` を `:<code>` にする (#231、D-118) */
class EmojiShortcodesTest {
    private val known = setOf("smile", "+1", "party_parrot", "cat")
    private val isKnown = { c: String -> c.lowercase() in known }
    private fun conv(s: String) = convertShortcodes(s, isKnown)

    @Test fun convertsKnownCodes() {
        assertEquals(":<smile>", conv(":smile:"))
        assertEquals("いいね :<+1> です", conv("いいね :+1: です"))
        // 日本語の直後・続けて並べたもの・行の頭
        assertEquals("やった:<party_parrot>:<cat>", conv("やった:party_parrot::cat:"))
        assertEquals("a\n:<cat>", conv("a\n:cat:"))
        // 大文字・小文字は区別しない (描く側と同じ)。打ったコードのまま送る
        assertEquals(":<Smile>", conv(":Smile:"))
        // 確定済みの `:<code>` の直後
        assertEquals(":<smile>:<cat>", conv(":<smile>:cat:"))
    }

    @Test fun leavesUnknownCodes() {
        assertEquals(":nope:", conv(":nope:"))
        assertEquals("「注意:」", conv("「注意:」"))
        // 知らないコードの閉じの `:` の後ろは、次を見る
        assertEquals(":nope: :<cat>", conv(":nope: :cat:"))
    }

    @Test fun leavesAsciiWordBefore() {
        // 開きの `:` の直前が ASCII の英数字・`_` (候補を出す境い目と同じ)
        assertEquals("12:30:", conv("12:30:"))
        assertEquals("12:cat:", conv("12:cat:"))
        assertEquals("foo:smile:", conv("foo:smile:"))
        assertEquals("a_:cat:", conv("a_:cat:"))
    }

    @Test fun leavesCodeAndUrls() {
        assertEquals("`:smile:` と :<smile>", conv("`:smile:` と :smile:"))
        assertEquals("```\nx :cat:\n```", conv("```\nx :cat:\n```"))
        assertEquals("https://example.com/:cat:", conv("https://example.com/:cat:"))
        // 閉じていないバッククォートは、送るときはコードにならない (受け取る側でもコードとして描かない) ので変える
        assertEquals("` :<cat>", conv("` :cat:"))
    }

    @Test fun unclosedCodeWhileTyping() {
        // 入力欄では、閉じていないバッククォートの後ろは変えない (後から閉じてコードになるかもしれない)
        assertEquals(emptyList<Shortcode>(), findShortcodes("`x :cat:", isKnown, unclosedCodeIsCode = true))
        assertEquals(listOf(Shortcode(0, 5, "cat")), findShortcodes(":cat: `x", isKnown, unclosedCodeIsCode = true))
        // 閉じたコードの後ろのバッククォートは、閉じていない方
        assertEquals(listOf(Shortcode(4, 9, "cat")), findShortcodes("`a` :cat: `", isKnown, unclosedCodeIsCode = true))
    }

    @Test fun nothingToDo() {
        val s = "コロンの無い本文"
        assertEquals(s, conv(s))
        assertEquals("", conv(""))
        assertEquals("::", conv("::"))
    }

    @Test fun lengthAfterConversion() {
        // 変えると 1 つにつき 1 文字長くなる。知らないコード・コードの中は数えない
        val s = "a :smile: :nope: `:cat:` :cat:"
        assertEquals(conv(s).length, sendLength(s, s.length, isKnown))
        assertEquals(s.length + 2, sendLength(s, s.length, isKnown))
        // 増えても上限に届かないときは、変換前の長さ (上限との比べ方は同じ)
        assertEquals(s.length, sendLength(s, s.length + 10, isKnown))
    }
}
