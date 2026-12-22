package com.giracle.android

import com.giracle.android.data.HistoryState
import com.giracle.android.data.model.Message
import com.giracle.android.ui.channel.UnreadTarget
import com.giracle.android.ui.channel.unreadTargetOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** 未読の始まりが、読み込んだ範囲のどこにあるか (D-049・D-150) */
class UnreadTargetTest {
    private fun msg(n: Int) = Message(id = "m$n", channelId = "c", userId = "u", createdAt = "2026-12-21T00:00:%02d.000Z".format(n))
    /** 新しい順 (一覧と同じ) に、[from]..[to] 秒のメッセージ */
    private fun window(from: Int, to: Int, atTop: Boolean = false, atEnd: Boolean = true) =
        HistoryState(messages = (to downTo from).map(::msg), atTop = atTop, atEnd = atEnd, loaded = true)
    private fun t(n: Int) = msg(n).createdAt

    @Test fun inWindow() {
        // 10..30 秒を読み込み、既読は 20 秒まで。未読の始まりは 21 秒 (新しい順で 9 番目)
        assertEquals(UnreadTarget.InWindow(9, "m21"), unreadTargetOf(window(10, 30), t(20), msg(30)))
        // 最新側がまだ読み込まれていないと、先頭に「読み込み中」の行が 1 つある
        assertEquals(UnreadTarget.InWindow(10, "m21"), unreadTargetOf(window(10, 30, atEnd = false), t(20), msg(40)))
    }

    @Test fun olderThanWindow() {
        // 読み込んだものがどれも未読で、さらに古い側がある (通知から新しいメッセージへ飛んだ後など)
        assertEquals(UnreadTarget.Older, unreadTargetOf(window(25, 30), t(20), msg(30)))
        // 履歴の始まりまで読み込んでいれば、いちばん古いものが未読の始まり
        assertEquals(UnreadTarget.InWindow(5, "m25"), unreadTargetOf(window(25, 30, atTop = true), t(20), msg(30)))
    }

    @Test fun newerThanWindow() {
        // 読み込んだものはどれも既読側で、新しい側に未読がある (古いメッセージへ飛んだ後など)
        assertEquals(UnreadTarget.Newer, unreadTargetOf(window(1, 10, atEnd = false), t(20), msg(30)))
        // 新しい側に未読が無い (最後の発言まで既読)
        assertEquals(UnreadTarget.None, unreadTargetOf(window(1, 10, atEnd = false), t(20), msg(20)))
        // 最後の発言が分からない
        assertEquals(UnreadTarget.None, unreadTargetOf(window(1, 10, atEnd = false), t(20), null))
    }

    @Test fun unknownOrNone() {
        // すべて既読
        assertEquals(UnreadTarget.None, unreadTargetOf(window(10, 30), t(30), msg(30)))
        // 開いたことが無い (既読の時刻が無い)
        assertEquals(UnreadTarget.None, unreadTargetOf(window(10, 30), "", msg(30)))
        assertEquals(UnreadTarget.None, unreadTargetOf(window(10, 30), null, msg(30)))
        // キャッシュを出している (切れていた間の投稿が無い。D-047)
        assertEquals(UnreadTarget.None, unreadTargetOf(window(10, 30).copy(fromCache = true), t(20), msg(30)))
        // まだ読み込んでいない
        assertEquals(UnreadTarget.None, unreadTargetOf(HistoryState(), t(20), msg(30)))
    }
}
