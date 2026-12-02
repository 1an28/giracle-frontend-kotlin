package com.giracle.android.ui.common

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.LocalIndication
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 押した波紋を出し始めるまでの間。一覧をすべらせ始めた指で波紋が光らないようにする (clickable と同じ 100ms) */
private const val PRESS_INDICATION_DELAY_MS = 100L

/**
 * 長押しだけを受ける。見た目と指での操作は `combinedClickable(onClick = {}, onLongClick = …)` と同じ
 * (押した波紋・長押しの振動・すべらせ始めたら取り消し) だが、何もしない「押す」を読み上げ (TalkBack) に出さない (#213、D-108)。
 * 子の文を 1 つに束ねる (clickable と同じ) ので、読み上げは行ごとに 1 項目になる。
 * 読み上げの操作一覧には [onLongClickLabel] の名前で長押しが出る。[enabled] が false なら長押しは何も起こさず、操作一覧にも出さない。
 */
@Composable
fun Modifier.longPressOnly(onLongClickLabel: String, enabled: Boolean = true, onLongClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    val indication = LocalIndication.current
    val action by rememberUpdatedState(onLongClick)
    val on by rememberUpdatedState(enabled)
    return this
        .indication(source, indication)
        .pointerInput(source) {
            detectTapGestures(
                onPress = { offset ->
                    val press = PressInteraction.Press(offset)
                    coroutineScope {
                        val shown = launch { delay(PRESS_INDICATION_DELAY_MS); source.emit(press) }
                        val released = tryAwaitRelease()
                        if (shown.isActive) {
                            // 波紋を出す前に終わった。押して離した (すべらせていない) ときだけ、一瞬の波紋を出す
                            shown.cancel()
                            if (released) { source.emit(press); source.emit(PressInteraction.Release(press)) }
                        } else {
                            source.emit(if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                        }
                    }
                },
                onLongPress = { if (on) { haptic.performHapticFeedback(HapticFeedbackType.LongPress); action() } },
            )
        }
        .semantics(mergeDescendants = true) {
            if (enabled) onLongClick(onLongClickLabel) { action(); true }
        }
}
