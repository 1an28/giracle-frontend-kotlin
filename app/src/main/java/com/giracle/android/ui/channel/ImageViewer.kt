package com.giracle.android.ui.channel

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.SingletonImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.net.AppJson
import com.giracle.android.ui.common.AppIcons
import com.giracle.android.ui.common.ImageFailureMark
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.RetryOnReconnect
import com.giracle.android.ui.common.TestTags
import com.giracle.android.ui.common.exposeTestTags
import com.giracle.android.ui.common.imageFailureOf
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** 大きく開いている写真。同じ発言の写真 [photos] のうち、[index] 枚目を見ている (D-172) */
@Immutable
@Serializable
data class ViewedPhotos(val photos: List<FileAttached>, val index: Int) {
    companion object {
        /** 画面が作り直されても (プロセスの作り直しも)、見ていた 1 枚に戻るため */
        val Saver: Saver<ViewedPhotos?, String> = Saver(
            save = { v -> v?.let { AppJson.encodeToString(serializer(), it) } },
            restore = { s -> runCatching { AppJson.decodeFromString(serializer(), s) }.getOrNull() },
        )
    }
}

/**
 * 画像の全画面表示。ピンチ・ダブルタップで拡大し、拡大中は画像の外まで動かせない。タップで閉じる。
 * [viewed] が 2 枚以上なら横へめくれる (D-172)。見ている枚が変わったら [onPage] で知らせる。保存・共有は、見ている 1 枚に効く
 */
@Composable
fun ImageViewer(viewed: ViewedPhotos, onPage: (Int) -> Unit, onDismiss: () -> Unit, onSave: (FileAttached) -> Unit, onShare: (FileAttached) -> Unit) {
    val photos = viewed.photos
    val many = photos.size > 1
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val pager = rememberPagerState(viewed.index) { photos.size }
        val scope = rememberCoroutineScope()
        val latestOnPage by rememberUpdatedState(onPage)
        LaunchedEffect(pager) { snapshotFlow { pager.currentPage }.collect { latestOnPage(it) } }
        // 読み込みが終わった (失敗も含む) 枚。見ている枚が終わってから、隣を先に読む
        var finished by remember { mutableStateOf<Int?>(null) }
        if (many) PreloadNeighbors(photos, pager.settledPage, ready = finished == pager.settledPage)
        Box(Modifier.fillMaxSize().exposeTestTags().testTag(TestTags.IMAGE_VIEWER).background(Color.Black)) {
            HorizontalPager(pager, Modifier.fillMaxSize(), pageSpacing = 16.dp, userScrollEnabled = many, key = { photos[it].id }) { page ->
                val f = photos[page]
                val settled = pager.settledPage == page
                fun turn(to: Int): Boolean {
                    if (to !in photos.indices) return false
                    scope.launch { pager.animateScrollToPage(to) }
                    return true
                }
                PhotoPage(
                    f, many, settled, onDismiss, onFinished = { finished = page },
                    description = if (many) positionText(page, photos) else f.actualFileName,
                    actions = if (!many) emptyList() else listOfNotNull(
                        CustomAccessibilityAction("次の写真") { turn(page + 1) }.takeIf { page < photos.lastIndex },
                        CustomAccessibilityAction("前の写真") { turn(page - 1) }.takeIf { page > 0 },
                    ),
                )
            }
            if (many) {
                Text(
                    "${pager.currentPage + 1} / ${photos.size}", color = Color.White, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 16.dp, top = 16.dp)
                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 6.dp)
                        // めくったら、読み上げでも何枚目かを知らせる
                        .testTag(TestTags.IMAGE_VIEWER_POSITION).clearAndSetSemantics { contentDescription = positionText(pager.currentPage, photos); liveRegion = LiveRegionMode.Polite },
                )
            }
            Row(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = { onShare(photos[pager.currentPage]) }) { Icon(Icons.Default.Share, "共有", tint = Color.White) }
                IconButton(onClick = { onSave(photos[pager.currentPage]) }) { Icon(AppIcons.Download, "保存", tint = Color.White) }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "閉じる", tint = Color.White) }
            }
        }
    }
}

private fun positionText(page: Int, photos: List<FileAttached>) = "${photos.size} 枚中 ${page + 1} 枚目、${photos[page].actualFileName}"

/**
 * 1 枚分。拡大しても粗くならないよう、画面の 2 倍 (長辺 4096px まで) の大きさで読み込む。
 * [settled] はめくり終えてこの枚を見ているか。[onFinished] は、見ている間に読み込みが終わった (失敗も含む) ときに呼ぶ
 */
@Composable
private fun PhotoPage(
    f: FileAttached, many: Boolean, settled: Boolean, onDismiss: () -> Unit, onFinished: () -> Unit,
    description: String, actions: List<CustomAccessibilityAction>,
) {
    val ctx = LocalContext.current
    val graph = LocalGraph.current
    val url = graph.api.fileUrl(f.id)
    // めくり終えた枚は捨てられるので、戻ってくると拡大は解けている
    val zoom = remember { ZoomState() }
    // 画面の大きさは最初から分かる値 (displayMetrics) を使い、開いた直後に読み直さないようにする
    val req = remember(url) {
        photoRequest(ctx, url, screenSide(ctx) * 2)
            // 一覧の小さい画像と、キャッシュを分ける (一覧が、ここで読んだ大きい画像を使い回してメモリを握り続けないように)
            .memoryCacheKey("$url#full")
            // 隣を先に読んであれば、大きいほうが来るまでそれを出す
            .apply { if (many) placeholderMemoryCacheKey(previewKey(url)) }.build()
    }
    val painter = rememberAsyncImagePainter(req, contentScale = ContentScale.Fit, onSuccess = { zoom.imageSize(it.painter.intrinsicSize) })
    val state by painter.state.collectAsStateWithLifecycle()
    val failure = imageFailureOf(state)
    val loaded = state is AsyncImagePainter.State.Success
    RetryOnReconnect(failure, graph.ws.state) { painter.restart() }
    val latestOnFinished by rememberUpdatedState(onFinished)
    val done = loaded || state is AsyncImagePainter.State.Error
    LaunchedEffect(done, settled) { if (done && settled) latestOnFinished() }
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    Box(
        // 拡大した画像が、隣の枚に重ならないように切る
        Modifier.fillMaxSize().clipToBounds()
            .onSizeChanged { zoom.boxSize(it) }
            .pointerInput(zoom) { detectTapGestures(onTap = { latestOnDismiss() }, onDoubleTap = { zoom.toggle(it) }) }
            .pointerInput(zoom, many) { detectZoomAndPan(zoom, many) },
    ) {
        Image(
            painter, description, contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().testTag(TestTags.viewerImage(f.id, loaded))
                .semantics { if (actions.isNotEmpty()) customActions = actions }
                .graphicsLayer { scaleX = zoom.scale; scaleY = zoom.scale; translationX = zoom.offset.x; translationY = zoom.offset.y },
        )
        // 失敗したら一覧と同じ印を出す。背景を押すと閉じるので、出し直しは印を押したときだけ (#129、D-076)
        ImageFailureMark(failure, Modifier.align(Alignment.Center), onDark = true, onRetry = { painter.restart() })
    }
}

/**
 * 見ている枚の前後 1 枚を、画面の大きさで先に読んでメモリに置く。めくった直後に黒い画面を見せないため。
 * 「画像を自動で読み込まない」設定では読まない (めくって見えたところで初めて読む)
 */
@Composable
private fun PreloadNeighbors(photos: List<FileAttached>, page: Int, ready: Boolean) {
    val graph = LocalGraph.current
    val ctx = LocalContext.current
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    LaunchedEffect(photos, page, ready, settings.autoLoadImages) {
        if (!ready || !settings.autoLoadImages) return@LaunchedEffect
        val loader = SingletonImageLoader.get(ctx)
        for (i in listOf(page + 1, page - 1)) {
            val url = graph.api.fileUrl((photos.getOrNull(i) ?: continue).id)
            // 1 度見た枚は、大きいほうがメモリに残っていればそれが出る
            if (loader.memoryCache?.get(coil3.memory.MemoryCache.Key("$url#full")) != null) continue
            loader.execute(photoRequest(ctx, url, screenSide(ctx)).memoryCacheKey(previewKey(url)).build())
        }
    }
}

private fun previewKey(url: String) = "$url#fit"

private fun screenSide(ctx: android.content.Context): Int = ctx.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }

/** INEXACT: 元より大きくは読まない (小さい画像を 4096px に引き伸ばしてメモリを使わない) */
private fun photoRequest(ctx: android.content.Context, url: String, side: Int) =
    ImageRequest.Builder(ctx).data(url).size(side.coerceIn(1024, 4096)).precision(coil3.size.Precision.INEXACT)

/** 1 枚の拡大と位置 */
@Stable
private class ZoomState {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private var box = IntSize.Zero
    /** 画像そのものの大きさ (読み込めたら分かる)。画面に収めたとき (Fit) の表示の大きさを求めるのに使う */
    private var intrinsic: Size? = null

    /**
     * 中央から動かせる幅。「表示している画像の大きさ × 倍率 - 画面の大きさ」の半分。
     * 画面と縦横比が違う画像 (上下・左右に余白が出る) でも、画像の端より外へは動かない
     */
    private fun limit(s: Float): Offset {
        val i = intrinsic
        val fit = if (i != null && i.width > 0f && i.height > 0f) minOf(box.width / i.width, box.height / i.height) else null
        val w = if (fit != null) i!!.width * fit else box.width.toFloat()
        val h = if (fit != null) i!!.height * fit else box.height.toFloat()
        return Offset(((w * s - box.width) / 2f).coerceAtLeast(0f), ((h * s - box.height) / 2f).coerceAtLeast(0f))
    }

    private fun clamp(o: Offset, s: Float): Offset = limit(s).let { Offset(o.x.coerceIn(-it.x, it.x), o.y.coerceIn(-it.y, it.y)) }

    fun boxSize(size: IntSize) { box = size; offset = clamp(offset, scale) }

    /** 読み込む前に拡大していたら、画像の大きさが分かったところで動かせる幅に収め直す */
    fun imageSize(size: Size) { intrinsic = size; offset = clamp(offset, scale) }

    /** 拡大していれば戻し、いなければ押した所 [at] を中心に 2.5 倍にする */
    fun toggle(at: Offset) {
        if (scale > 1f) { scale = 1f; offset = Offset.Zero; return }
        scale = 2.5f
        offset = clamp((Offset(box.width / 2f, box.height / 2f) - at) * (scale - 1f), scale)
    }

    fun transform(pan: Offset, zoom: Float) {
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else clamp(offset + pan, scale)
    }

    /** 指を横へ [dx] 動かす向きに、画像がまだ動けるか (端に着いていないか) */
    fun canPan(dx: Float): Boolean = limit(scale).x.let { if (dx > 0) offset.x < it - 1f else offset.x > -it + 1f }
}

/**
 * ピンチと、拡大中の移動。横へめくる動き ([paged]) との分け方 (D-172):
 * - 指 2 本はいつもピンチ。めくらない
 * - 指 1 本は、動き始めた向きで決める。横向きで、画像がその向きにもう動けなければ (拡大していないときも)、手を出さずにめくる側へ任せる
 * - 画像の移動に決めたら、指を離すまで変えない。端に着いても続けてはめくらず、もう一度払うとめくる
 *
 * めくる側は、こちらが消費しなくなると途中からでもドラッグを拾うので、受け持つ間はすべて消費する
 */
private suspend fun PointerInputScope.detectZoomAndPan(zoom: ZoomState, paged: Boolean) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false)
    val slop = viewConfiguration.touchSlop
    var mine = false
    var moving = false
    var left = false
    var pan = Offset.Zero
    var zoomed = 1f
    do {
        val e = awaitPointerEvent()
        val fingers = e.changes.count { it.pressed }
        if (!mine && fingers < 2 && e.changes.any { it.isConsumed }) break
        val step = e.calculatePan()
        if (fingers >= 2 && !mine) { mine = true; pan = Offset.Zero }
        if (!mine && !left) {
            pan += step
            if (abs(pan.x) >= slop || abs(pan.y) >= slop) {
                val sideways = abs(pan.x) >= abs(pan.y)
                if (paged && sideways && !zoom.canPan(pan.x)) left = true else { mine = true; moving = true }
            }
        } else if (mine && !moving) {
            pan += step
            zoomed *= e.calculateZoom()
            moving = pan.getDistance() > slop || abs(1 - zoomed) * e.calculateCentroidSize(useCurrent = false) > slop
        }
        if (mine) {
            if (moving) zoom.transform(step, e.calculateZoom())
            e.changes.forEach { it.consume() }
        }
    } while (e.changes.any { it.pressed })
}
