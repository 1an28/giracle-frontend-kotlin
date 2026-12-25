package com.giracle.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * サーバーにある値 [base] を直す入力欄の文字 (D-159)。打つまでは [base] に従い、打った後は、[base] が変わっても打った文字を残す。
 * 打った文字は、画面の作り直し (配色・文字の大きさの変更、アプリが終わらされた後) でも残る。端末に残るので、パスワードなどには使わない
 */
@Composable
fun rememberEditedText(base: String): MutableState<String> {
    val edited = rememberSaveable { mutableStateOf<String?>(null) }
    val current = rememberUpdatedState(base)
    // 保存されて同じになったら、また [base] に従う
    LaunchedEffect(base, edited.value) { if (edited.value == base) edited.value = null }
    return remember(edited) {
        object : MutableState<String> {
            override var value: String
                get() = edited.value ?: current.value
                set(v) { edited.value = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
}

/** サーバーが受け付ける長さの上限 (backend の `Consts.ts` と各 `*.module.ts`)。超えると、理由の無い 500 で断られる (D-192) */
object Limits {
    /** ユーザー・チャンネル・ロール・セッションの名前 */
    const val NAME = 64
    const val BOT_NAME = 32
    /** 自己紹介と、Bot の紹介文 */
    const val INTRO = 128
    /** Bot の一覧の絞り込みの語 */
    const val BOT_QUERY = 100
    const val INVITE_USES = 9999

    /** サーバーと同じく UTF-16 の長さで数える (絵文字は 1 つで 2 文字以上になる) */
    fun fits(sent: String, max: Int) = sent.length <= max
}

/**
 * 長さに上限のある入力欄 (D-192)。超えた分も打て・貼れて、何文字まで減らせばよいかを欄の下に出す。押せなくするのは呼び出し側。
 * [sent] はサーバーに送る形 (前後の空白を除くなら、除いたもの)
 */
@Composable
fun LimitedTextField(
    value: String, onValueChange: (String) -> Unit, max: Int, modifier: Modifier = Modifier,
    sent: String = value, label: String? = null, singleLine: Boolean = true, enabled: Boolean = true,
) {
    val problem = if (Limits.fits(sent, max)) null else "$max 文字までです (今は ${sent.length} 文字)"
    OutlinedTextField(
        value, onValueChange, modifier.semantics { problem?.let { error(it) } }, enabled = enabled, singleLine = singleLine,
        label = label?.let { { Text(it) } }, isError = problem != null, supportingText = problem?.let { { Text(it) } },
    )
}

/**
 * 入力欄のあるダイアログ。[submit] が成功するまで閉じず、失敗したら打った文字を残して押し直せるようにする (D-159)。
 * [submit] は、閉じても続くよう画面の [scope] で動かす。待つ間に閉じて開き直したダイアログは、前の応答では閉じない
 */
@Composable
fun <T> FormDialog(
    title: String, confirmLabel: String, canSubmit: Boolean, scope: CoroutineScope,
    submit: suspend () -> T, onDone: (T) -> Unit, onDismiss: () -> Unit,
    fields: @Composable ColumnScope.() -> Unit,
) {
    val ctx = LocalContext.current
    var sending by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { open = false } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = fields) },
        confirmButton = {
            TextButton(enabled = canSubmit && !sending, onClick = {
                sending = true
                scope.launch {
                    val result = try {
                        submit()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ctx.toast(e.userMessage())
                        sending = false
                        return@launch
                    }
                    if (open) onDismiss()
                    onDone(result)
                }
            }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}
