package com.giracle.android

import com.giracle.android.data.Emojis
import com.giracle.android.data.InlineEmoji
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/** 本文の `:<code>` の解決と、標準絵文字の候補 (D-095)。表はアプリに入れている emoji.tsv をそのまま読む */
class EmojisTest {
    companion object {
        @BeforeClass @JvmStatic fun load() {
            val f = listOf(File("src/main/assets/emoji.tsv"), File("app/src/main/assets/emoji.tsv")).first { it.exists() }
            f.bufferedReader().useLines { Emojis.install(it) { true } }
        }
    }

    @Test fun resolveCustomFirst() {
        val customs = Emojis.customIndex(listOf("Smile", "parrot"))
        // カスタム絵文字が先 (Web 版の getEmojiByShortcode と同じ)。大文字・小文字は区別しない
        assertEquals(InlineEmoji.Custom("Smile"), Emojis.resolve("smile", customs))
        assertEquals(InlineEmoji.Custom("parrot"), Emojis.resolve("PARROT", customs))
        assertEquals(InlineEmoji.Unicode("😄", true), Emojis.resolve("smile", emptyMap()))
        assertEquals(InlineEmoji.Unicode("👍️", true), Emojis.resolve("+1", emptyMap()))
        assertEquals(InlineEmoji.Unicode("😄", true), Emojis.resolve("Smile", emptyMap()))
        assertNull(Emojis.resolve("no_such_emoji_xyz", customs))
    }

    @Test fun suggestPrefixOfWords() {
        val got = Emojis.suggest("smil", 30).map { it.char }
        assertTrue(got.toString(), "😄" in got && "😀" in got)
        // 語の途中は合わない (Web 版と同じく語の先頭で合わせる)
        assertTrue(Emojis.suggest("mile", 30).none { it.char == "😄" })
        // `_` で区切った前の語は完全一致、最後の語は先頭一致
        val two = Emojis.suggest("thumbs_u", 30).map { it.char }
        assertTrue(two.toString(), "👍️" in two)
        assertEquals(30, Emojis.suggest("face", 30).size)
        assertEquals(emptyList<Any>(), Emojis.suggest("_", 30))
    }
}
