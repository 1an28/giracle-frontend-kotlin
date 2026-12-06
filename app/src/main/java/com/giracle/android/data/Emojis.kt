package com.giracle.android.data

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Immutable
data class EmojiEntry(val group: Int, val char: String, val shortcodes: List<String>, val words: String) {
    /** リアクションで送るコード。Web 版 (emoji-picker-element) は shortcodes[0] を送る */
    val code: String get() = shortcodes.first()

    /** 候補の検索に使う語 (ショートコードを `_` で分けたものと説明の語)。初めて検索したときに作る */
    val tokens: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildSet {
            for (c in shortcodes) c.lowercase().split('_').filterTo(this) { it.isNotEmpty() }
            words.lowercase().split(' ').filterTo(this) { it.isNotEmpty() }
        }
    }
}

/** 本文の `:<code>` を解決した結果 (D-095) */
@Immutable
sealed interface InlineEmoji {
    /** カスタム絵文字。[code] はサーバーにあるコード (画像の URL に使う) */
    data class Custom(val code: String) : InlineEmoji
    /** 標準絵文字。[drawable] = この端末のフォントで描けるか */
    data class Unicode(val char: String, val drawable: Boolean) : InlineEmoji
}

/**
 * Unicode 絵文字のデータ。emoji-picker-element-data (emojibase) から作った assets/emoji.tsv を読む。
 * Web 版のリアクションは「ショートコード」(例: thumbsup) で保存されるので、その対応表になる。
 * 起動を遅らせないよう、最初に必要になったときバックグラウンドで読む。
 */
object Emojis {
    private val ready = CompletableDeferred<Data>()
    @Volatile private var data: Data? = null
    private val _loaded = kotlinx.coroutines.flow.MutableStateFlow<Data?>(null)

    /** 読み込みが済んだら値が入る。本文の `:<code>` は読み込み前は素の文字で、読み込み後に絵文字になる (D-095) */
    val loaded: kotlinx.coroutines.flow.StateFlow<Data?> = _loaded

    /** all = この端末のフォントで描ける絵文字だけ (ピッカー用)。byCode = 全件 (表示用の対応表) */
    class Data(val all: List<EmojiEntry>, val byCode: Map<String, EmojiEntry>, val drawable: Set<String>)

    val groupNames = listOf("顔", "人", "肌", "動物", "食べ物", "旅行", "活動", "物", "記号", "旗")

    fun preload(context: Context, scope: CoroutineScope) {
        if (data != null || ready.isCompleted) return
        scope.launch(Dispatchers.IO) {
            val paint = android.graphics.Paint()
            context.assets.open("emoji.tsv").bufferedReader().useLines { lines ->
                // 端末のフォントが古いと新しい絵文字が □ になるため、描けるものだけをピッカーに出す
                install(lines) { runCatching { paint.hasGlyph(it) }.getOrDefault(true) }
            }
        }
    }

    /** emoji.tsv の行から表を作って入れる。[hasGlyph] = この端末で描けるか (テストでは端末のフォントが無いので差し替える) */
    internal fun install(lines: Sequence<String>, hasGlyph: (String) -> Boolean) {
        val list = ArrayList<EmojiEntry>(2000)
        val map = HashMap<String, EmojiEntry>(4000)
        for (line in lines) {
            val p = line.split('\t')
            if (p.size < 3) continue
            val e = EmojiEntry(p[0].toIntOrNull() ?: 0, p[1], p[2].split(','), p.getOrElse(3) { "" })
            list += e
            for (c in e.shortcodes) map.putIfAbsent(c, e)
        }
        val ok = list.filter { hasGlyph(it.char) }
        val d = Data(ok, map, ok.mapTo(HashSet()) { it.char })
        data = d
        ready.complete(d)
        _loaded.value = d
    }

    /** 読み込み済みなら即座に返す (未読み込みなら null) */
    fun now(): Data? = data

    suspend fun await(): Data = ready.await()

    /** ショートコード → 絵文字文字。未知なら null (カスタム絵文字の可能性) */
    fun unicodeOf(code: String): String? = data?.byCode?.get(code)?.char

    /**
     * 本文の `:<code>` の標準絵文字を引く (D-095)。Web 版 (emoji-picker-element の getEmojiByShortcode) と同じく大文字・小文字は区別しない。
     * emojibase のショートコードは小文字だけなので、小文字にして引く
     */
    fun byShortcode(code: String): EmojiEntry? = data?.byCode?.let { it[code] ?: it[code.lowercase()] }

    /**
     * 本文の `:<code>` が何を指すか (D-095)。Web 版 (emoji-picker-element の getEmojiByShortcode) と同じく、
     * カスタム絵文字を先に見て、無ければ標準絵文字。大文字・小文字は区別しない。どちらでもなければ null (素の文字で出す)。
     * [customs] は、小文字にしたコード → サーバーのコード ([customIndex] で作る)
     */
    fun resolve(code: String, customs: Map<String, String>): InlineEmoji? {
        customs[code.lowercase()]?.let { return InlineEmoji.Custom(it) }
        val e = byShortcode(code) ?: return null
        return InlineEmoji.Unicode(e.char, canDraw(e.char))
    }

    /** カスタム絵文字のコードを、大文字・小文字を区別せずに引ける形にする。同じコードが並んだら先のものを使う (Web 版と同じ) */
    fun customIndex(codes: Iterable<String>): Map<String, String> {
        val m = HashMap<String, String>()
        for (c in codes) m.putIfAbsent(c.lowercase(), c)
        return m
    }

    /**
     * 入力欄の候補に出す標準絵文字 (D-095)。Web 版 (emoji-picker-element の getEmojiBySearchQuery) に近づける:
     * [query] を `_` で語に分け、最後の語は語の先頭が合えばよく、それ以外の語はどれかの語と同じであること。
     * 語は、ショートコードを `_` で分けたものと、説明の語 (英語・日本語)。並びは emojibase の順 (Web 版と同じ)
     */
    fun suggest(query: String, limit: Int): List<EmojiEntry> {
        val d = data ?: return emptyList()
        val tokens = query.lowercase().split('_', ' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val exact = tokens.dropLast(1)
        val last = tokens.last()
        val out = ArrayList<EmojiEntry>(minOf(limit, 64))
        for (e in d.all) {
            val words = e.tokens
            if (exact.all { it in words } && words.any { it.startsWith(last) }) {
                out += e
                if (out.size >= limit) break
            }
        }
        return out
    }

    /** この端末で描ける絵文字か */
    fun canDraw(char: String): Boolean = data?.drawable?.contains(char) ?: true

    fun search(query: String, limit: Int = 200): List<EmojiEntry> {
        val d = data ?: return emptyList()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return d.all
        return d.all.asSequence().filter { e -> e.shortcodes.any { it.contains(q) } || e.words.contains(q) }.take(limit).toList()
    }
}
