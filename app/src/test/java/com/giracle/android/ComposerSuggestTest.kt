package com.giracle.android

import androidx.compose.ui.text.TextRange
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.CustomEmoji
import com.giracle.android.ui.channel.SuggestKind
import com.giracle.android.ui.channel.SuggestQuery
import com.giracle.android.ui.channel.filterChannels
import com.giracle.android.ui.channel.filterEmojiCodes
import com.giracle.android.ui.channel.findEmojiCandidates
import com.giracle.android.ui.channel.EmojiCandidate
import com.giracle.android.ui.channel.MAX_EMOJI_CANDIDATES
import com.giracle.android.data.EmojiEntry
import com.giracle.android.ui.channel.suggestQueryAt
import com.giracle.android.ui.channel.suggestToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 入力欄の候補 (`@`・`#`・`:`) の語の見つけ方。Web 版 GiracleTextinput の getTriggerQuery と同じ決まり (D-088) */
class ComposerSuggestTest {
    private fun at(text: String, cursor: Int = text.length) = suggestQueryAt(text, TextRange(cursor))

    @Test fun user() {
        assertEquals(SuggestQuery(SuggestKind.USER, 0, "ab"), at("@ab"))
        assertEquals(SuggestQuery(SuggestKind.USER, 3, "x"), at("hi @x"))
        // `@` だけでも出す (Web 版と同じ)
        assertEquals(SuggestQuery(SuggestKind.USER, 3, ""), at("hi @"))
        assertNull(at("mail@x"))
        assertNull(at("@a b"))
        // 日本語の直後は出す
        assertEquals(SuggestQuery(SuggestKind.USER, 5, "田中"), at("こんにちは@田中"))
    }

    @Test fun channel() {
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 0, "gen"), at("#gen"))
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 5, "一般"), at("こんにちは#一般"))
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 3, ""), at("見て #"))
        assertNull(at("issue#12"))
        // 確定済みの `#<id>` は対象外
        assertNull(at("#<abc>"))
        // 全角の空白で切る
        assertNull(at("#一般　です"))
    }

    @Test fun emoji() {
        assertEquals(SuggestQuery(SuggestKind.EMOJI, 3, "sm"), at("hi :sm"))
        assertEquals(SuggestQuery(SuggestKind.EMOJI, 5, "code"), at("こんにちは:code"))
        // 2 文字打つまでは出さない (「注意:」で候補が開かないように)
        assertNull(at(":"))
        assertNull(at("注意:"))
        assertNull(at("hi :s"))
        // 時刻・URL・確定済みの `:code:` の後ろのコロンは出さない
        assertNull(at("12:30"))
        assertNull(at("https://"))
        assertNull(at("見て :smile:"))
        // コードに使えない文字が入ったら出さない
        assertNull(at(":あ"))
    }

    @Test fun nearestTriggerWins() {
        assertEquals(SuggestQuery(SuggestKind.EMOJI, 4, "xy"), at("@ab :xy"))
        // 確定済みメンションの直後の `#` (Web 版ではチップの直後に当たる)
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 6, "g"), at("@<abc>#g"))
    }

    @Test fun cursorAndLines() {
        // カーソルの後ろは見ない
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 0, "ge"), at("#gen", 3))
        // 選択しているときは出さない
        assertNull(suggestQueryAt("#gen", TextRange(1, 4)))
        // 行をまたがない
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 4, "b"), at("abc\n#b"))
        assertNull(at("#a\nb"))
        // 128 文字より長い語は出さない (窓の先頭で切れる)
        assertNull(at("#" + "a".repeat(200)))
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 1, "a".repeat(100)), at(" #" + "a".repeat(100)))
        // 窓のちょうど手前が改行なら、行の始まりとして扱う
        assertEquals(SuggestQuery(SuggestKind.CHANNEL, 201, "a".repeat(127)), at("x".repeat(200) + "\n#" + "a".repeat(127)))
        assertNull(at("x".repeat(200) + " #" + "a".repeat(127)))
        assertNull(at(""))
    }

    @Test fun filters() {
        val chs = listOf(Channel("1", "雑談-general"), Channel("2", "General"), Channel("3", "random"))
        assertEquals(listOf("2", "1"), filterChannels(chs, "gen").map { it.id })
        assertEquals(listOf("1", "2", "3"), filterChannels(chs, "").map { it.id })
        val emojis = listOf(CustomEmoji(code = "party_parrot"), CustomEmoji(code = "Parrot"), CustomEmoji(code = "cat"))
        assertEquals(listOf("Parrot", "party_parrot"), filterEmojiCodes(emojis, "parrot"))
        assertEquals(emptyList<String>(), filterEmojiCodes(emojis, "dog"))
    }

    @Test fun tokens() {
        assertEquals("@<u1> ", suggestToken(SuggestKind.USER, "u1"))
        assertEquals("#<c1> ", suggestToken(SuggestKind.CHANNEL, "c1"))
        assertEquals(":<cat> ", suggestToken(SuggestKind.EMOJI, "cat"))
    }

    @Test fun emojiCandidatesCustomFirst() {
        val customs = listOf(CustomEmoji(code = "smile"), CustomEmoji(code = "smiley_cat2"), CustomEmoji(code = "bad.code"))
        val std = listOf(
            EmojiEntry(0, "😄", listOf("grinning_face_with_closed_eyes", "smile"), ""),
            EmojiEntry(0, "😃", listOf("grinning_face_with_big_eyes", "smiley"), ""),
            EmojiEntry(0, "😄", listOf("SMILE"), ""),
        )
        val got = findEmojiCandidates(customs, "smile") { _, _ -> std }
        // カスタムが先。標準は最初のショートコード。同じコード (大文字・小文字は区別しない) はカスタムを残す
        assertEquals(
            listOf(
                EmojiCandidate("smile"), EmojiCandidate("smiley_cat2"),
                EmojiCandidate("grinning_face_with_closed_eyes", "😄"), EmojiCandidate("grinning_face_with_big_eyes", "😃"),
            ),
            got,
        )
    }

    @Test fun emojiCandidatesLimit() {
        val customs = (1..20).map { CustomEmoji(code = "c$it") }
        val std = (1..40).map { EmojiEntry(0, "x$it", listOf("s$it"), "") }
        val got = findEmojiCandidates(customs, "c") { _, _ -> std }
        assertEquals(MAX_EMOJI_CANDIDATES, got.size)
        assertEquals("c1", got.first().code)
        assertEquals("s10", got.last().code)
    }
}
