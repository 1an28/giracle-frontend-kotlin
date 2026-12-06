package com.giracle.android.data

/**
 * 送る本文の、利用者が打った素の `@<`・`#<` にゼロ幅空白 (U+200B) を挟んで、偽のメンション・チャンネルへの参照にならないようにする
 * (D-123)。受け取る側 (サーバーの通知・各クライアントの描画) は本文の `@<id>`・`#<id>` をそのままメンションと読むので、
 * 素の文字で打たれた `@<他の人の id>` が、その人への通知になってしまうのを防ぐ。
 *
 * Web 版 (giracle-frontend-solid の GiracleTextinput/pmSchema.ts の serializeInline) と同じく `@<` → `@<ZWSP>`・`#<` → `#<ZWSP>` だけを直し、
 * 絵文字 `:<code>`・メッセージへのリンク `&<ch:msg>` は直さない (Web 版もそうしている。メッセージのリンクは、
 * 「リンクをコピー」で得たものを貼って送るので、直すと使えなくなる)。バッククォートの中も直す (Web 版と同じ。
 * サーバーが本文全体から `@<id>` を探している可能性があり、描画では出ないコードの中でも通知は飛びうるため。サーバーの実装は読んでいない)。
 *
 * アプリの入力欄の本文は、候補から入れたメンション (`@<id>`・`#<id>`) も素の文字と同じ形で持っている (ui/channel/MentionInput.kt)。
 * 両者は見分けられないので、[keepComplete] が true のとき (入力欄) は、`@<id>` の形に閉じているものを候補で入れたものとして残し、
 * 閉じていないもの (`@<` だけ・`@<abc` など) だけを直す。false のとき (通知からの返信。候補が無く、打った文字がすべて素) は、閉じていても直す。
 * 入力欄で `@<id>` を全部手で打ったり貼ったりしたものは、候補で入れたものと区別できないので、メンションとして送る (入力欄にも `@名前` と見える)。
 */
object RawMentionEscape {
    private const val ZWSP = "\u200B"

    /** 後ろに `識別子>` が続く (閉じている) `@<`・`#<` は対象にしない。識別子の文字は入力欄の MENTION_OR_CHANNEL と同じ */
    private val OPEN_ONLY = Regex("""([@#])<(?![a-zA-Z0-9-]+>)""")
    private val ANY = Regex("""([@#])<""")

    fun escape(text: String, keepComplete: Boolean): String {
        if (!text.contains("@<") && !text.contains("#<")) return text
        return (if (keepComplete) OPEN_ONLY else ANY).replace(text, "$1$ZWSP<")
    }
}
