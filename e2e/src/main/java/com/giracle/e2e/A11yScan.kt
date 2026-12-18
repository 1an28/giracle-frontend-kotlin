package com.giracle.e2e

import android.app.Instrumentation
import android.graphics.Bitmap
import android.util.Log
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityHierarchyCheckResult
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import java.io.File
import java.util.Locale

/**
 * 画面のアクセシビリティを Accessibility Test Framework (ATF) で調べる (D-142)。
 *
 * Compose の enableAccessibilityChecks と Espresso の AccessibilityChecks は、テストと同じプロセスの画面にしか当たらない。
 * この確認は配布版を別のプロセスから操作するので、ATF を直接使い、UiAutomation から取った画面の要素の木
 * (AccessibilityNodeInfo。TalkBack が見るのと同じもの) と画面写真 (コントラストの確認に使う) を渡す。
 * 調べるのは前面の窓 1 つだけ (キーボードやシステムの窓は入れない)。
 *
 * 結果は「E2E-RESULT a11y screen=... errors=... warnings=...」と、ERROR・WARNING の 1 件ごとの
 * 「E2E-RESULT a11y_issue ...」の行。e2e-run.sh が CI のログにまとめる。数えるだけで、失敗にはしない
 */
class A11yScan(private val instr: Instrumentation, private val pkg: String, private val outDir: File) {
    private val checks = AccessibilityCheckPreset.getAccessibilityHierarchyChecksForPreset(AccessibilityCheckPreset.LATEST)
    private val report = File(outDir, "a11y.txt").apply { writeText("") }

    /** 今の画面を調べる。前面の窓がアプリのものでなければ、調べずに印だけ残す */
    fun scan(screen: String) {
        val t0 = android.os.SystemClock.uptimeMillis()
        val ua = instr.uiAutomation
        val root = ua.rootInActiveWindow
        if (root == null || root.packageName?.toString() != pkg) {
            Log.w(TAG, "E2E-RESULT a11y screen=$screen skipped=true active_pkg=${root?.packageName}")
            return
        }
        val hierarchy = AccessibilityHierarchyAndroid.newBuilder(root, instr.context).build()
        val params = Parameters()
        // ハードウェアの Bitmap は画素を読めないので、読める形に写す
        val shot = ua.takeScreenshot()?.let { it.copy(Bitmap.Config.ARGB_8888, false).also { _ -> it.recycle() } }
        if (shot != null) params.putScreenCapture(BitmapImage(shot))
        val results = checks.flatMap { it.runCheckOnHierarchy(hierarchy, null, params) }
        val counts = results.groupingBy { it.type }.eachCount()
        val issues = results.filter { it.type == AccessibilityCheckResultType.ERROR || it.type == AccessibilityCheckResultType.WARNING }
        report.appendText("== $screen\n")
        issues.forEach { r ->
            val line = describe(screen, r)
            Log.i(TAG, "E2E-RESULT a11y_issue $line")
            report.appendText("$line\n")
        }
        Log.i(
            TAG,
            "E2E-RESULT a11y screen=$screen errors=${counts[AccessibilityCheckResultType.ERROR] ?: 0} " +
                "warnings=${counts[AccessibilityCheckResultType.WARNING] ?: 0} infos=${counts[AccessibilityCheckResultType.INFO] ?: 0} " +
                "not_run=${counts[AccessibilityCheckResultType.NOT_RUN] ?: 0} screenshot=${shot != null} " +
                "ms=${android.os.SystemClock.uptimeMillis() - t0}",
        )
        shot?.recycle()
    }

    private fun describe(screen: String, r: AccessibilityHierarchyCheckResult): String {
        val e = r.element
        fun String.one(max: Int = 40) = replace("\n", "\\n").replace("\t", " ").take(max)
        // 短い文には比や重なった文字が入らないので、長い方を出す
        val msg = runCatching { r.getMessage(Locale.ENGLISH).toString() }.getOrDefault("?").one(240)
        val density = instr.context.resources.displayMetrics.density
        val size = e?.boundsInScreen?.let { "${(it.width / density).toInt()}x${(it.height / density).toInt()}dp" } ?: "-"
        return "screen=$screen type=${r.type} check=${r.sourceCheckClass.simpleName} result=${r.resultId} " +
            "id=${e?.resourceName ?: "-"} cls=${e?.className ?: "-"} text=${e?.text?.toString()?.one() ?: "-"} " +
            "desc=${e?.contentDescription?.toString()?.one() ?: "-"} enabled=${e?.isEnabled} bounds=${e?.boundsInScreen?.toShortString() ?: "-"} size=$size msg=$msg"
    }

    companion object {
        private const val TAG = "GiracleE2E"
    }
}
