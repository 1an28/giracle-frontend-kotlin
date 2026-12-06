package com.giracle.android

import com.giracle.android.data.trimSendBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 送る前に本文の前後を詰める規則 (D-125) */
class SendBodyTest {
    @Test fun `末尾の改行と空白は削る`() {
        assertEquals("こんにちは", trimSendBody("こんにちは\n"))
        assertEquals("こんにちは", trimSendBody("こんにちは  \n \n\t"))
        assertEquals("こんにちは", trimSendBody("こんにちは　")) // 全角空白
    }

    @Test fun `先頭の空行は削り、最初の行の字下げは残す`() {
        assertEquals("abc", trimSendBody("\n\nabc"))
        assertEquals("    val x = 1\n    val y = 2", trimSendBody("\n  \n    val x = 1\n    val y = 2\n"))
        assertEquals("  字下げ", trimSendBody("  字下げ"))
    }

    @Test fun `間の空行と空白は触らない`() {
        assertEquals("a\n\n\n  b", trimSendBody("a\n\n\n  b"))
    }

    @Test fun `空白と改行だけなら空にする`() {
        assertEquals("", trimSendBody(""))
        assertEquals("", trimSendBody(" \n\t　\n"))
    }

    @Test fun `ゼロ幅空白は空白に数えない`() {
        assertEquals("​", trimSendBody("\n​\n"))
    }

    @Test fun `削るものが無ければ同じ文字列を返す`() {
        val s = "  そのまま"
        assertSame(s, trimSendBody(s))
    }
}
