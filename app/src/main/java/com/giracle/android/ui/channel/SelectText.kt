package com.giracle.android.ui.channel

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.DialogProperties
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.common.exposeTestTags

/**
 * 本文 [text] の好きな範囲を選んでコピーする (#305、D-163)。一覧の行は長押しがメニューなので、選ぶのは別の窓でする。
 * 選んだ文字に出るメニューは Android の標準のもの (コピー・すべて選択・翻訳など)。
 * 外を触っても閉じない。選び直そうとして窓の外に触れただけで、選んだものが消えるため
 */
@Composable
internal fun SelectTextDialog(text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.exposeTestTags().testTag(TestTags.SELECT_TEXT),
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("長押しで文字を選ぶ", style = MaterialTheme.typography.titleMedium) },
        text = {
            SelectionContainer(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(text, Modifier.fillMaxWidth().testTag(TestTags.SELECT_TEXT_BODY), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}
