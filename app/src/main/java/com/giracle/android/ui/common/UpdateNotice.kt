package com.giracle.android.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.giracle.android.data.NewVersion
import com.giracle.android.ui.settings.SwitchRow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** リリースのページをブラウザで開く。ブラウザが無い端末では落とさずに知らせる (#147) */
fun openReleasePage(ctx: Context, url: String?) {
    if (url == null) return
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        ctx.toast("ページを開けるアプリがありません: $url")
    } catch (_: SecurityException) {
        ctx.toast("ページを開けませんでした: $url")
    }
}

/**
 * 描画テスト用: null でなければ、状態 (`graph.updates`) を読まずにこの版の知らせを出す。
 * debug ビルドでは新しい版の確認そのものが無効で、知らせの状態を外から入れる口が無いため (D-146)
 */
val LocalUpdateNoticePreview = staticCompositionLocalOf<NewVersion?> { null }

/**
 * 今出す新しい版の知らせ (出さないなら null。D-146)。値は返す State を読んだところでだけ読まれ、
 * 出す版が変わったときだけ読んだところが描き直される (確認の状態や設定が変わるたびではない)
 */
@Composable
fun rememberUpdateNotice(): State<NewVersion?> {
    val preview = LocalUpdateNoticePreview.current
    if (preview != null) return remember(preview) { mutableStateOf(preview) }
    val graph = LocalGraph.current
    val updates = graph.updates
    if (!updates.available) return remember { mutableStateOf(null) }
    val s = updates.state.collectAsStateWithLifecycle()
    val settings = graph.prefs.settings.collectAsStateWithLifecycle()
    return remember(updates) { derivedStateOf { updates.noticeFor(s.value, settings.value.checkUpdates) } }
}

/**
 * 新しい版の知らせ (Root がどの画面でも一番上に出す。#282、D-146)。見た目だけで状態を持たない。
 * 押すとリリースのページを開き、× でその版の知らせを閉じる。灰色の画面の中で目に入るよう、地は tertiary (青) にする。
 * 文字とアイコンは onTertiary (WCAG の対比は明 5.17・暗 6.97。D-146)
 */
@Composable
fun UpdateNoticeBar(
    v: NewVersion,
    tag: String,
    dismissTag: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    windowInsets: WindowInsets = WindowInsets(0),
) {
    val bg = MaterialTheme.colorScheme.tertiary
    val fg = MaterialTheme.colorScheme.onTertiary
    Row(
        // 画面の一番上に置くときは、状態バーの裏まで地を敷き、文字はその下から (windowInsets)
        Modifier.fillMaxWidth().background(bg)
            .windowInsetsPadding(windowInsets)
            .testTag(tag)
            .clickable(enabled = v.htmlUrl != null, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Refresh, null, Modifier.size(20.dp), tint = fg)
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 6.dp)) {
            Text(
                "新しい版 v${v.version} があります",
                style = MaterialTheme.typography.bodyMedium, color = fg, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (v.htmlUrl != null) {
                Text(
                    "押すとリリースのページを開きます",
                    style = MaterialTheme.typography.bodySmall, color = fg,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.testTag(dismissTag)) {
            Icon(Icons.Default.Close, "この版の知らせを閉じる", tint = fg)
        }
    }
}

private val checkedFmt = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
private fun checkedTime(ms: Long): String = checkedFmt.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** 設定の「このアプリ」の、版と新しい版の確認 (#147、D-086) */
@Composable
fun UpdateSettingsSection(currentVersion: String) {
    val graph = LocalGraph.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates = graph.updates
    val s by updates.state.collectAsStateWithLifecycle()
    val checking by updates.checking.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    Text("アプリ: Giracle Native $currentVersion", style = MaterialTheme.typography.bodySmall)
    if (!updates.available) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val newer = updates.newVersion(s)
        val status = when {
            newer != null -> "新しい版 v${newer.version} があります (押すとリリースのページを開きます)"
            s.checkedAt <= 0L -> "新しい版はまだ確かめていません"
            s.lastOk -> "最新です (最後に確かめた: ${checkedTime(s.checkedAt)})"
            else -> "確かめられませんでした (${checkedTime(s.checkedAt)})"
        }
        Text(
            status,
            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TestTags.SETTINGS_UPDATE_STATUS)
                .then(if (newer?.htmlUrl != null) Modifier.clickable { openReleasePage(ctx, newer.htmlUrl) } else Modifier)
                .padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = if (newer != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            enabled = !checking,
            onClick = { scope.launch { updates.checkNow() } },
            modifier = Modifier.testTag(TestTags.SETTINGS_UPDATE_CHECK_NOW),
        ) { Text(if (checking) "確かめています…" else "今すぐ確かめる") }
    }
    SwitchRow(
        "新しい版を確かめる", settings.checkUpdates,
        "1 日に 1 回ほど、新しい版があるかを GitHub に問い合わせ、あればアプリの画面の上に知らせます。" +
            "GitHub には、この端末の IP アドレスと問い合わせた時刻が伝わります",
        tag = TestTags.SETTINGS_CHECK_UPDATES,
    ) { v ->
        graph.prefs.updateSettings { it.copy(checkUpdates = v) }
        if (v) updates.onForeground() // 間隔が空いていれば、すぐ確かめる
    }
}
