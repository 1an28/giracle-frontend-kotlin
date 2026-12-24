package com.giracle.android.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.withResumed
import com.giracle.android.AppGraph
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Request
import java.io.File
import java.util.Locale

/**
 * 添付のファイルを取ってきて、ほかのアプリで開く (D-181)。取得には認証の Cookie が要るので、URL のままでは渡せない。
 * キャッシュの `opened/` に置いて FileProvider の content:// を渡す。
 * 開くのは一度に 1 つ。別のファイルを押すと、前のものはやめる (続けて 2 つのアプリが開かないように)
 */
@Stable
class OpenFiles(private val graph: AppGraph) {
    /** 取ってきている途中のファイル。[percent] は、全体の大きさが分からない間は null */
    @Stable
    class Opening internal constructor(val fileId: String) {
        internal var value by mutableIntStateOf(-1)
        /** すぐ済むものでは、進み具合をちらつかせない */
        var shown by mutableStateOf(false)
            internal set
        val percent: Int? get() = value.takeIf { it >= 0 }
    }

    var current by mutableStateOf<Opening?>(null)
        private set
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
        current = null
    }

    /**
     * [scope] (押した画面) が終わったら、取るのもやめる。離れた後に、ほかのアプリが急に開かないように。
     * 開けるアプリが無いもの・開くと危ないものは [save] に回す。メインスレッドから呼ぶ
     */
    fun open(scope: CoroutineScope, ctx: Context, lifecycle: Lifecycle, f: FileAttached, save: (FileAttached) -> Unit) {
        if (current?.fileId == f.id && job?.isActive == true) return
        val type = openType(f.actualFileName, f.type) ?: return save(f)
        cancel()
        val o = Opening(f.id)
        current = o
        val started = scope.launch {
            try {
                val file = coroutineScope {
                    val reveal = launch { delay(SHOW_AFTER_MS); o.shown = true }
                    fetch(ctx, f, o).also { reveal.cancel() }
                }
                // 待つ間にほかのアプリへ移っていたら、戻ってきたときに開く
                lifecycle.withResumed {
                    ctx.startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(FileProvider.getUriForFile(ctx, ShareFiles.authority(ctx), file), type)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ActivityNotFoundException) {
                ctx.toast("開けるアプリが無いので、保存します")
                save(f)
            } catch (e: Exception) {
                // やめたときは、通信を切った例外のほうで来ることがある。知らせない
                ensureActive()
                Log.w("GiracleOpen", "開けない", e)
                ctx.toast("開けませんでした: ${e.userMessage()}")
            }
        }
        job = started
        // 本体の finally では、動き出す前に scope が終わったとき (押してすぐ離れた) に走らない
        started.invokeOnCompletion { if (current === o) current = null }
    }

    private suspend fun fetch(ctx: Context, f: FileAttached, o: Opening): File = withContext(Dispatchers.IO) {
        val root = File(ctx.cacheDir, DIR)
        // 1 日より前に開いたものは、次に開くときに消す
        val old = System.currentTimeMillis() - KEEP_MS
        root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        val dir = File(root, ShareFiles.safeName(f.id)).apply { mkdirs() }
        val out = File(dir, ShareFiles.safeName(f.actualFileName))
        // 添付は後から変わらないので、同じものは取り直さない。途中までのものは別の名前なので、あれば全部ある
        if (out.exists()) {
            dir.setLastModified(System.currentTimeMillis())
            return@withContext out
        }
        if (f.size > dir.usableSpace) throw java.io.IOException("端末の空きが足りません")
        // 読みかけの前の回と混ざらないよう、回ごとに別の名前にする
        val part = File.createTempFile("part", null, dir)
        try {
            // HTTP のキャッシュにも同じものを置かない
            val call = graph.http.newCall(
                Request.Builder().url(graph.api.fileUrl(f.id)).cacheControl(CacheControl.Builder().noStore().build()).build(),
            )
            coroutineScope {
                // 本文を読んでいる間にやめたときも、すぐ通信を切る (読む処理はコルーチンのキャンセルでは止まらない)
                val stop = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
                call.await().use { res ->
                    if (!res.isSuccessful) throw ApiException(res.code, res.body.string())
                    val total = res.body.contentLength().takeIf { it > 0 } ?: f.size
                    part.outputStream().use { sink ->
                        val src = res.body.byteStream()
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            ensureActive()
                            val n = src.read(buf)
                            if (n < 0) break
                            sink.write(buf, 0, n)
                            done += n
                            if (total > 0) o.value = (done * 100 / total).toInt().coerceIn(0, 100)
                        }
                    }
                }
                stop.cancel()
            }
            if (!part.renameTo(out)) throw java.io.IOException("ファイルを用意できませんでした")
            out
        } finally {
            part.delete()
        }
    }

    companion object {
        private const val DIR = "opened"
        private const val KEEP_MS = 24 * 60 * 60 * 1000L
        private const val SHOW_AFTER_MS = 300L

        /** 開くために置いた添付を消す (ログアウトのとき。次にログインする人に残さない) */
        fun clear(ctx: Context) {
            File(ctx.cacheDir, DIR).deleteRecursively()
        }

        /**
         * 開くときに渡す種類。null なら開かずに保存する。
         * アプリや証明書は、開くと端末の設定を変える画面につながるので開かない。名前と種類は送った人が決めるもので、食い違うことがあるので、
         * どちらか一方でも当てはまれば開かない
         */
        internal fun openType(name: String, type: String): String? {
            val ext = name.trim().trimEnd('.').substringAfterLast('.', "").lowercase(Locale.ROOT)
            // サーバーは「text/plain;charset=utf-8」のように返すことがある。Intent の種類は小文字で、付け足し無しで比べられる
            val given = type.substringBefore(';').trim().lowercase(Locale.ROOT)
            val t = if (given.isEmpty() || given in UNKNOWN_TYPES) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            } else {
                given
            }
            return t.takeUnless { ext in RISKY_EXTENSIONS || it in RISKY_TYPES }
        }

        private val UNKNOWN_TYPES = setOf("application/octet-stream", "binary/octet-stream", "application/x-binary")
        private val RISKY_EXTENSIONS = setOf("apk", "apks", "apkm", "xapk", "cer", "crt", "der", "pem", "p12", "pfx")
        private val RISKY_TYPES = setOf(
            "application/vnd.android.package-archive",
            "application/x-x509-ca-cert", "application/x-x509-user-cert", "application/x-x509-server-cert",
            "application/pkix-cert", "application/x-pem-file", "application/x-pkcs12",
        )
    }
}
