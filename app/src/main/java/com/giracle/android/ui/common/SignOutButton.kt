package com.giracle.android.ui.common

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch

/** ログアウトのボタン。まだ送れていない発言があれば、消えることを先に確かめる (D-173) */
@Composable
fun SignOutButton(filled: Boolean = false) {
    val graph = LocalGraph.current
    /** 確かめる窓に出す、送れていない発言の数。0 なら窓を出さない */
    var unsent by remember { mutableIntStateOf(0) }
    // 画面が先に閉じても、ログアウトを途中で止めない (アプリの scope)
    fun signOut() { graph.scope.launch { graph.signOut() } }
    val onClick = { unsent = graph.outbox.items.value.size; if (unsent == 0) signOut() }
    if (filled) Button(onClick) { Text("ログアウト") } else OutlinedButton(onClick) { Text("ログアウト") }
    if (unsent > 0) AlertDialog(
        onDismissRequest = { unsent = 0 },
        title = { Text("送っていない発言があります") },
        text = { Text("送信待ちの発言が $unsent 件あります。ログアウトすると消えます。") },
        confirmButton = { TextButton(onClick = { unsent = 0; signOut() }) { Text("消してログアウト") } },
        dismissButton = { TextButton(onClick = { unsent = 0 }) { Text("やめる") } },
    )
}
