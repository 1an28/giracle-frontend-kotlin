package com.giracle.android.ui.channel

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.giracle.android.data.NotifyChoices
import com.giracle.android.data.NotifyLevel
import com.giracle.android.ui.common.TestTags

/** チャンネルの通知を「すべて・自分宛てだけ・ミュート」から選ぶ (D-218) */
@Composable
fun NotifyLevelSection(choices: NotifyChoices, onSelect: (NotifyLevel) -> Unit, onOpenSettings: () -> Unit) {
    Column {
        Text("通知", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        choices.warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        Column(Modifier.selectableGroup()) {
            @Composable
            fun option(level: NotifyLevel, label: String, note: String, enabled: Boolean = true) {
                // 説明も同じ行に入れ、選べない理由が TalkBack で一緒に読まれるようにする
                val gray = MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    Modifier.fillMaxWidth().testTag(TestTags.notifyLevel(level.name))
                        .selectable(selected = choices.selected == level, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(level) })
                        .heightIn(min = 48.dp).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(choices.selected == level, onClick = null, Modifier.padding(horizontal = 14.dp), enabled = enabled)
                    Column(Modifier.weight(1f)) {
                        Text(label, color = if (enabled) MaterialTheme.colorScheme.onSurface else gray)
                        Text(note, style = MaterialTheme.typography.bodySmall, color = gray)
                    }
                }
            }
            option(NotifyLevel.All, "すべて", choices.allNote, enabled = choices.allSelectable)
            option(NotifyLevel.ForMe, "自分宛てだけ", choices.forMeNote)
            option(NotifyLevel.Muted, "ミュート", "メンションと返信も知らせません。ほかの端末と Web 版にも効きます")
        }
        if (choices.showSettings) TextButton(onClick = onOpenSettings, Modifier.testTag(TestTags.NOTIFY_OPEN_SETTINGS)) { Text("全体の通知設定を開く") }
    }
}
