package com.giracle.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp

// Material3 1.5 で、headlineContent を取る ListItem が非推奨になった (#167)。
// 移した先の ListItem は新しい仕様で、角が 4dp 丸く、先頭の中身と見出しの間が 12dp (古い版は角なし・16dp)。
// 見た目を変えないため、古い版に合わせる (D-092)。値は material3 1.5.0 のソース (ListTokens・ListItem.kt) で確かめた。

/** 古い ListItem と同じ角なしの形。クリックは呼び出し側の Modifier.clickable で受けるので、押したときの形の変化は起きない */
@Composable
internal fun legacyListItemShapes(): ListItemShapes = ListItemDefaults.shapes(shape = RectangleShape)

/** 先頭の中身と見出しの間を、古い ListItem と同じ 16dp にする (新しい版の 12dp に 4dp 足す) */
@Composable
internal fun LegacyListLeading(content: @Composable () -> Unit) {
    Box(Modifier.padding(end = 4.dp)) { content() }
}
