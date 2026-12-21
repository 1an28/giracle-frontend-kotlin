package com.giracle.e2e

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityHierarchyCheckResult
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import java.io.File
import java.util.Locale

/**
 * 画面のアクセシビリティを Accessibility Test Framework (ATF) で調べる (D-143)。
 *
 * Compose の enableAccessibilityChecks と Espresso の AccessibilityChecks は、テストと同じプロセスの画面にしか当たらない。
 * この確認は配布版を別のプロセスから操作するので、ATF を直接使い、UiAutomation から取った画面の要素の木
 * (AccessibilityNodeInfo。TalkBack が見るのと同じもの) と画面写真 (コントラストの確認に使う) を渡す。
 * 調べるのは前面の窓 1 つだけ (キーボードやシステムの窓は入れない)。
 *
 * 結果は「E2E-RESULT a11y variant=... screen=... errors=... warnings=...」と、ERROR・WARNING の 1 件ごとの
 * 「E2E-RESULT a11y_issue ...」の行。e2e-run.sh が CI のログにまとめる。数えるだけで、失敗にはしない
 */
class A11yScan(private val instr: Instrumentation, private val pkg: String, private val outDir: File, private val variant: String) {
    private val checks = AccessibilityCheckPreset.getAccessibilityHierarchyChecksForPreset(AccessibilityCheckPreset.LATEST)
    private val report = File(outDir, "a11y-$variant.txt").apply { writeText("") }

    /** 今の画面を調べる。前面の窓がアプリのものでなければ、調べずに印だけ残す */
    fun scan(screen: String) {
        val t0 = android.os.SystemClock.uptimeMillis()
        val ua = instr.uiAutomation
        val root = ua.rootInActiveWindow
        if (root == null || root.packageName?.toString() != pkg) {
            Log.w(TAG, "E2E-RESULT a11y variant=$variant screen=$screen skipped=true active_pkg=${root?.packageName}")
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
        report.appendText("== $variant $screen\n")
        issues.forEach { r ->
            val line = describe(screen, r)
            Log.i(TAG, "E2E-RESULT a11y_issue $line")
            report.appendText("$line\n")
        }
        val layout = layoutIssues(root)
        layout.forEach { line ->
            Log.i(TAG, "E2E-RESULT a11y_issue variant=$variant screen=$screen $line")
            report.appendText("variant=$variant screen=$screen $line\n")
        }
        // 大きい文字・暗い配色の見た目を後から目で比べられるよう、ATF に渡した画面写真を残す
        shot?.let { b -> runCatching { File(outDir, "a11y-$variant-$screen.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
        Log.i(
            TAG,
            "E2E-RESULT a11y variant=$variant screen=$screen errors=${counts[AccessibilityCheckResultType.ERROR] ?: 0} " +
                "warnings=${counts[AccessibilityCheckResultType.WARNING] ?: 0} infos=${counts[AccessibilityCheckResultType.INFO] ?: 0} " +
                "not_run=${counts[AccessibilityCheckResultType.NOT_RUN] ?: 0} layout=${layout.size} screenshot=${shot != null} " +
                "ms=${android.os.SystemClock.uptimeMillis() - t0}",
        )
        shot?.recycle()
    }

    /**
     * ATF には無い、大きい文字で起きやすい崩れの確認 (この e2e の独自の確認、check=LayoutCheck。D-148)。
     * - OVERLAP: 文字を持つ要素どうしの重なり。祖先と子孫の組 (ボタンとその中の文字など)・入力欄・画面の横の端で切れている要素
     *   (横に流せるタブの列の端など) は数えない。小さい方の面積の 20% 以上が重なる組だけを数える
     * - NARROW: 横に並んだ部品が押し縮められ、2 文字以上の文字が 1 文字ずつ縦に折り返された要素 (改行を含まない、見た目で 2 文字以上の文字で、幅 80dp 未満、高さが幅の 1.4 倍以上。
     *   部品の枠 (チップの余白など) も幅に入るので、縮められた文字だけの幅より緩くしてある)
     * - OFFSCREEN: 画面の横からはみ出した要素
     */
    private fun layoutIssues(root: AccessibilityNodeInfo): List<String> {
        data class T(val node: AccessibilityNodeInfo, val r: Rect, val path: List<Int>, val label: String)
        val texts = mutableListOf<T>()
        fun walk(n: AccessibilityNodeInfo, path: List<Int>) {
            val label = n.text?.toString()
            if (n.isVisibleToUser && !label.isNullOrBlank()) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty) texts += T(n, r, path, label)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, path + i) }
        }
        walk(root, emptyList())
        val width = instr.context.resources.displayMetrics.widthPixels
        val density = instr.context.resources.displayMetrics.density
        fun String.one() = replace("\n", "\\n").replace("\t", " ").take(40)
        fun id(t: T) = t.node.viewIdResourceName ?: "-"
        val out = mutableListOf<String>()
        val edge = { t: T -> t.r.left <= 0 || t.r.right >= width }
        texts.forEach { t ->
            val w = t.r.width() / density
            val singleLine = !t.label.contains('\n') && graphemes(t.label) >= 2
            if (singleLine && !edge(t) && w < 80 && t.r.height() * 10 >= t.r.width() * 14) {
                out += "type=NARROW check=LayoutCheck id=${id(t)} text=${t.label.one()} bounds=${t.r.toShortString()} " +
                    "size=${w.toInt()}x${(t.r.height() / density).toInt()}dp"
            }
            if (t.r.left < 0 || t.r.right > width) {
                out += "type=OFFSCREEN check=LayoutCheck id=${id(t)} text=${t.label.one()} bounds=${t.r.toShortString()} " +
                    "size=${(t.r.width() / density).toInt()}x${(t.r.height() / density).toInt()}dp"
            }
        }
        for (i in texts.indices) for (j in i + 1 until texts.size) {
            val a = texts[i]; val b = texts[j]
            val related = a.path.size <= b.path.size && b.path.subList(0, a.path.size) == a.path ||
                b.path.size <= a.path.size && a.path.subList(0, b.path.size) == b.path
            if (related || a.node.isEditable || b.node.isEditable || edge(a) || edge(b)) continue
            val x = Rect()
            if (!x.setIntersect(a.r, b.r)) continue
            val smaller = minOf(a.r.width() * a.r.height(), b.r.width() * b.r.height())
            if (x.width() * x.height() * 5 < smaller) continue
            out += "type=OVERLAP check=LayoutCheck id=${id(a)}|${id(b)} text=${a.label.one()}|${b.label.one()} " +
                "bounds=${a.r.toShortString()}|${b.r.toShortString()} overlap=${(x.height() / density).toInt()}dp"
        }
        return out
    }

    /** 見た目の文字の数。絵文字の異体字セレクタ (❤️ = 2 つの符号位置) を 1 文字に数える */
    private fun graphemes(s: String): Int {
        val it = java.text.BreakIterator.getCharacterInstance().apply { setText(s) }
        var n = 0
        while (it.next() != java.text.BreakIterator.DONE) n++
        return n
    }

    private fun describe(screen: String, r: AccessibilityHierarchyCheckResult): String {
        val e = r.element
        fun String.one(max: Int = 40) = replace("\n", "\\n").replace("\t", " ").take(max)
        // 短い文には比や重なった文字が入らないので、長い方を出す
        val msg = runCatching { r.getMessage(Locale.ENGLISH).toString() }.getOrDefault("?").one(240)
        val density = instr.context.resources.displayMetrics.density
        val size = e?.boundsInScreen?.let { "${(it.width / density).toInt()}x${(it.height / density).toInt()}dp" } ?: "-"
        return "variant=$variant screen=$screen type=${r.type} check=${r.sourceCheckClass.simpleName} result=${r.resultId} " +
            "id=${e?.resourceName ?: "-"} cls=${e?.className ?: "-"} text=${e?.text?.toString()?.one() ?: "-"} " +
            "desc=${e?.contentDescription?.toString()?.one() ?: "-"} enabled=${e?.isEnabled} bounds=${e?.boundsInScreen?.toShortString() ?: "-"} size=$size msg=$msg"
    }

    companion object {
        private const val TAG = "GiracleE2E"
    }
}
