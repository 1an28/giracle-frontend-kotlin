package com.giracle.android

import com.giracle.android.data.MessageParser
import com.giracle.android.data.Segment
import com.giracle.android.data.net.Endpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageParserTest {
    private val uid = "071252d8-742a-4b42-b112-89bc2631cdc3"
    private val cid = "c56a341a-f3e2-4f72-a23a-3ae301cf448a"

    @Test fun plainText() {
        assertEquals(listOf(Segment.Text("こんにちは")), MessageParser.parse("こんにちは"))
    }

    @Test fun allKinds() {
        val s = MessageParser.parse("hi @<$uid> see https://example.com/a?b=1 in #<$cid> and &<$cid:$uid> `code`")
        assertEquals(
            listOf(
                Segment.Text("hi "), Segment.Mention(uid), Segment.Text(" see "), Segment.Link("https://example.com/a?b=1"),
                Segment.Text(" in "), Segment.ChannelRef(cid), Segment.Text(" and "), Segment.MessageLink(cid, uid),
                Segment.Text(" "), Segment.Code("code"),
            ),
            s,
        )
    }

    /** 前後が日本語でも URL だけを拾う (D-169)。端末の正規表現 (ICU) では意味が違うことがあるので、同じことを e2e でも見る */
    @Test fun urlNextToJapanese() {
        for ((before, after) in listOf("詳細は" to "を見て", "リンクー" to "、次", "資料" to "。", "「" to "」", "（" to "）", "→" to "　次"))
            assertEquals(listOf(Segment.Text(before), Segment.Link("https://example.com/a?b=1"), Segment.Text(after)), MessageParser.parse("${before}https://example.com/a?b=1$after"))
        for (s in listOf("abchttps://example.com", "1https://example.com", "_https://example.com")) assertEquals(listOf(Segment.Text(s)), MessageParser.parse(s))
    }

    @Test fun emoji() {
        // Web 版の emojiPattern と同じ: `:<code>`。コードは英数字と `_+-` (D-095)
        assertEquals(
            listOf(Segment.Text("やあ "), Segment.Emoji("smile"), Segment.Emoji("+1"), Segment.Text(" "), Segment.Emoji("party_parrot")),
            MessageParser.parse("やあ :<smile>:<+1> :<party_parrot>"),
        )
        // 使えない文字を含むものは素の文字
        assertEquals(listOf(Segment.Text(":<a.b> :<> :smile:")), MessageParser.parse(":<a.b> :<> :smile:"))
        // インラインコードの中は絵文字にしない (Web 版と同じく、先に始まる方が勝つ)
        assertEquals(listOf(Segment.Code("x :<smile>")), MessageParser.parse("`x :<smile>`"))
        // メンションと続いても分かれる
        assertEquals(listOf(Segment.Mention(uid), Segment.Emoji("cat")), MessageParser.parse("@<$uid>:<cat>"))
    }

    @Test fun endpointProduction() {
        val e = Endpoint.parse("chat.example.com")!!
        assertEquals("https://chat.example.com/api/", e.apiBase.toString())
        assertEquals(listOf("wss://chat.example.com/api/ws", "wss://chat.example.com/ws"), e.wsUrls)
        assertEquals("https://chat.example.com", e.originHeader)
    }

    @Test fun endpointFlutterStyleAndPort() {
        val e = Endpoint.parse("http://192.168.0.5:3333/api/")!!
        assertEquals("http://192.168.0.5:3333/api/", e.apiBase.toString())
        assertEquals(listOf("ws://192.168.0.5:3333/api/ws", "ws://192.168.0.5:3333/ws"), e.wsUrls)
        assertEquals("http://192.168.0.5:3333", e.originHeader)
        val d = Endpoint.parse("http://localhost:3000", direct = true)!!
        assertEquals("http://localhost:3000/", d.apiBase.toString())
        assertEquals("直接つなぐときはバックエンドの /ws だけ", listOf("ws://localhost:3000/ws"), d.wsUrls)
    }
}
