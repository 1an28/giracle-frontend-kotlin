package com.giracle.android.notify

import coil3.network.httpHeaders
import com.giracle.android.data.net.urgentImageHeaders
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import coil3.SingletonImageLoader
import coil3.decode.BitmapFactoryDecoder
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.giracle.android.AppGraph
import com.giracle.android.data.NoticePhoto
import com.giracle.android.data.Outbox
import com.giracle.android.ui.common.ShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 通知に出す写真 (D-189)。取得には認証の Cookie が要り、Android の通知は URL を読めないので、小さくしたものを
 * `notice/<チャンネル>/<発言>.webp` に置いて FileProvider の URI を渡す。
 * 置く・消すは、通知を出す・消すのと食い違わないよう、[Notifier] が会話のロックの中で呼ぶ
 */
internal object NoticePhotos {
    private const val TAG = "GiracleNoticePhoto"
    private const val DIR = "notice"
    const val MIME = "image/webp"
    /** 通知欄に出る大きさに足りる長辺。Android は 480px の 2 倍以上あると読み込むときに縮める (LocalImageResolver) */
    private const val MAX_PX = 720
    private const val TIMEOUT_MS = 10_000L
    /** 取ってくる大きさの上限。縮めたものを返す口がサーバーに無く、元のまま取るため。サーバーの言う大きさは、送ったときのもの */
    private const val MAX_BYTES = 20L * 1024 * 1024
    private const val MAX_BYTES_METERED = 5L * 1024 * 1024

    /** 取りに行ってよいか。通知の会話に写真が出るのは Android 9 から */
    fun allowed(context: Context, graph: AppGraph, photo: NoticePhoto): Boolean {
        if (Build.VERSION.SDK_INT < 28 || !graph.prefs.settings.value.autoLoadImages) return false
        val metered = runCatching { context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)
        return photo.file.size <= if (metered) MAX_BYTES_METERED else MAX_BYTES
    }

    /**
     * 写真を取り、小さくした WebP にする。取れない・間に合わないときは null (通知は文のまま)。
     * 画面と同じ画像の入れ物 (ディスク) を通すので、後でチャンネルを開いたときに取り直さない
     */
    suspend fun load(context: Context, graph: AppGraph, photo: NoticePhoto): ByteArray? = withTimeoutOrNull(TIMEOUT_MS) {
        val req = ImageRequest.Builder(context).data(graph.api.fileUrl(photo.file.id)).size(MAX_PX).httpHeaders(urgentImageHeaders)
            // GIF も 1 枚目だけを読む
            .decoderFactory(BitmapFactoryDecoder.Factory())
            .memoryCachePolicy(CachePolicy.DISABLED).allowHardware(false).build()
        var res = SingletonImageLoader.get(context).execute(req)
        // 回線の失敗なら、時間の限り間をおいてやり直す (D-200)。サーバーに断られた・読めない画像は、やり直しても同じ
        while (res is ErrorResult && Outbox.isNetworkFailure(res.throwable)) {
            delay(PushLookup.retryWaitsMs.first())
            res = SingletonImageLoader.get(context).execute(req)
        }
        val bmp = (res as? SuccessResult)?.image?.toBitmap() ?: return@withTimeoutOrNull null
        withContext(Dispatchers.Default) { encode(bmp) }
    }.also { if (it == null) Log.i(TAG, "no photo: keep text") }

    @Suppress("DEPRECATION")
    private fun encode(src: Bitmap): ByteArray? {
        val scale = MAX_PX.toFloat() / maxOf(src.width, src.height)
        val b = if (scale >= 1f) src else Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        return if (b.compress(format, 80, out)) out.toByteArray() else null
    }

    private fun root(context: Context) = File(context.cacheDir, DIR)
    private fun dir(context: Context, channelId: String) = File(root(context), ShareFiles.safeName(channelId))
    private fun name(messageId: String) = ShareFiles.safeName(messageId) + ".webp"

    fun write(context: Context, channelId: String, messageId: String, bytes: ByteArray): Uri? = runCatching {
        val f = File(dir(context, channelId).apply { mkdirs() }, name(messageId))
        f.writeBytes(bytes)
        FileProvider.getUriForFile(context, ShareFiles.authority(context), f)
    }.onFailure { Log.w(TAG, "write failed", it) }.getOrNull()

    /** 通知に出している発言 [messageIds] のもの以外を消す */
    fun keepOnly(context: Context, channelId: String, messageIds: Collection<String>) {
        val d = dir(context, channelId)
        val files = d.listFiles() ?: return
        val keep = messageIds.mapTo(HashSet(), ::name)
        files.filter { it.name !in keep }.forEach { it.delete() }
        if (keep.isEmpty()) d.delete()
    }

    /** 通知の出ているチャンネル [channelIds] のもの以外を消す。空ならすべて消す */
    fun keepChannels(context: Context, channelIds: Collection<String>) {
        val keep = channelIds.mapTo(HashSet(), ShareFiles::safeName)
        root(context).listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
    }
}
