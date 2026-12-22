package com.giracle.android

import com.giracle.android.data.model.Message
import com.giracle.android.ui.channel.isNewLineBelow
import org.junit.Assert.assertEquals
import org.junit.Test

/** 新着線を引く場所 (#287、D-152)。1..100 番のうち 50 番まで既読のチャンネルを、いろいろな範囲で読み込んだとき */
class NewLineTest {
    private fun msg(n: Int, user: String = "other") =
        Message(id = "m$n", channelId = "c", userId = user, createdAt = "2026-12-22T00:%02d:%02d.000Z".format(n / 60, n % 60))
    /** 読み込んだ範囲 (一覧と同じく新しい順) */
    private fun window(from: Int, to: Int) = (to downTo from).map { msg(it) }
    private val read = msg(50).createdAt

    /** 一覧で線が引かれる行の id (その行の下、新しい側に線が出る) */
    private fun lines(list: List<Message>, before: String? = read) =
        list.filterIndexed { i, m -> isNewLineBelow(m, list.getOrNull(i - 1), before, "me") }.map { it.id }

    @Test fun boundaryWhateverIsLoaded() {
        assertEquals("最新まで", listOf("m50"), lines(window(20, 100)))
        assertEquals("開いた直後 (前後 30 件)", listOf("m50"), lines(window(21, 80)))
        assertEquals("上へ読み進めて新しい側を捨てた後", listOf("m50"), lines(window(1, 55)))
        assertEquals("下へ読み進めて古い側を捨てた後", listOf("m50"), lines(window(50, 100)))
    }

    @Test fun noneWhenBoundaryIsOutside() {
        assertEquals("古いメッセージへ跳んだ後・境目ごと新しい側を捨てた後", emptyList<String>(), lines(window(1, 30)))
        assertEquals("新しいメッセージへ跳んだ後・「最新へ」の後", emptyList<String>(), lines(window(70, 100)))
    }

    @Test fun windowEndsAtLastRead() {
        val w = window(20, 50)
        assertEquals("次をまだ読み込んでいない", emptyList<String>(), lines(w))
        assertEquals("次を読み込んだ", listOf("m50"), lines(window(51, 80) + w))
    }

    @Test fun ownMessageIsNotNew() {
        val allRead = window(20, 50)
        assertEquals("送信中の仮のもの", emptyList<String>(), lines(listOf(msg(51, "me").copy(pending = true)) + allRead))
        assertEquals("応答は来たが、既読の時刻が進む前", emptyList<String>(), lines(listOf(msg(51, "me")) + allRead))
        assertEquals("既読の時刻が進んだ後", emptyList<String>(), lines(listOf(msg(51, "me")) + allRead, msg(51).createdAt))
        assertEquals("送った後に届いた他人の発言", listOf("m51"), lines(listOf(msg(52), msg(51, "me")) + allRead, msg(51).createdAt))
    }

    @Test fun sameTimeDrawsOnce() {
        assertEquals(listOf("b"), lines(listOf(msg(51), msg(50).copy(id = "b"), msg(50).copy(id = "a"), msg(49))))
    }

    @Test fun neverReadOrAllRead() {
        assertEquals(emptyList<String>(), lines(window(1, 100), null))
        assertEquals(emptyList<String>(), lines(window(1, 100), ""))
        assertEquals(emptyList<String>(), lines(window(1, 100), msg(100).createdAt))
    }
}
