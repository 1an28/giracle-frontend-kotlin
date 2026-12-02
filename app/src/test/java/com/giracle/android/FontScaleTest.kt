package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.sp
import com.giracle.android.ui.theme.GiracleTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * アプリの「文字の大きさ」を掛けても、端末の非線形の文字の拡大 (Android 14 以降の換算表) が保たれること (#202、D-104)。
 * 期待値は端末が自分の画面で出す値 (端末 2.0 の 22sp = 35dp、端末 1.5 の 22sp = 27dp、端末 1.8 の 22sp = 31.8dp)。線形なら 44dp・33dp・39.6dp
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class FontScaleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** GiracleTheme の中で見える LocalDensity で、22sp が何 dp になるか */
    private fun dp22(appScale: Float): Float {
        var dp = 0f
        rule.setContent { GiracleTheme(fontScale = appScale) { dp = with(LocalDensity.current) { 22.sp.toDp().value } } }
        rule.waitForIdle()
        return dp
    }

    @Test fun deviceScaleTwoWithAppDefault() {
        RuntimeEnvironment.setFontScale(2f)
        val dp = dp22(1f)
        println("FONT-SCALE 端末 2.0 × アプリ 100%: 22sp = ${dp}dp (線形なら 44)")
        assertEquals(35f, dp, 0.6f)
    }

    @Test fun appScaleMultipliesOnTheDeviceTable() {
        // 端末 1.5 × アプリ 1.2 = 1.8 (換算表にある倍率)。線形なら 22 × 1.8 = 39.6dp
        RuntimeEnvironment.setFontScale(1.5f)
        val dp = dp22(1.2f)
        println("FONT-SCALE 端末 1.5 × アプリ 1.2: 22sp = ${dp}dp (線形なら 39.6)")
        assertEquals(31.8f, dp, 0.6f)
        assertTrue("線形に近い値: $dp", dp < 39.6f - 3f)
    }

    @Test fun deviceDefaultIsUntouched() {
        assertEquals(22f, dp22(1f), 0.01f)
    }
}
