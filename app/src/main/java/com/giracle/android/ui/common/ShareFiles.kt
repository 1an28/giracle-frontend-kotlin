package com.giracle.android.ui.common

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.giracle.android.AppGraph
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.net.ApiException
import com.giracle.android.data.net.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.util.Locale

/**
 * 添付を他のアプリへ共有する (#50)。ファイルの取得には認証の Cookie が要るので、URL のままでは渡せない。
 * いったんキャッシュの `shared/` に取ってきて、FileProvider の content:// を渡す。共有したファイルは 1 時間ほど残し、その後の共有のときに消す。
 */
object ShareFiles {
    private const val DIR = "shared"
    private const val MAX_NAME_BYTES = 200
    private val seq = java.util.concurrent.atomic.AtomicInteger()

    fun authority(ctx: Context) = ctx.packageName + ".files"

    suspend fun share(ctx: Context, graph: AppGraph, files: List<FileAttached>) {
        if (files.isEmpty()) return
        val root = File(ctx.cacheDir, DIR)
        // 共有ごとに別のフォルダに置く。続けて共有しても、前の共有先がまだ読んでいるファイルを消さない。
        // 古いフォルダ (1 時間より前) は、次に共有するときに消す
        val dir = File(root, "${System.currentTimeMillis()}-${seq.incrementAndGet()}")
        val local = withContext(Dispatchers.IO) {
            val old = System.currentTimeMillis() - 60 * 60 * 1000L
            root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
            dir.mkdirs()
            files.mapIndexed { i, f ->
                val res = graph.http.newCall(Request.Builder().url(graph.api.fileUrl(f.id)).build()).await()
                res.use {
                    if (!it.isSuccessful) throw ApiException(it.code, it.body.string())
                    // 同じ名前のファイルがあっても上書きしないよう、番号のフォルダに分ける
                    val out = File(File(dir, i.toString()).apply { mkdirs() }, localName(f))
                    out.outputStream().use { o -> it.body.byteStream().copyTo(o) }
                    out
                }
            }
        }
        val uris = ArrayList(local.map { FileProvider.getUriForFile(ctx, authority(ctx), it) })
        val type = files.map { it.type }.distinct().singleOrNull() ?: "*/*"
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 共有のために置いた添付を消す (ログアウトのとき) */
    fun clear(ctx: Context) {
        File(ctx.cacheDir, DIR).deleteRecursively()
    }

    /**
     * 端末に置くときのファイル名。サーバーは写真を WebP に作り直すが、名前は送ったときのまま (写真.png)。食い違ったまま保存すると、
     * Android が「写真.png.webp」のように拡張子を足すので、写真だけ、拡張子をサーバーの言う種類に合わせる (D-185)。画面に出す名前は変えない
     */
    fun localName(f: FileAttached): String = safeName(photoName(f.actualFileName, f.type))

    internal fun photoName(name: String, type: String): String {
        val right = PHOTO_EXTENSIONS[type.substringBefore(';').trim().lowercase(Locale.ROOT)] ?: return name
        val base = name.trim().substringBeforeLast('.', "")
        val ext = name.trim().substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            base.isNotEmpty() && ext in right -> name
            base.isNotEmpty() && ext in ALL_PHOTO_EXTENSIONS -> "$base.${right.first()}"
            // 「2026.12」のように、写真の拡張子でないものは名前の一部とみて残す
            else -> "${name.trim().ifEmpty { "photo" }}.${right.first()}"
        }
    }

    /** 写真の種類と拡張子 (最初のものを付ける)。端末の対応表は版によって知らない種類があるので使わない */
    private val PHOTO_EXTENSIONS = mapOf(
        "image/webp" to listOf("webp"),
        "image/gif" to listOf("gif"),
        "image/jpeg" to listOf("jpg", "jpeg", "jpe", "jfif"),
        "image/png" to listOf("png"),
        "image/heic" to listOf("heic", "heif"),
        "image/heif" to listOf("heif", "heic"),
        "image/avif" to listOf("avif"),
        "image/bmp" to listOf("bmp"),
        "image/tiff" to listOf("tiff", "tif"),
    )
    private val ALL_PHOTO_EXTENSIONS = PHOTO_EXTENSIONS.values.flatten().toSet()

    /**
     * パスの区切りや空の名前を避ける。長い名前は、端末のファイル名の上限 (255 バイト。日本語は 1 文字 3 バイト) に収まるよう、
     * 拡張子を残して縮める (受け取ったアプリが拡張子で種類を見分けることがある)
     */
    fun safeName(name: String): String {
        val n = name.replace('/', '_').replace('\\', '_').trim().ifEmpty { "file" }.let { if (it == "." || it == "..") "file" else it }
        if (n.toByteArray().size <= MAX_NAME_BYTES) return n
        val ext = n.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 10 }?.let { ".$it" }.orEmpty()
        var base = n.removeSuffix(ext)
        while ((base + ext).toByteArray().size > MAX_NAME_BYTES) base = base.dropLast(if (base.last().isLowSurrogate()) 2 else 1)
        return base + ext
    }
}
