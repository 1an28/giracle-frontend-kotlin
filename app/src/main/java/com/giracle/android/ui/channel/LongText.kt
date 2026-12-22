package com.giracle.android.ui.channel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLocaleList
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.giracle.android.data.MessageParser
import com.giracle.android.data.model.Message
import com.giracle.android.ui.common.Badge
import com.giracle.android.ui.common.TestTags
import kotlin.math.roundToInt

/** 描いた行数がこれを超えた本文だけを畳む (D-160) */
internal const val LONG_TEXT_MAX_LINES = 24

/** 畳んだときに見せる行数。[LONG_TEXT_MAX_LINES] との差が、「続きを読む」の高さより大きいこと (畳んだほうが高くならないように) */
internal const val LONG_TEXT_SHOWN_LINES = 16

/**
 * 畳むかもしれない本文で、初めに作るリンクと絵文字の画像の数。16 行に収まるふつうの数より多く、上限の長さの本文に入る数 (URL で 80 個ほど) より
 * ずっと少なくする。これより多くが見えていれば、描いた後に残りも作る
 */
private const val LONG_TEXT_LIVE_PARTS = 24

/**
 * 描くと [LONG_TEXT_MAX_LINES] 行を超えるかもしれないか。超えるはずのないふつうの本文を、畳む仕組みに通さないための見積もり。
 * 1 行に 8 文字しか入らない (狭い画面と大きい文字) として数える。畳むかどうかは、描いた行数で決める
 */
internal fun mayBeLong(content: String): Boolean =
    1 + content.count { it == '\n' } + content.length / 8 > LONG_TEXT_MAX_LINES

/** 本文を測った結果。測るときに書き、置くとき・読み上げの情報を作るときに読む。組み立てでは読まない (2 回組み立てないため) */
@Stable
private class LongTextState {
    var result: TextLayoutResult? = null
    var shownHeight = 0

    /** 上限の行数を超えているか */
    var long by mutableStateOf(false)

    /** 見えている本文の終わり (文字の位置)。畳んでいなければ [Int.MAX_VALUE] */
    var shownEnd by mutableIntStateOf(Int.MAX_VALUE)

    /** 見えている所に、作っていない部品 (リンク・絵文字の画像) があるか。あれば全部作る (文字の並びは同じなので、高さは変わらない) */
    var needAllParts by mutableStateOf(false)

    /** 開いたときに本文が何 px 伸びるか。描いたものと同じ条件で、行数の上限だけを外して測る */
    fun growth(locales: LocaleList): Int {
        val input = result?.layoutInput ?: return 0
        val full = TextMeasurer(input.fontFamilyResolver, locales, input.density, input.layoutDirection, cacheSize = 0).measure(
            input.text, input.style, input.overflow, input.softWrap, Int.MAX_VALUE, input.placeholders,
            Constraints(maxWidth = input.constraints.maxWidth),
        )
        return (full.size.height - shownHeight).coerceAtLeast(0)
    }
}

/**
 * とても長いかもしれない本文 ([mayBeLong])。描いた行数が上限を超えたら、行の切れ目で切って「続きを読む」を出す (D-160)。
 * 畳むかは測るときに決まるので、行の高さは初めから正しい (後から変わらない)。
 * 上限の行数までしか組まず、隠れた部分のリンク・絵文字の部品も作らないので、もっと長い本文でも手間は増えにくい
 */
@Composable
internal fun LongMessageText(m: Message, myId: String?, opened: Boolean, cb: MessageCallbacks) {
    val state = remember(m.id) { LongTextState() }
    val locales = LocalLocaleList.current
    val mentioned = myId != null && remember(m.content, myId) { MessageParser.mentions(m.content, myId) }
    Layout(content = {
        MessageText(
            m.content, myId, cb,
            maxLines = if (opened) Int.MAX_VALUE else LONG_TEXT_MAX_LINES,
            onTextLayout = { state.result = it },
            liveLimit = if (opened || state.needAllParts) Int.MAX_VALUE else LONG_TEXT_LIVE_PARTS,
            modifier = Modifier
                // 読み上げも、見えているところまでにする。続きは「続きを読む」で開いてから
                .semantics {
                    val end = state.shownEnd
                    val whole = state.result?.layoutInput?.text
                    if (whole != null && end < whole.length) text = whole.subSequence(0, end)
                }
                // 隠れた行は描かず、その中のリンクも押せないようにする
                .clipToBounds()
                .layout { measurable, constraints ->
                    val p = measurable.measure(constraints)
                    val r = state.result
                    state.long = r != null && if (opened) r.lineCount > LONG_TEXT_MAX_LINES else r.multiParagraph.didExceedMaxLines
                    val folded = state.long && !opened
                    state.shownEnd = if (folded) r!!.getLineEnd(LONG_TEXT_SHOWN_LINES - 1) else Int.MAX_VALUE
                    val idle = r?.layoutInput?.text?.let { it.getStringAnnotations(IDLE_FROM, 0, it.length).firstOrNull()?.start }
                    if (idle != null && idle < state.shownEnd) state.needAllParts = true
                    state.shownHeight = if (folded) r!!.getLineBottom(LONG_TEXT_SHOWN_LINES - 1).roundToInt() else p.height
                    layout(p.width, state.shownHeight) { p.place(0, 0) }
                },
        )
        Text(
            if (opened) "閉じる" else "続きを読む",
            Modifier.testTag(TestTags.expandLongText(m.id))
                .clickable(role = Role.Button) { cb.onExpand(m, !opened, if (opened) 0 else state.growth(locales)) }
                // 「折りたたみ」「展開」の状態を読み上げに出す
                .semantics {
                    if (opened) collapse { cb.onExpand(m, false, 0); true }
                    else expand { cb.onExpand(m, true, state.growth(locales)); true }
                }
                .heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically)
                // 本文と見分けがつくよう地を敷く (リアクションと同じ色。文字の色だけだと、配色によっては本文と同じに見える)
                .clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 12.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelLarge,
        )
        if (mentioned) Badge("@メンション", strong = true)
    }) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val body = measurables[0].measure(loose)
        if (!state.long) return@Layout layout(body.width, body.height) { body.place(0, 0) }
        val button = measurables[1].measure(loose)
        // 自分へのメンションが隠れた部分にあるときだけ、印を出す
        val gap = 12.dp.roundToPx()
        val badge = measurables.getOrNull(2)?.takeIf { state.hiddenMention() }?.measure(loose.copy(maxWidth = (constraints.maxWidth - button.width - gap).coerceAtLeast(0)))
        val width = maxOf(body.width, button.width + (badge?.let { gap + it.width } ?: 0))
        layout(width, body.height + button.height) {
            body.place(0, 0)
            button.place(0, body.height)
            badge?.place(button.width + gap, body.height + (button.height - badge.height) / 2)
        }
    }
}

private fun LongTextState.hiddenMention(): Boolean {
    val whole = result?.layoutInput?.text ?: return false
    if (shownEnd >= whole.length) return false
    return whole.getStringAnnotations(MENTION_ME, shownEnd, whole.length).any { it.start >= shownEnd }
}
