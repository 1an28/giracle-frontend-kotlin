package com.giracle.android

import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import com.giracle.android.data.MessageParser
import com.giracle.android.data.RawMentionEscape
import com.giracle.android.data.Segment
import com.giracle.android.notify.NotificationActionReceiver
import com.giracle.android.ui.channel.findMentions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 送る本文の素の `@<`・`#<` を偽のメンションにしない (D-123) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawMentionEscapeTest {
    private val id = "0b6f6c2e-1111-4a2b-9c3d-000000000001"
    private val z = "\u200B"

    private fun input(s: String) = RawMentionEscape.escape(s, keepComplete = true)

    @Test fun `入力欄 - 閉じていない素の文字だけ直し、候補で入れたものはそのまま`() {
        assertEquals("@${z}< と #${z}<", input("@< と #<"))
        assertEquals("@${z}<abc と #${z}<abc", input("@<abc と #<abc"))
        assertEquals("a @<$id> b #<$id> c :<smile>", input("a @<$id> b #<$id> c :<smile>"))
        assertEquals("@<$id> @${z}< #<$id>", input("@<$id> @< #<$id>"))
    }

    @Test fun `入力欄 - 入れ子や続けた形でも、閉じたものだけ残る`() {
        assertEquals("@${z}<@<$id>", input("@<@<$id>"))
        assertEquals("@${z}<abc@<$id>", input("@<abc@<$id>"))
        assertEquals("@${z}<>", input("@<>"))
    }

    @Test fun `入力欄 - 絵文字とメッセージへのリンクは変えない、バッククォートの中は直す`() {
        assertEquals(":<smile> &<abc:def>", input(":<smile> &<abc:def>"))
        assertEquals("`@${z}<` と `@<$id>`", input("`@<` と `@<$id>`"))
    }

    @Test fun `絵文字の変換と組み合わせても、どちらの順でも同じ`() {
        val known = { c: String -> c == "smile" }
        val t = "@< :smile: #<$id> #<"
        val a = RawMentionEscape.escape(com.giracle.android.data.convertShortcodes(t, known), keepComplete = true)
        val b = com.giracle.android.data.convertShortcodes(RawMentionEscape.escape(t, keepComplete = true), known)
        assertEquals("@${z}< :<smile> #<$id> #${z}<", a)
        assertEquals(a, b)
    }

    @Test fun `何度通しても同じ・無いときは同じ文字列`() {
        val once = input("@< #<")
        assertEquals(once, input(once))
        val plain = "こんにちは"
        assertTrue(plain === input(plain))
    }

    @Test fun `直した本文は、受け取った側でメンションにも名前の一覧にもならない`() {
        val sent = RawMentionEscape.escape("@<$id> #<$id>", keepComplete = false)
        assertEquals("@${z}<$id> #${z}<$id>", sent)
        assertTrue(MessageParser.parse(sent).none { it is Segment.Mention || it is Segment.ChannelRef })
        assertTrue(!MessageParser.mentions(sent, id))
        assertTrue(findMentions(sent, { "名前" }, { "チャンネル" }).isEmpty())
        // 候補で入れたものは、受け取った側でメンションになる
        val picked = input("こんにちは @<$id>")
        assertTrue(MessageParser.mentions(picked, id))
    }

    @Test fun `通知からの返信 - 閉じていても直す`() {
        val intent = Intent()
        val b = Bundle().apply { putCharSequence(NotificationActionReceiver.KEY_REPLY, "\n  \n@<$id> #<$id> 了解 \n") }
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY).build()), intent, b,
        )
        assertEquals("@${z}<$id> #${z}<$id> 了解", NotificationActionReceiver.replyText(intent))
    }

    @Test fun `通知からの返信 - 返信が無いときは null`() {
        assertEquals(null, NotificationActionReceiver.replyText(Intent()))
    }
}
