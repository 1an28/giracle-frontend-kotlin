package com.giracle.e2e

/**
 * `dumpsys input` から読んだ、権限の確認画面の窓の状態 (#126、D-156)。
 * - [PRESENT]: タップを受け取れる窓が、入力の窓の一覧にある
 * - [ABSENT]: 受け皿 (ActivityRecordInputSink) はあるのに、タップを受け取れる窓が無い。画面の点を押すと、受け皿に捨てられるか、下のアプリに届く
 * - [UNKNOWN]: 読み取れない (一覧が無い、確認画面の窓も受け皿も見つからない)。形が変わったときに、無いと決めつけないため
 */
internal enum class PermissionInputWindow { PRESENT, ABSENT, UNKNOWN }

private const val PERMISSION_ACTIVITY = "GrantPermissionsActivity"
private const val INPUT_SINK = "ActivityRecordInputSink"

/** 1 窓 1 行。例: `      7: name=24a53a8 ActivityRecordInputSink com...GrantPermissionsActivity, id=534, displayId=0, inputConfig=NO_INPUT_CHANNEL | NOT_FOCUSABLE, alpha=1, ...` */
private val WINDOW_LINE = Regex("""^\s*\d+: name=(.*?), id=.*?\binputConfig=([^,]*)""")

/** この印が付いた窓にはタップが届かない */
private val UNTOUCHABLE = setOf("NOT_VISIBLE", "NOT_TOUCHABLE", "NO_INPUT_CHANNEL")

/** 状態と、判断の元にした行 (確認画面の窓と受け皿の名前と inputConfig。ログに出す) */
internal fun readPermissionInputWindow(dump: String): Pair<PermissionInputWindow, String> {
    // 今の状態の後ろに、前に応答が止まったとき (ANR) の古い一覧が続くことがある。混ぜない
    val windows = dump.lineSequence()
        .dropWhile { !it.startsWith("Input Dispatcher State:") }
        .takeWhile { !it.startsWith("Input Dispatcher State at time of last ANR") }
        .mapNotNull { WINDOW_LINE.find(it) }
        .map { it.groupValues[1] to it.groupValues[2].trim() }
        .toList()
    val related = windows.filter { (name, _) -> PERMISSION_ACTIVITY in name }
    val (sinks, dialogs) = related.partition { (name, _) -> INPUT_SINK in name }
    val touchable = dialogs.any { (_, config) -> config.split('|').none { it.trim() in UNTOUCHABLE } }
    val state = when {
        touchable -> PermissionInputWindow.PRESENT
        dialogs.isNotEmpty() || sinks.isNotEmpty() -> PermissionInputWindow.ABSENT
        else -> PermissionInputWindow.UNKNOWN
    }
    val detail = related.joinToString(" / ") { (name, config) -> "${name.replace(Regex("com\\S*/\\S*\\."), "")} [$config]" }
    return state to "windows=${windows.size} $detail".trim()
}
