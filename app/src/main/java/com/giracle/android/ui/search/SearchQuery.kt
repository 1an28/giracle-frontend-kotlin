package com.giracle.android.ui.search

import com.giracle.android.data.MessageParser
import com.giracle.android.data.model.Message
import com.giracle.android.data.net.GiracleApi

/** アプリで絞る検索で、1 回に続けて取るページ数の上限 (1 ページ 30 件)。続きはボタンで探す (D-217) */
internal const val SEARCH_SCAN_PAGES = 20

/** アプリで絞る検索で、これだけ見つかったら、上限の前でも止める。画面の 1 枚分ほど */
internal const val SEARCH_SCAN_ENOUGH = 10

private val SPACES = Regex("""[\s\p{Z}]+""")

/** 打たれた文を、空白 (全角も) で語に分ける。大文字と小文字だけが違う語は、サーバーでは同じなので 1 つにする */
internal fun searchWords(text: String): List<String> =
    text.split(SPACES).filter { it.isNotEmpty() }.distinctBy { w -> String(CharArray(w.length) { w[it].asciiLower() }) }

/**
 * 検索の条件 (同じ条件か比べるため)。[words] を全部含む発言を探す。
 *
 * サーバーは、送られた文字列をまるごと 1 つの語として探し、添付・URL の有無を付けると必ず失敗する (backend `1bf0ee6`、S-15)。
 * そこで、サーバーには語を 1 つだけ送り、残りの条件は応答を見てアプリで絞る (D-217)。
 * サーバーが直ったら、[fetch] で条件を渡し、[matches] と [filtersHere] からその条件を外す
 */
internal data class SearchQuery(val words: List<String>, val channelId: String?, val userId: String?, val hasUrl: Boolean, val hasFile: Boolean, val asc: Boolean) {
    /** サーバーに送る語。長い語ほど当たりが少ないとみて、いちばん長いものにする。語が無く「URL あり」だけなら、URL に必ず入る文字で探す */
    val sentWord: String? = words.maxByOrNull { it.length } ?: if (hasUrl) "://" else null

    /** 応答をアプリで絞るか。絞らなければ、サーバーの 1 ページをそのまま出す */
    val filtersHere: Boolean = words.size > 1 || hasUrl || hasFile

    /** サーバーから届いた発言が、送っていない条件にも合うか */
    fun matches(m: Message): Boolean =
        words.all { it == sentWord || m.content.indexOfLikeServer(it, 0) >= 0 } &&
            (!hasFile || m.files.isNotEmpty()) &&
            // プレビューはサーバーが取れたときだけ付くので、本文の URL も見る
            (!hasUrl || m.urlPreviews.isNotEmpty() || MessageParser.URL.containsMatchIn(m.content))

    /** [page] ページ目 (絞る前)。[scan] は、絞るために続けて取る 2 ページ目から */
    suspend fun fetch(api: GiracleApi, page: Int, scan: Boolean): List<Message> =
        api.search(sentWord, channelId, userId, null, null, page, if (asc) "asc" else "desc", scan)
}
