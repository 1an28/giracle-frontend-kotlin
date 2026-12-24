package com.giracle.android.ui.common

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.net.toUri
import com.giracle.android.AppGraph
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.net.AppJson

/**
 * 添付を端末の「ダウンロード」へ保存する操作を返す。Android 9 以前は「ダウンロード」へ書くのに許可が要るので、押したときに求め、
 * 許可されたらそのまま保存する (D-180)。Android 10 以降は許可が要らず、何も尋ねない
 */
@Composable
fun rememberFileSaver(): (FileAttached) -> Unit {
    val ctx = LocalContext.current
    val graph = LocalGraph.current
    val activity = LocalActivity.current
    // 許可を待っているファイル。確認画面の間に画面が作り直されても (向きを変えたなど)、許可の後に保存できるよう残す
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val f = waiting?.let { AppJson.decodeFromString(FileAttached.serializer(), it) }
        waiting = null
        when {
            ok -> f?.let { download(ctx, graph, it) }
            // もう一度押せば、また尋ねられる
            activity.canAskAgain() -> ctx.toast("許可が無いので、保存しませんでした")
            // 「今後表示しない」を選んだ後は、確認画面が出ずにここへ来る。設定から許可するしかない
            else -> refused = true
        }
    }
    if (refused) {
        AlertDialog(
            onDismissRequest = { refused = false },
            title = { Text("保存するには許可が必要です") },
            text = { Text("「ダウンロード」に保存するには、アプリの設定の「権限」で「ストレージ」を許可してください。") },
            confirmButton = { TextButton(onClick = { refused = false; openAppSettings(ctx) }) { Text("設定を開く") } },
            dismissButton = { TextButton(onClick = { refused = false }) { Text("閉じる") } },
        )
    }
    return remember(ctx, graph, launcher) {
        { f ->
            if (needsSavePermission(ctx)) {
                waiting = AppJson.encodeToString(FileAttached.serializer(), f)
                launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                download(ctx, graph, f)
            }
        }
    }
}

private fun needsSavePermission(ctx: Context) = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
    ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

private fun Activity?.canAskAgain() =
    this != null && ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)

/** 端末の「ダウンロード」へ保存する。認証 Cookie を付けて DownloadManager に任せる */
private fun download(ctx: Context, graph: AppGraph, f: FileAttached) {
    try {
        val req = DownloadManager.Request(graph.api.fileUrl(f.id).toUri())
            .setTitle(f.actualFileName)
            .setMimeType(f.type)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, f.actualFileName.replace('/', '_'))
        graph.prefs.token?.let { req.addRequestHeader("Cookie", "token=$it") }
        ctx.getSystemService(DownloadManager::class.java).enqueue(req)
        ctx.toast("ダウンロードを開始しました")
    } catch (e: Exception) {
        Log.w("GiracleSave", "保存できない", e)
        ctx.toast("ダウンロードできません: ${e.message}")
    }
}
