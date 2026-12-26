package com.giracle.android.ui.common

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/**
 * 退出の確かめの本文。退出はシステムメッセージで他の人に見え、閲覧ロールが限られたチャンネルは、
 * ロールが無いと自分では参加し直せない (backend の CheckChannelVisibility。D-154)
 */
const val LEAVE_CHANNEL_NOTE = "退出したことは、このチャンネルのメッセージに表示されます。閲覧できるロールが限られたチャンネルは、自分では戻れないことがあります。"

/** 複数の画面にある操作の、失敗の知らせ ([Act]) */
const val JOIN_FAILED = "参加できませんでした"
const val LEAVE_FAILED = "退出できませんでした"
const val MUTE_FAILED = "ミュートを変えられませんでした"

/** 押し間違いを戻せない操作の確かめ (D-154)。赤い [confirmLabel] を押して初めて [onConfirm] を呼ぶ */
@Composable
fun ConfirmDialog(title: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit, text: String? = null) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = text?.let { { Text(it) } },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }, modifier = Modifier.testTag(TestTags.CONFIRM_OK)) {
                Text(confirmLabel, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag(TestTags.CONFIRM_CANCEL)) { Text("キャンセル") } },
    )
}
