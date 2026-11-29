package com.giracle.android.ui.common

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * パスワードの入力欄。Compose 1.13 で `PasswordVisualTransformation` が非推奨になったので、
 * 伏せ字専用の `OutlinedSecureTextField` に移した (#167、D-092)。
 *
 * foundation 1.13.0 のソース (BasicSecureTextField.kt) で確かめたこと:
 * - 自動入力 (パスワードマネージャ) 向けに `ContentType.Password` と `password()` の意味付けを付ける。
 *   古いログイン欄も `KeyboardType.Password` から同じ `ContentType.Password` が付いていた
 * - 伏せ字の記号は古い版と同じ `•` (U+2022)。常に 1 行
 * - キーボードはパスワード用 (`KeyboardType.Password`、自動修正なし)。設定のパスワード欄は、これまで普通の文字のキーボードだった
 *
 * 伏せ方は `Hidden` (常に全部伏せる) にして、古い版の動きに合わせる。既定の `System` は端末の
 * 「パスワードを表示する」設定に従い、打った直後の 1 文字を少しのあいだ見せる。
 */
@Composable
internal fun PasswordField(state: TextFieldState, label: String, modifier: Modifier = Modifier, isError: Boolean = false) {
    OutlinedSecureTextField(
        state = state,
        modifier = modifier,
        label = { Text(label) },
        isError = isError,
        textObfuscationMode = TextObfuscationMode.Hidden,
    )
}
