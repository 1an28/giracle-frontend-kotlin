package com.giracle.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalContext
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
