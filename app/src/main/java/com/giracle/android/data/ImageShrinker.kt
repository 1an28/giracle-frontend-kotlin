package com.giracle.android.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 送る前に写真を縮小する (#28、D-025、D-204)。
 * - 対象は JPEG・HEIC/HEIF と、透過の無い PNG (スクリーンショットなど)。GIF・WebP・動画は縮めない
 *   (GIF・WebP はアニメーションの場合があるため)
 * - 長辺 [MAX_EDGE]px・JPEG 品質 [QUALITY] にする。縦や横に長い画像は、字が読めるように短辺を [MIN_SHORT_EDGE]px まで残す ([targetScale])。
 *   Exif の向きは反映し、位置情報などのメタデータは落ちる (Bitmap から作り直すため)
 * - 縮めても得が無いときは null を返す (元のまま送る)
 */
object ImageShrinker {
    const val MAX_EDGE = 2048
    const val QUALITY = 85
    /** 縦や横に長い画像で残す短辺。スマホの画面の幅 (1080px が多い) をそのまま残せる大きさ */
    const val MIN_SHORT_EDGE = 1080
    /** 作る画像の画素の上限 (復号して 48MB)。とても長い画像でメモリを使いすぎないため */
    const val MAX_PIXELS = 12_000_000
    /** 作る画像の辺の上限。サーバーは WebP に作り直して保存し、WebP の辺の上限は 16383px (超えると断られる) */
    const val EDGE_LIMIT = 16_000
    private const val WEBP_MAX_EDGE = 16_383
    /** サーバーの大きさの上限に収めるために、さらに縮めるときの短辺の下限。これより小さくすると字が読めない */
    private const val READABLE_SHORT_EDGE = 480

    private val TARGETS = setOf("image/jpeg", "image/jpg", "image/heic", "image/heif", "image/png")

    fun isTarget(mime: String) = mime.lowercase() in TARGETS

    class Result(val bytes: ByteArray, val width: Int, val height: Int)

    /**
     * 縮小した JPEG を返す。対象外・失敗・得が無いときは null。
     * [maxBytes] はサーバーの受け付ける大きさ。これに届くなら、品質と大きさをもう少し落として収める
     */
    fun shrink(resolver: ContentResolver, uri: Uri, mime: String, originalSize: Long, maxBytes: Long = Long.MAX_VALUE): Result? {
        if (!isTarget(mime)) return null
        val png = mime.lowercase() == "image/png"
        var originalEdge = 0
        // このままではサーバーが受け取らない (大きすぎる・辺が長すぎる) なら、得が小さくても作り直す
        fun mustShrink() = originalSize >= maxBytes || originalEdge > WEBP_MAX_EDGE
        // PNG は、長辺が上限以下ならそのまま送る (文字のくっきりしたスクリーンショットを JPEG にしない)
        val bmp = runCatching { decode(resolver, uri) { w, h -> originalEdge = max(w, h); !png || originalEdge > MAX_EDGE || mustShrink() } }.getOrNull() ?: return null
        try {
            // 透過のある PNG は JPEG にすると背景が黒くなるので、そのまま送る
            if (png && bmp.hasAlpha() && hasTransparentPixel(bmp)) return null
            val result = compressWithin(bmp, maxBytes) ?: return null
            if (mustShrink() || originalSize <= 0) return result
            // PNG を JPEG にすると字の縁がにじむので、半分より小さくなるときだけにする
            val worth = if (png) originalSize / 2 else originalSize
            return result.takeIf { it.bytes.size < worth }
        } finally {
            bmp.recycle()
        }
    }

    /** JPEG にする。[maxBytes] に届くなら、品質、次に大きさの順に落とす。短辺の下限まで落としても届くなら、いちばん小さいものを返す (呼ぶ側が断る) */
    private fun compressWithin(bmp: Bitmap, maxBytes: Long): Result? {
        var result = compress(bmp, QUALITY) ?: return null
        if (result.bytes.size < maxBytes) return result
        result = compress(bmp, QUALITY_TIGHT) ?: return result
        val short = min(bmp.width, bmp.height)
        var scale = 0.8f
        while (result.bytes.size >= maxBytes && short * scale >= READABLE_SHORT_EDGE) {
            val small = Bitmap.createScaledBitmap(bmp, scaled(bmp.width, scale), scaled(bmp.height, scale), true)
            try { result = compress(small, QUALITY_TIGHT) ?: return result } finally { if (small !== bmp) small.recycle() }
            scale *= 0.8f
        }
        return result
    }

    private const val QUALITY_TIGHT = 75

    private fun compress(b: Bitmap, quality: Int): Result? {
        val out = ByteArrayOutputStream()
        return if (b.compress(Bitmap.CompressFormat.JPEG, quality, out)) Result(out.toByteArray(), b.width, b.height) else null
    }

    /** 縮小後の名前 (拡張子を .jpg にする) */
    fun jpegName(name: String): String = name.substringBeforeLast('.', name) + ".jpg"

    /** [targetScale] の大きさに縮めて読み込む (向きは Exif に合わせる)。元の大きさを見て [wanted] が false なら、画素を読まずに null */
    private fun decode(resolver: ContentResolver, uri: Uri, wanted: (w: Int, h: Int) -> Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val known = bounds.outWidth > 0 && bounds.outHeight > 0
        if (known && !wanted(bounds.outWidth, bounds.outHeight)) return null
        if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder は Exif の向きを自動で反映し、HEIC も読める。失敗したら BitmapFactory で読む
            // (JVM のテスト環境の Robolectric は ImageDecoder に対応していないため、テストはこちらを通る)
            runCatching {
                val src = ImageDecoder.createSource(resolver, uri)
                return ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                    val (w, h) = info.size.width to info.size.height
                    val scale = targetScale(w, h)
                    if (scale < 1f) dec.setTargetSize(scaled(w, scale), scaled(h, scale))
                    dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }
        }
        return if (known) decodeWithBitmapFactory(resolver, uri, bounds.outWidth, bounds.outHeight) else null
    }

    private fun decodeWithBitmapFactory(resolver: ContentResolver, uri: Uri, width: Int, height: Int): Bitmap? {
        val target = targetScale(width, height)
        var sample = 1
        while (1f / (sample * 2) >= target) sample *= 2
        // 間引く前の大きさで読むとメモリを使いすぎるなら、目標より小さくなっても間引く
        while (width.toLong() / sample * (height / sample) > 2L * MAX_PIXELS) sample *= 2
        val raw = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val scale = min(1f, target * sample)
        val m = Matrix()
        if (scale < 1f) m.postScale(scale, scale)
        val rotation = resolver.openInputStream(uri)?.use { exifRotation(ExifInterface(it)) } ?: 0
        if (rotation != 0) m.postRotate(rotation.toFloat())
        if (m.isIdentity) return raw
        val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (out !== raw) raw.recycle()
        return out
    }

    private fun scaled(px: Int, scale: Float) = (px * scale).roundToInt().coerceAtLeast(1)

    /**
     * 縮める倍率 (1 以下)。長辺を [MAX_EDGE] にするが、短辺は [MIN_SHORT_EDGE] より小さくしない (縦に長いスクリーンショットの字がつぶれるため)。
     * とても長い画像は、[EDGE_LIMIT] と [MAX_PIXELS] を優先する
     */
    internal fun targetScale(w: Int, h: Int): Float {
        val long = max(w, h)
        val short = min(w, h)
        val readable = max(MAX_EDGE.toFloat() / long, MIN_SHORT_EDGE.toFloat() / short)
        val pixels = sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h)).toFloat()
        return minOf(1f, readable, minOf(EDGE_LIMIT.toFloat() / long, pixels))
    }

    private fun exifRotation(e: ExifInterface): Int = when (e.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    /** 透けている画素があるか (hasAlpha だけでは、透過の無い PNG も true になることがあるため)。角だけが透けた画像もあるので、全部見る */
    private fun hasTransparentPixel(b: Bitmap): Boolean {
        val row = IntArray(b.width)
        for (y in 0 until b.height) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            if (row.any { (it ushr 24) < 0xFF }) return true
        }
        return false
    }
}
