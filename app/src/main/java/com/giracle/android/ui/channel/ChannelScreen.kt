package com.giracle.android.ui.channel

import coil3.network.httpHeaders
import com.giracle.android.data.net.urgentImageHeaders
import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import com.giracle.android.ui.common.LegacyListLeading
import com.giracle.android.ui.common.legacyListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import com.giracle.android.ui.common.SmallFab48
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.Image
import coil3.compose.rememberAsyncImagePainter
import com.giracle.android.ui.common.ImageFailureMark
import com.giracle.android.ui.common.RetryOnReconnect
import com.giracle.android.ui.common.imageFailureOf
import com.giracle.android.ui.common.exposeTestTags
import com.giracle.android.ui.common.TestTags
import com.giracle.android.data.ChatStore
import com.giracle.android.data.HistoryState
import com.giracle.android.data.SendTrace
import com.giracle.android.data.model.FileAttached
import com.giracle.android.data.model.Message
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Screen
import com.giracle.android.ui.common.AppIcons
import com.giracle.android.ui.common.Avatar
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.common.fullTime
import com.giracle.android.ui.common.rememberFileSaver
import com.giracle.android.ui.common.rememberUser
import com.giracle.android.ui.common.toast
import com.giracle.android.ui.common.userMessage
import com.giracle.android.ui.members.UserSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelScreen(channelId: String, jumpTo: String?) {
    val graph = LocalGraph.current
    val store = LocalStore.current
    val nav = LocalNavigator.current
    val ctx = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    val history by store.history(channelId).collectAsStateWithLifecycle()
    val channels by store.channels.collectAsStateWithLifecycle()
    val me by store.me.collectAsStateWithLifecycle()
    val muted by store.mutedChannels.collectAsStateWithLifecycle()
    val readBefore by store.readTimesBefore.collectAsStateWithLifecycle()
    val pinSupported by store.pinSupported.collectAsStateWithLifecycle()
    val hasPins by store.hasPins.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    val connection by com.giracle.android.ui.common.rememberConnectionNotice(graph.ws)
    // 前回の内容を出したまま取り直している間 (D-094)。速い回線の取り直し (数百 ms) ではちらつかせないよう、少し続いたら出す
    val refreshing by remember(channelId) { store.refreshing.map { channelId in it }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    var showUpdating by remember(channelId) { mutableStateOf(false) }
    LaunchedEffect(channelId, refreshing) {
        if (refreshing) {
            kotlinx.coroutines.delay(UPDATING_GRACE_MS)
            showUpdating = true
            // 手がかり: 出した時刻 (D-094。e2e の slowLoad で、見えた時刻と比べる)
            android.util.Log.i("GiracleSync", "updating shown t=${android.os.SystemClock.uptimeMillis()}")
        } else showUpdating = false
    }
    val loadFailedBanner = com.giracle.android.ui.common.LocalLoadFailedBannerShown.current
    val channel = channels.firstOrNull { it.id == channelId }
    val joined = me?.channelJoin?.any { it.channelId == channelId } == true

    // 上に別の画面を重ねて戻ったときの、離れる前の状態 (D-178)。開き直したときは null。
    // 保存するときに今の画面から取る ([PlaceKeeper.take]) ので、スクロールのたびには何もしない
    val keeper = rememberSaveable(channelId, saver = PlaceKeeper.saver) { PlaceKeeper(null) }
    val back = keeper.back
    // 位置は番号ではなくメッセージで覚える (離れている間に新着が並ぶと番号がずれる)。最初の描画から合わせて、別の所がひとこま見えないようにする
    val startAt = remember(channelId) { back?.id?.let { placeIndexOf(store.history(channelId).value, store.resolveSent(it)) } }
    // 一覧を、離れる前の所に合わせたか
    var placed by remember(channelId) { mutableStateOf(startAt != null) }
    val listState = remember { LazyListState(startAt ?: 0, if (startAt != null) back?.offset ?: 0 else 0) }
    // 長いメッセージの上端を画面の上に合わせるときに残す、上のすき間 (新着線が見える高さ。D-160)
    val topMargin = with(LocalDensity.current) { 48.dp.roundToPx() }
    // 上端に合わせたときの、最新のメッセージ。合わせた直後に「最新へ追う」動きで崩さないため
    var alignedAtNewest by remember(channelId) { mutableStateOf(if (startAt != null) store.history(channelId).value.messages.firstOrNull()?.id else null) }
    suspend fun showFromTop(messageId: String, newerShown: Int) {
        if (listState.scrollToShowTop(messageId, newerShown, topMargin) { history }) alignedAtNewest = history.messages.firstOrNull()?.id
    }
    var error by remember { mutableStateOf<String?>(null) }
    var highlight by remember { mutableStateOf<String?>(null) }
    val reply = remember(channelId) { Drafts.replyOf(ctx, channelId) }
    // 編集の途中は、画面より長く生きる所に置く (離れて戻っても続きから。D-153)
    val edits = remember(channelId) { Drafts.editsOf(ctx, channelId) }
    // 返信・編集を選んだら増やす。Composer が入力欄にフォーカスを移してキーボードを出す (D-119)
    var inputFocusSignal by remember { mutableIntStateOf(0) }
    var actionsFor by remember { mutableStateOf<Message?>(null) }
    var pickerFor by remember { mutableStateOf<Message?>(null) }
    var whoReacted by remember { mutableStateOf<Pair<Message, String>?>(null) }
    var viewing by remember { mutableStateOf<FileAttached?>(null) }
    // その場で開いた長いメッセージ (D-160)。行の外に置くので、一覧をスクロールして戻っても・画面が作り直されても、開いたまま
    var openedLong by rememberSaveable(channelId) { mutableStateOf(emptyList<String>()) }
    var userSheet by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<Message?>(null) }
    // 範囲を選ぶ窓に出している本文 (D-163)。開いたときの文字のまま持つ。途中で名前が届いたり編集されたりして文字が変わると、選んだ範囲がずれるため
    var selectText by remember { mutableStateOf<String?>(null) }
    var showPins by remember { mutableStateOf(false) }
    // 跳ぶ前に読んでいた所。「元の位置へ」で戻る (D-182)
    val jumpBack = rememberSaveable(channelId, saver = JumpBack.saver) { JumpBack() }

    // ---- 開く・離れる ----
    LaunchedEffect(channelId) {
        graph.prefs.lastChannelId = channelId
        // 開いたチャンネルの通知は、もう要らないので消す
        com.giracle.android.notify.Notifier.cancelChannel(ctx, channelId)
        if (channel == null) runCatching { store.fetchChannelInfo(channelId) }
        try {
            store.openChannel(channelId)
        } catch (e: Exception) {
            // キャッシュを出しているときは画面の中央に案内が出ないので、取り直せなかったことを知らせる (D-047)
            if (store.history(channelId).value.loaded) ctx.toast("最新のメッセージを取得できませんでした: ${e.userMessage()}")
            else error = e.userMessage()
        }
    }
    DisposableEffect(channelId) { onDispose { store.leaveChannel(channelId, keepAll = nav.holdsChannel(channelId)) } }
    // ピン留めがあるかを、履歴の取得と並べて調べる (履歴の表示を待たせない)。失敗 (古いサーバー・圏外) ならアイコンを出さないだけ (D-091)
    LaunchedEffect(channelId) {
        try {
            store.refreshHasPins(channelId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.i("ChannelScreen", "refreshHasPins failed: ${e.message}")
        }
    }

    val saveFile = rememberFileSaver()

    // 添付を他のアプリへ共有する (#50)。取ってくる間に画面を離れても続ける
    fun shareFiles(files: List<FileAttached>) {
        val act = ctx
        graph.scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
            try {
                com.giracle.android.ui.common.ShareFiles.share(act, graph, files)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                act.applicationContext.toast("共有できませんでした: ${e.userMessage()}")
            }
        }
    }

    // 既読にしてよいか。開いた直後は一覧の先頭 (最新) が出ているが、すぐに未読の始まりや指定のメッセージへ動かす。
    // 動かす前に既読にすると、最新を見ていないのに既読になる (#153 のレビュー)。位置を合わせ終えてから既読にする
    var readArmed by remember(channelId) { mutableStateOf(false) }

    // 読み込み直した一覧が、画面の State (history) に届くまで待つ。history はストアの値より後から変わるので、
    // 待たずに動かしたり既読にしてよくしたりすると、読み込み直す前の一覧で判断することがある
    // (通知から開いたとき、飛ぶ前の一覧に未読の始まりが見えていて、見たことに数えていた。D-150)
    suspend fun awaitShown() {
        val v = store.history(channelId).value.version
        snapshotFlow { history.version }.first { it >= v }
    }

    // ---- 指定メッセージへ移動 ----
    // 跳び終えた (か、跳べないと分かった) 指定。戻ってきたときに跳び直さない (D-178)。同じ所を開き直したときは、残した状態ごと捨てられているので跳ぶ
    var jumped by remember(channelId) { mutableStateOf(back?.jumped) }
    fun settled(messageId: String) {
        readArmed = true
        if (messageId == jumpTo) jumped = messageId
    }
    suspend fun jump(messageId: String) {
        // 開いたときの位置合わせの前と、最新を見ているとき (「最新へ」で戻れる) は覚えない
        val from = if (readArmed && !(listState.isAtBottom && history.atEnd)) listState.layoutInfo.jumpPoint(history) else null
        // 圏外などで取れないときは、落ちずに理由を出す (以前は通知から開いたときに圏外だとアプリが落ちていた)
        // 動かし終えたら (動かせなくても) 既読にしてよい。強調表示の待ち (2.5 秒) は待たない
        val ok = try {
            store.jumpToMessage(channelId, messageId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            settled(messageId)
            ctx.toast(e.userMessage()); return
        }
        if (!ok) { settled(messageId); ctx.toast("対象のメッセージを取得できませんでした。削除された可能性があります。"); return }
        awaitShown()
        val found = store.history(channelId).value.messages.any { it.id == messageId }
        if (!found) settled(messageId)
        if (found) {
            showFromTop(messageId, newerShown = if (history.atEnd) 0 else 1)
            settled(messageId)
            highlight = messageId
            if (from != null) jumpBack.jumped(from, listState.layoutInfo, history)
            delay(2500)
            highlight = null
        }
    }
    LaunchedEffect(jumpTo) {
        if (jumpTo == null || jumpTo == jumped) return@LaunchedEffect
        jump(jumpTo)
    }

    // ---- 初回表示位置: 新着線の少し下 (未読の始まりが見えるように) ----
    // キャッシュ (切れていた間の投稿が無い) では未読の始まりが分からないので、取り直した後に合わせる (D-047)。
    // キャッシュを見ている間に利用者がスクロールしていたら、その位置を優先して動かさない
    var positioned by remember(channelId) { mutableStateOf(jumpTo != null && jumpTo != jumped) }
    val ready = history.loaded && !history.fromCache
    // キャッシュを見ている間に、最新の下端から動いたか (キャッシュを出さなかったら null)。取り直した後の位置では見分けられない:
    // 新しいものが先に並ぶと、一覧は前の最新に留まろうとして、利用者が触れなくても先頭でなくなる (D-160)
    var movedInCache by remember(channelId) { mutableStateOf<Boolean?>(null) }
    // キャッシュを見ている間の、一覧の一番下の行。取り直した後にもあれば、一覧がその行を保つ
    var shownInCache by remember(channelId) { mutableStateOf<String?>(null) }

    /** 離れる前に読んでいた所 [place] へ戻す。戻した (戻っていた) ら true。もう無ければ (消された・取れない) false */
    suspend fun returnTo(place: ReadingPlace): Boolean {
        // 離れる前の所が最初から出ていて、キャッシュの間に最新まで動かしたなら、ふつうに開いたときと同じ
        if (placed && movedInCache == false) return false
        // 出せないまま別の所へ動かしていたら、そちらを優先する
        if (!placed && movedInCache == true) return true
        val id = shownInCache.takeIf { placed } ?: store.resolveSent(place.id ?: return false)
        if (placed && history.messages.any { it.id == id }) return true
        try {
            // つなぎ直し・プロセスの終了で、読んでいた範囲が手元から消えていることがある
            if (!store.jumpToMessage(channelId, id)) return false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        awaitShown()
        listState.awaitLaidOut({ placeIndexOf(history, id) ?: 0 }) { history }
        val i = placeIndexOf(history, id) ?: return false
        listState.scrollToItem(i, if (id == place.id) place.offset else 0)
        alignedAtNewest = history.messages.firstOrNull()?.id
        return true
    }
    LaunchedEffect(ready, history.loaded) {
        if (!ready) {
            // 前回の内容が、画面より後から届いた (プロセスが終わって戻ったとき)
            if (!placed) back?.id?.let { placeIndexOf(history, store.resolveSent(it)) }?.let { listState.scrollToItem(it, back.offset); placed = true }
            val newest = history.messages.firstOrNull()?.id
            snapshotFlow {
                val shown = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key
                // まだ並んでいなければ、一覧の番号で見る。並ぶのを待つと、その前に最新が届いたときに、動いていないことを覚え損ねる (D-165)
                val atNewest = if (shown == null) listState.firstVisibleItemIndex == 0 else shown == newest
                if (!history.fromCache) null else (!atNewest || listState.firstVisibleItemScrollOffset > 0) to shown as? String
            }.collect { if (it != null) { movedInCache = it.first; shownInCache = it.second } }
        }
        // 指定のメッセージへ飛ぶとき (jumpTo) は、飛び終えたところで既読にしてよくなる ([jump])
        if (positioned) { if (jumpTo == null || jumpTo == jumped) readArmed = true; return@LaunchedEffect }
        positioned = true
        try {
            // 戻す先 (最新側ではない所) があれば、未読の始まりより優先する。最新側を見ていたなら無いので、間に届いた未読の始まりに合わせる
            if (back?.id != null && returnTo(back)) return@LaunchedEffect
            if (movedInCache ?: (listState.firstVisibleItemIndex > 0)) return@LaunchedEffect
            // 画面の State (readBefore) ではなくストアから読む。openChannel が今の既読に置き換えた値が State に届くのはこの後で、
            // 前に開いたときの未読の始まり (もう読んだ所) へ戻ってしまう (D-178)
            val before = store.readTimesBefore.value[channelId]
            if (before.isNullOrEmpty()) return@LaunchedEffect
            val firstUnread = history.messages.indexOfLast { ChatStore.isAfter(it.createdAt, before) }
            // 未読が 3 つ以内なら最新から見せるが、長いものが並ぶと未読の始まりが画面の上に隠れるので、そのときは合わせる (D-160)
            if (firstUnread > 2 || (firstUnread >= 0 && (movedInCache == false || listState.firstVisibleItemScrollOffset == 0))) {
                showFromTop(history.messages[firstUnread].id, newerShown = 2)
            }
        } finally {
            readArmed = true
        }
    }

    // ---- つなぎ直しで取り直しても、読んでいた所に留まる (D-196) ----
    val currentJumpTo by rememberUpdatedState(jumpTo)
    DisposableEffect(channelId) {
        val stop = store.observePlace(channelId) {
            val pending = currentJumpTo != null && currentJumpTo != jumped
            when {
                // 位置を合わせる前 (前回の内容で動かした後は別) と、指定の所へ跳ぶ前は、読んでいる所がまだ無い
                pending || (!readArmed && movedInCache != true) -> null
                listState.isAtBottom && history.atEnd -> null
                else -> listState.layoutInfo.readingSpan(history)
            }
        }
        onDispose { stop() }
    }
    val lastShown = remember(channelId) { ShownHistory(history) }
    SideEffect {
        val old = lastShown.history
        lastShown.history = history
        if (history.keptPlaceAt == 0 || history.keptPlaceAt == old.keptPlaceAt) return@SideEffect
        // 並べ直す前に行き先を決めるので、別の所がひとこま見えることは無い
        listState.layoutInfo.samePlaceIn(old, history)?.let { (index, offset) -> listState.requestScrollToItem(index, offset) }
        // 最新の近くを読んでいても、「最新へ追う」動きで崩さない
        alignedAtNewest = history.messages.firstOrNull()?.id
    }

    // ---- 未読の始まりへ戻る (docs/UI_PRINCIPLES.md の C-5、D-049・D-150) ----
    // 未読の始まり (開いた時点の既読より新しい、いちばん古いメッセージ) が、読み込んだ範囲のどこにあるか ([unreadTargetOf])
    val latestInChannel by remember(channelId) { store.lastMessage(channelId) }.collectAsStateWithLifecycle()
    val unreadTarget by remember(channelId) {
        derivedStateOf { unreadTargetOf(history, readBefore[channelId], latestInChannel) }
    }
    // 一度画面に出たか。出た後は、上 (古い側) へ読み進めて未読の始まりが下に隠れたときだけ出す
    // 戻ってきたときは、未読の始まりが前と同じなら引き継ぐ (openChannel が、開いた時点の既読を今の既読に置き換える)
    var unreadSeen by remember(channelId) { mutableStateOf(back?.unreadSeenAt != null && back.unreadSeenAt == store.readTimes.value[channelId].orEmpty()) }
    val unreadPlace by remember(channelId) {
        derivedStateOf {
            when (val t = unreadTarget) {
                UnreadTarget.None -> UnreadPlace.None
                // 読み込んだ範囲の外: 古い側は画面の上、新しい側は画面の下に隠れている
                UnreadTarget.Older -> UnreadPlace.Above
                UnreadTarget.Newer -> UnreadPlace.Below
                is UnreadTarget.InWindow -> {
                    val visible = listState.layoutInfo.visibleItemsInfo
                    when {
                        visible.isEmpty() -> UnreadPlace.None
                        visible.any { it.index == t.index } -> UnreadPlace.Visible
                        t.index < visible.first().index -> UnreadPlace.Below
                        else -> UnreadPlace.Above
                    }
                }
            }
        }
    }
    // 押したとき: 開いたときと同じ位置 (未読の始まりの少し下まで見える) へ。読み込んだ範囲の外なら、既読の時刻の前後を読み込み直してから
    var unreadJumping by remember(channelId) { mutableStateOf(false) }
    fun jumpToUnread() {
        if (unreadJumping) return
        scope.launch {
            val t = unreadTarget
            if (t is UnreadTarget.InWindow) { showFromTop(t.messageId, newerShown = 2); return@launch }
            // 読み込み直す間に一覧の先頭 (最新側) が出ても、見ていないので既読にしない (既読は unreadJumping の間は止める)。
            // readArmed は触らない: 位置合わせ (初回の位置・通知からの跳び) の前に押されることがあり、戻すと位置合わせの結果と食い違う (D-150)
            unreadJumping = true
            try {
                store.jumpToUnreadStart(channelId)
                awaitShown()
                val h = store.history(channelId).value
                val after = unreadTargetOf(h, store.readTimesBefore.value[channelId], store.lastMessage(channelId).value)
                if (after is UnreadTarget.InWindow) showFromTop(after.messageId, newerShown = 2)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.toast(e.userMessage())
            } finally {
                unreadJumping = false
            }
        }
    }
    // 跳ぶ前に読んでいた所へ、画面の中の位置まで同じに戻す (D-182)。
    // 途中で一瞬出たものを見たことにしないよう、「未読の始まりへ」と同じ印 (unreadJumping) で既読・新着の件数・自分宛てを止める
    fun returnFromJump() {
        val p = jumpBack.last ?: return
        if (unreadJumping) return
        unreadJumping = true
        scope.launch {
            try {
                val found = store.jumpToMessage(channelId, p.id)
                if (found) {
                    awaitShown()
                    // 戻った所が最新に近くても、「最新へ追う」動きで崩さない
                    alignedAtNewest = history.messages.firstOrNull()?.id
                    listState.scrollToShowTop(p.id, 0, topMargin) { history }
                    val i = history.messages.indexOfFirst { it.id == p.id }
                    if (i >= 0) listState.scrollToItem(i + (if (history.atEnd) 0 else 1), p.offset)
                } else ctx.toast("元の位置のメッセージを取得できませんでした。削除された可能性があります。")
                jumpBack.drop(p)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.toast(e.userMessage()) // 圏外など。つながったら押し直せるよう、覚えたままにする
            } finally {
                unreadJumping = false
            }
        }
    }
    // 自分で読み進めて元の位置まで来たら (通り過ぎても) 忘れる
    LaunchedEffect(jumpBack) {
        snapshotFlow { jumpBack.last?.takeIf { readArmed && !unreadJumping && jumpBack.reached(listState.layoutInfo, history) } }
            .collect { if (it != null) jumpBack.drop(it) }
    }
    // 位置を合わせ終える (readArmed) までは数えない。通知から開くと、飛ぶ前に既読の時刻の前後が一瞬出て、
    // 見ていない未読の始まりが画面に入ることがある (CI の UiScreenshotTest で起きた。D-150)
    LaunchedEffect(unreadPlace, readArmed, unreadJumping) {
        if (readArmed && !unreadJumping && unreadPlace == UnreadPlace.Visible && !unreadSeen) {
            unreadSeen = true
            // 手がかり: 見たことにした時点の、画面の一覧とストアの版 (食い違っていれば、読み込み直す前の一覧で判断している。D-150)
            android.util.Log.i("GiracleUnread", "seen: target=$unreadTarget shown=${history.version} store=${store.history(channelId).value.version}")
        }
    }

    // ---- ページング: 端に近づいたら続きを読む ----
    LaunchedEffect(channelId) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            Triple(first, last, info.totalItemsCount)
        }.distinctUntilChanged().collect { (first, last, total) ->
            val s = store.history(channelId).value
            if (!s.loaded) return@collect
            try {
                if (!s.atTop && total > 0 && last >= total - 8) store.loadOlder(channelId)
                if (!s.atEnd && first <= 3) store.loadNewer(channelId)
            } catch (e: Exception) {
                error = e.userMessage()
            }
        }
    }

    // ---- 既読: 最新を表示しているとき ----
    val atBottom by remember { derivedStateOf { listState.isAtBottom } }
    // 履歴は画面の State (history) から読む。StateFlow の value を直接読むと snapshotFlow が変化に気づかず、
    // 読み込み・取り直しが済んでも既読にし直さないため、未読の丸が残っていた (#153)。
    // 取り直しで一覧の先頭が変わらない (キャッシュに新着が既に入っていた) ときも、キャッシュでなくなったことで既読にする
    LaunchedEffect(channelId) {
        // 「未読の始まりへ」で読み込み直している間 (unreadJumping) は止める (D-150)
        snapshotFlow { ReadKey(atBottom && readArmed && !unreadJumping, history.messages.firstOrNull { !it.pending }?.id, history.atEnd && !history.fromCache) }
            .filter { it.atBottom }
            .collect { store.markRead(channelId) }
    }
    // 自分の送信・新着で最下部にいれば追従する
    val newestId = history.messages.firstOrNull()?.id
    // 背の高い行 (長いメッセージ・画像) を途中まで戻って読んでいるときは、最下部ではないので動かさない (D-160)。
    // 追う動きの途中で次が届いたときは、まだ最下部に着いていなくても追い続ける
    var following by remember(channelId) { mutableStateOf(false) }
    LaunchedEffect(newestId) {
        if (newestId == null) return@LaunchedEffect
        // 開いたときの位置合わせが済んでから決める
        snapshotFlow { readArmed }.first { it }
        if (alignedAtNewest == newestId || !history.atEnd || listState.firstVisibleItemIndex > 1) { following = false; return@LaunchedEffect }
        if (!following && listState.firstVisibleItemScrollOffset >= BOTTOM_SLACK_PX) return@LaunchedEffect
        following = true
        try {
            listState.animateScrollToItem(0)
        } finally {
            // 次の新着で始め直すとき (この効果が取り消された) は、追っている途中のままにする。利用者の指で止められたら、追うのをやめる
            if (isActive) following = false
        }
    }

    // ---- 下に新着があることを「最新へ」のボタンに出す (D-164) ----
    // どこまで見たか。画面に出たいちばん新しいメッセージと、既読の時刻 (別の端末で読んだ・自分が送った) の新しいほう。戻さない
    var seen by remember(channelId) { mutableStateOf(back?.seen) }
    fun sawUntil(time: String, id: String?) {
        if (seen.let { it == null || ChatStore.isAfter(time, it.time) }) seen = SeenUntil(time, id)
    }
    LaunchedEffect(channelId) {
        // 位置を合わせ終えるまでは、一瞬出た最新を見たことに数えない (既読・未読の始まりと同じ)
        snapshotFlow { readArmed }.first { it }
        // 既読の時刻が無い (初めて開いた) チャンネルは、どこからが新着か分からない。開いた時点の最新より後だけを数える
        (store.readTimes.value[channelId]?.takeIf { it.isNotEmpty() } ?: store.lastMessage(channelId).value?.createdAt?.takeIf { seen == null })?.let { sawUntil(it, null) }
        launch { store.readTimes.map { it[channelId] }.distinctUntilChanged().collect { if (!it.isNullOrEmpty()) sawUntil(it, null) } }
        snapshotFlow { if (unreadJumping) null else listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "newer" }?.key }.collect { key ->
            val msgs = history.messages
            val i = msgs.indexOfFirst { it.id == key }
            // 送信中の仮のものの時刻は端末の時計なので、その次の本物で見る
            if (i >= 0) (i..msgs.lastIndex).firstOrNull { !msgs[it].pending }?.let { sawUntil(msgs[it].createdAt, msgs[it].id) }
        }
    }
    val newBelow = remember(channelId) { mutableStateOf<NewBelow?>(null) }
    LaunchedEffect(channelId) {
        // 最下部で新着を追っている間 (following) は、すぐ見えるので出さない。追い始める前と追い終えた直後のひとこまに出てちらつかないよう、出すときだけ少し待つ
        snapshotFlow { seen?.takeIf { !following && !unreadJumping }?.let { newBelowOf(history, it, latestInChannel, me?.id) } }.collectLatest {
            if (it != null && newBelow.value == null) delay(NEW_BELOW_GRACE_MS)
            newBelow.value = it
        }
    }

    // ---- 自分の送信: 読んでいる位置に関係なく、送ったものが見えるところへ送る (#58、D-051) ----
    // Element X と同じ考え方 (docs/RESEARCH.md)。送ったものが画面の外にあると、送れたかを確かめるためにスクロールし直すことになる。
    // 一覧に載るのを待ってから動かす。載る前に動かすと、LazyColumn が今の先頭の行 (キー) に位置を合わせ直し、送ったものが画面の外に残る
    var sentId by remember(channelId) { mutableStateOf<String?>(null) }
    // 動かす処理は効果の外 (画面のスコープ) で走らせる。効果は history.version で始め直すので、
    // 中で動かすと、仮のものが本物に置き換わった (version が進んだ) ときに動きの途中で取り消される (D-078)
    var sentScroll by remember(channelId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    LaunchedEffect(sentId, history.version) {
        val local = sentId ?: return@LaunchedEffect
        // 仮のもの (D-071) が本物へ置き換わっていれば本物を探す。ただし置き換えの知らせ (resolveSent) は、
        // 画面の一覧 (history) が組み直されるより先に届く。本物がまだ一覧に無ければ、一覧にある仮のものへ動く。
        // 本物だけを探すと、仮のものが載っていても次の組み直し (メインが空いた後) まで待つことになる (D-078 の記録)
        val resolved = store.resolveSent(local)
        var id = resolved
        var i = history.messages.indexOfFirst { it.id == resolved }
        if (i < 0 && resolved != local) {
            i = history.messages.indexOfFirst { it.id == local }
            if (i >= 0) id = local
        }
        // 効果が動いた時刻と、そのとき送ったものが一覧にあったか (D-078)
        SendTrace.mark("effect_start", "id=$id v=${history.version} index=$i")
        if (i < 0) return@LaunchedEffect
        sentId = null
        // 一覧の先頭に「新しい側を読み込み中」の行があると、位置が 1 つずれる
        val target = i + (if (history.atEnd) 0 else 1)
        // 遠ければ一気に、近ければ動かして (Element X と同じく 10 行を境にする)
        val jump = kotlin.math.abs(listState.firstVisibleItemIndex - target) > 10
        // 送信が見えるまでの内訳の記録 (#70)。e2e の reply がこれを読む
        SendTrace.mark("in_list", "id=$id index=$i first=${listState.firstVisibleItemIndex} target=$target jump=$jump")
        sentScroll?.cancel()
        sentScroll = scope.launch {
            try {
                if (jump) listState.scrollToItem(target) else listState.animateScrollToItem(target)
                SendTrace.mark("scroll_done", "first=${listState.firstVisibleItemIndex}")
                withFrameNanos { }
                SendTrace.mark("frame", "first=${listState.firstVisibleItemIndex}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                SendTrace.mark("scroll_cancelled", "first=${listState.firstVisibleItemIndex}")
                throw e
            }
        }
    }
    val onSent: (String) -> Unit = { id ->
        sentId = id
        jumpBack.clear()
        // 最新側を読み込んでいないときと、キャッシュを出しているとき (取り直しに失敗した後。D-047) は、
        // 送ったものは一覧に載らない (addMessage が足さない)。最新を読み込み直す。
        // 読み込み直さないと、後の再同期で載ったときに、そのとき読んでいる位置から急に動いてしまう (レビューの指摘)
        val h = store.history(channelId).value
        if (!h.atEnd || h.fromCache) scope.launch {
            try {
                store.jumpToLatest(channelId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                sentId = null
                ctx.toast(e.userMessage())
            }
        }
    }

    // ---- 自分宛て (メンション・返信) は、画面で見たら受信箱から外す (D-167) ----
    // [seen] は「いちばん新しく見たもの」だけなので、「最新へ」で飛び越した途中のものを見分けられない。行ごとに見る
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(channelId, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            store.inbox.map { l -> l.mapNotNullTo(HashSet()) { i -> i.message.id.takeIf { i.message.channelId == channelId } } }
                .distinctUntilChanged()
                .collectLatest { ids ->
                    // 自分宛てが無い間 (ふだん) は、スクロールのたびの計算をしない
                    if (ids.isEmpty()) return@collectLatest
                    snapshotFlow { if (readArmed && !unreadJumping) listState.layoutInfo.wellShown(ids) else emptyList() }
                        .collectLatest { shown ->
                            if (shown.isEmpty()) return@collectLatest
                            delay(MENTION_SEEN_MS)
                            // 受信箱が変わるとこの処理は始め直しになるので、外で送る
                            shown.forEach { scope.launch { store.readInbox(it) } }
                        }
                }
        }
    }

    // 離れるときに残す状態 (D-178)
    SideEffect {
        keeper.take = {
            val pending = jumpTo != null && jumpTo != jumped
            val at = when {
                // まだ跳んでいなければ、戻ったときに跳ぶ
                pending -> null
                // 位置を合わせ終える前に離れたら、前に残したものをそのまま
                !readArmed && movedInCache != true -> back?.id?.let { it to back.offset }
                // 最新側を見ていたら位置は残さない。戻ったときに、間に届いた未読の始まりへ合わせる
                atBottom && history.atEnd -> null
                else -> listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "newer" && it.key != "top" }?.let { it.key as String to (-it.offset).coerceAtLeast(0) }
            }
            ReadingPlace(
                id = at?.first, offset = at?.second ?: 0, jumped = jumped, seen = seen,
                unreadSeenAt = if (unreadSeen) readBefore[channelId].orEmpty() else null,
            )
        }
    }

    // すべらせて返信できるのは、参加しているチャンネルだけ (入力欄があるとき)
    val cb = remember(channelId, joined) {
        MessageCallbacks(
            onLongPress = { actionsFor = it },
            onUserClick = { userSheet = it },
            onChannelClick = { nav.openChannel(it) },
            onMessageLink = { ch, id -> if (ch == channelId) scope.launch { jump(id) } else nav.openChannel(ch, id) },
            onToggleReaction = { m, code -> scope.launch { runCatching { store.toggleReaction(m, code) }.onFailure { ctx.toast(it.userMessage()) } } },
            onReactionLongPress = { m, code -> whoReacted = m to code },
            onImageClick = { viewing = it },
            onFileOpen = { graph.openFiles.open(scope, ctx, lifecycle, it, saveFile) },
            onFileDownload = { saveFile(it) },
            onExpand = { m, open, grow ->
                openedLong = if (open) openedLong + m.id else openedLong - m.id
                // 一覧は下端を基準に並ぶので、行が伸びると続きではなく終わりが見える。伸びる分だけ同時にずらし、読んでいた行をその場に残す。
                // 閉じるときは、下端の基準のまま縮むので、押した所と下のメッセージが動かない
                if (open) listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset + grow)
            },
            onSwipeReply = if (joined) { m -> reply.set(m); edits.pause(); inputFocusSignal++ } else null,
            onPickReaction = { m -> pickerFor = m },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = { nav.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
                title = {
                    Column(Modifier.clickable { nav.push(Screen.ChannelSettings(channelId)) }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (channel?.viewableRole?.isNotEmpty() == true) Icons.Default.Lock else AppIcons.Tag, null, Modifier.size(18.dp))
                            Text(channel?.name ?: "…", maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                        }
                        // 接続が切れている間は、題名の下の行 (説明) を接続の知らせに差し替える (Telegram と同じ形。一覧の場所を取らない、P-5。D-073)。
                        // 読み込みに失敗した帯 (D-057) が出ている間は、そちらが知らせるので重ねない
                        val notice = connection.shortLabel?.takeIf { !loadFailedBanner }
                        if (notice != null) {
                            Text(
                                notice, Modifier.testTag(TestTags.CONNECTION_NOTICE), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = if (connection == com.giracle.android.ui.common.ConnectionNotice.Reconnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        } else if (showUpdating) {
                            // Telegram の「Updating...」と同じ置き方 (RESEARCH.md 2026-11-29)。前回の内容が最新とは限らないことを知らせる。読む・書くは止めない (P-2)
                            Text(
                                "更新中…", Modifier.testTag(TestTags.CHANNEL_UPDATING), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (!channel?.description.isNullOrBlank()) {
                            Text(channel.description, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { runCatching { store.setMuted(channelId, channelId !in muted) }.onFailure { ctx.toast(it.userMessage()) } } }) {
                        if (channelId in muted) Icon(AppIcons.NotificationsOff, "ミュート解除") else Icon(Icons.Default.Notifications, "ミュート")
                    }
                    // ピン留めが 1 件以上あるチャンネルでだけ出す (ピンを使わないチャンネルの題名を狭めない。D-091)
                    if (pinSupported == true && hasPins[channelId] == true) {
                        IconButton(onClick = { showPins = true }, modifier = Modifier.testTag(TestTags.CHANNEL_PINS)) { Icon(AppIcons.Pin, "ピン留め一覧") }
                    }
                    IconButton(onClick = { nav.push(Screen.Search(channelId = channelId)) }) { Icon(Icons.Default.Search, "このチャンネルを検索") }
                    IconButton(onClick = { nav.push(Screen.ChannelSettings(channelId)) }) { Icon(Icons.Default.Info, "チャンネル情報") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).imePadding()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!history.loaded) {
                    if (error != null) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(error!!)
                        TextButton(onClick = { error = null; scope.launch { runCatching { store.openChannel(channelId) }.onFailure { error = it.userMessage() } } }) { Text("再試行") }
                    } else CircularProgressIndicator(Modifier.align(Alignment.Center))
                } else {
                    val messages = history.messages
                    val before = readBefore[channelId]
                    LazyColumn(state = listState, reverseLayout = true, modifier = Modifier.fillMaxSize().testTag(TestTags.CHANNEL_MESSAGES)) {
                        if (!history.atEnd) item(key = "newer", contentType = "loader") { Loader() }
                        itemsIndexed(messages, key = { _, m -> m.id }, contentType = { _, m -> if (m.isSystemMessage) "sys" else "msg" }) { i, m ->
                            // 仮のもの (D-071) の行を初めて組み立てた時刻。送信の続きより後に回っているかを見る (D-078)
                            if (m.pending) remember(m.id) { SendTrace.mark("row_local", "id=${m.id}") }
                            val older = messages.getOrNull(i + 1)
                            val newer = messages.getOrNull(i - 1)
                            val newLine = isNewLineBelow(m, newer, before, me?.id)
                            MessageItem(
                                m = m,
                                showHeader = !sameSender(m, older) || m.replyingMessageId != null,
                                showDate = older == null || !com.giracle.android.ui.common.sameDay(m.createdAt, older.createdAt),
                                newLineBelow = newLine,
                                // 長押しのメニューを開いている間は、選んだ行も色を変えて見せる (#75、D-131)
                                highlighted = m.id == highlight || m.id == actionsFor?.id,
                                gap = settings.messageGapLevel,
                                cb = cb,
                                opened = m.id in openedLong,
                            )
                        }
                        item(key = "top", contentType = "loader") {
                            if (history.atTop) Text("履歴の末端まで到達しました。", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            else Loader()
                        }
                    }
                    val farFromLatest = remember { derivedStateOf { listState.firstVisibleItemIndex > 10 } }
                    // 未読の始まりが下に隠れたとき (上へ読み進めた後) と、まだ一度も見ていないのに画面の外にあるとき
                    val showUnread = unreadPlace == UnreadPlace.Below || (unreadPlace == UnreadPlace.Above && !unreadSeen)
                    Column(
                        // 押せる範囲は見た目の周り 4dp まで (SmallFab48) なので、余白と間隔を 4dp ずつ減らして見た目の位置を保つ
                        Modifier.align(Alignment.BottomEnd).padding(12.dp),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // いちばん上に置く。出たり消えたりしても、下の 2 つの場所が動かない
                        if (jumpBack.last != null) {
                            SmallFab48(onClick = { returnFromJump() }, modifier = Modifier.testTag(TestTags.CHANNEL_JUMP_BACK)) {
                                Text(
                                    "元の位置へ", Modifier.padding(horizontal = 12.dp).semantics { contentDescription = "元の位置へ。跳ぶ前に読んでいた所に戻ります" },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                        if (showUnread) {
                            SmallFab48(
                                onClick = { jumpToUnread() },
                                modifier = Modifier.testTag(TestTags.CHANNEL_JUMP_UNREAD),
                            ) { Text("未読の始まりへ", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelLarge) }
                        }
                        JumpToLatestButton(!history.atEnd, farFromLatest, newBelow) {
                            jumpBack.clear()
                            scope.launch {
                                if (!store.history(channelId).value.atEnd) runCatching { store.jumpToLatest(channelId) }
                                listState.scrollToItem(0)
                            }
                        }
                    }
                }
            }
            if (joined) {
                Box(Modifier.navigationBarsPadding()) {
                    Composer(channelId, inputFocusSignal, onSent)
                }
            } else if (channel != null && me != null) { // 自分の情報が届くまでは、参加しているか分からない (D-207)
                Surface(tonalElevation = 2.dp) {
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("チャンネルプレビュー中", Modifier.weight(1f))
                        Button(onClick = { scope.launch { runCatching { graph.api.joinChannel(channelId) }.onFailure { ctx.toast(it.userMessage()) } } }) { Text("参加する") }
                    }
                }
            }
        }
    }

    // ---- メッセージの操作 (長押し) ----
    actionsFor?.let { m ->
        ModalBottomSheet(onDismissRequest = { actionsFor = null }) {
            val u = rememberUser(m.userId)
            Column(Modifier.exposeTestTags().testTag(TestTags.MESSAGE_ACTIONS).padding(bottom = 24.dp)) {
                Text("${u?.name ?: ""} ・ ${fullTime(m.createdAt)}", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // 選んだメッセージの本文。続けて送られた短い行は隣と接していて押し間違えやすいので、操作する前に確かめられるようにする (#75、D-131)
                val preview = remember(m) { actionPreview(store.plainText(m.content), m.files.map { it.actualFileName }) }
                if (preview.isNotEmpty()) Text(
                    preview, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag(TestTags.MESSAGE_ACTIONS_PREVIEW),
                    style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                // よく使うリアクション
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    val quick = remember { (RecentEmoji.get(ctx) + listOf("thumbsup", "heart", "joy", "eyes", "pray", "tada")).distinct().take(6) }
                    for (code in quick) Box(Modifier.size(44.dp).clickable { cb.onToggleReaction(m, code); RecentEmoji.push(ctx, code); actionsFor = null }, contentAlignment = Alignment.Center) { EmojiView(code, 28.dp) }
                    Box(Modifier.size(44.dp).testTag(TestTags.MESSAGE_ACTIONS_EMOJI_PICKER).clickable { pickerFor = m; actionsFor = null }, contentAlignment = Alignment.Center) { Icon(AppIcons.Mood, "絵文字を選ぶ") }
                }
                HorizontalDivider()
                if (joined) Action(AppIcons.Reply, "返信", tag = TestTags.MESSAGE_ACTIONS_REPLY) { reply.set(m); edits.pause(); actionsFor = null; inputFocusSignal++ }
                Action(AppIcons.Link, "リンクをコピー") {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("link", "&<${m.channelId}:${m.id}>"))) }
                    ctx.toast("リンクをコピーしました"); actionsFor = null
                }
                // 本文が無い (添付だけの) ときは、コピーするものが無いので出さない
                if (m.content.isNotBlank()) Action(
                    AppIcons.Copy, "本文をコピー",
                    // 別の行にするとメニューが長くなり、下の操作が画面の外へ押し出されるので、同じ行の右端に置く (D-163)
                    trailing = {
                        TextButton(
                            onClick = { selectText = store.visibleText(m.content); actionsFor = null },
                            // 読み上げでは単独で読まれ、「一部だけ」では何の一部か分からないので、言い足す
                            modifier = Modifier.testTag(TestTags.MESSAGE_ACTIONS_SELECT_TEXT).semantics { contentDescription = "本文の一部だけをコピー" },
                        ) { Text("一部だけ") }
                    },
                ) {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("text", store.plainText(m.content)))) }
                    actionsFor = null
                }
                if (pinSupported == true) Action(AppIcons.Pin, if (m.pinned) "ピン留めを外す" else "ピン留めする", tag = TestTags.MESSAGE_ACTIONS_PIN) {
                    val pin = !m.pinned
                    actionsFor = null
                    scope.launch {
                        runCatching { store.setPinned(m, pin) }
                            .onSuccess { ctx.toast(if (pin) "ピン留めしました" else "ピン留めを外しました") }
                            .onFailure { ctx.toast(if (pin) "ピン留めできませんでした: ${it.userMessage()}" else "ピン留めを外せませんでした: ${it.userMessage()}") }
                    }
                }
                if (m.files.isNotEmpty()) Action(Icons.Default.Share, if (m.files.size == 1) "添付を共有" else "添付 (${m.files.size} 件) を共有") {
                    shareFiles(m.files); actionsFor = null
                }
                // 編集は入力欄で行うので、入力欄が無い (参加していない) チャンネルでは出さない。出すと選んでも何も起きず、編集の状態だけが残っていた
                if (joined && m.userId == me?.id) Action(Icons.Default.Edit, "編集") { edits.start(m); actionsFor = null; inputFocusSignal++ }
                if (m.userId == me?.id || store.can("manageUser")) Action(Icons.Default.Delete, "削除", danger = true) { confirmDelete = m; actionsFor = null }
            }
        }
    }
    pickerFor?.let { m ->
        ModalBottomSheet(onDismissRequest = { pickerFor = null }) {
            EmojiPicker(Modifier.exposeTestTags()) { code ->
                val mine = m.reactionSummary.count { it.includingYou }
                val already = m.reactionSummary.any { it.emojiCode == code && it.includingYou }
                if (!already && mine >= 10) ctx.toast("同一ユーザーによるリアクションは10個までです。")
                else cb.onToggleReaction(m, code)
                pickerFor = null
            }
        }
    }
    confirmDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("メッセージを削除しますか？") },
            text = { Text(store.summaryOf(m), maxLines = 4, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch { runCatching { store.deleteMessage(m) }.onSuccess { edits.discard(m.id) }.onFailure { ctx.toast(it.userMessage()) } }
                }) { Text("削除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("キャンセル") } },
        )
    }
    selectText?.let { SelectTextDialog(it) { selectText = null } }
    whoReacted?.let { (m, code) -> WhoReactedDialog(m, code, onUser = { userSheet = it; whoReacted = null }) { whoReacted = null } }
    viewing?.let { f ->
        ImageViewer(f, graph.api.fileUrl(f.id), onDismiss = { viewing = null }, onSave = { saveFile(f) }, onShare = { shareFiles(listOf(f)) })
    }
    userSheet?.let { UserSheet(it) { userSheet = null } }
    if (showPins) PinsSheet(channelId, onJump = { id -> showPins = false; scope.launch { jump(id) } }, onDismiss = { showPins = false })
}

/**
 * 上に別の画面を重ねている間に残す、チャンネルの画面の状態 (D-178)。
 * [id] は一番下に見えていたメッセージ (最新側を見ていたら null)、[offset] はその下端が画面の下に隠れている量 (px)、
 * [jumped] は跳び終えた指定、[unreadSeenAt] は未読の始まりを見たときの、開いた時点の既読の時刻
 */
private class ReadingPlace(val id: String?, val offset: Int, val jumped: String?, val seen: SeenUntil?, val unreadSeenAt: String?)

/** [back] は離れる前の状態 (開き直したら null)。[take] は、保存するときに今の状態を作る */
private class PlaceKeeper(val back: ReadingPlace?) {
    var take: () -> ReadingPlace? = { back }

    companion object {
        val saver = Saver<PlaceKeeper, ArrayList<Any?>>(
            save = { k -> k.take()?.run { arrayListOf(id, offset, jumped, seen?.time, seen?.id, unreadSeenAt) } },
            restore = { v ->
                fun s(i: Int) = v[i] as String?
                PlaceKeeper(ReadingPlace(s(0), v[1] as Int, s(2), s(3)?.let { SeenUntil(it, s(4)) }, s(5)))
            },
        )
    }
}

/** [id] の行の、一覧の中の番号。無ければ null */
private fun placeIndexOf(history: HistoryState, id: String): Int? =
    // 一覧の先頭に「新しい側を読み込み中」の行があると、位置が 1 つずれる
    history.messages.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { it + (if (history.atEnd) 0 else 1) }

/** 最下部を見ているとみなす、下端からのずれ (px) */
private const val BOTTOM_SLACK_PX = 200

/** 今の履歴 [history] の中身が一覧に並ぶまで待つ。まだなら、先に [near] 番目へ動かしておく */
private suspend fun LazyListState.awaitLaidOut(near: () -> Int, history: () -> HistoryState) {
    fun shown(): Boolean {
        val msgs = history().messages
        val from = if (history().atEnd) 0 else 1
        val visible = layoutInfo.visibleItemsInfo
        return layoutInfo.totalItemsCount == msgs.size + from + 1 && visible.isNotEmpty() &&
            visible.all { it.key == (if (it.index < from) "newer" else msgs.getOrNull(it.index - from)?.id ?: "top") }
    }
    // 読み込み直した直後は、一覧がまだ前の中身で並んでいることがある。そこで高さを見ると別の行に合わせてしまうので、今の中身が並ぶまで待つ。
    // 時間では打ち切らない: 合わせる前に戻ると、呼び元が既読にしてよいことにする。待つ間に届いたものも含めて比べるので、並べばすぐ終わる
    if (!shown()) {
        requestScrollToItem(near())
        snapshotFlow { shown() }.first { it }
    }
}

/**
 * 今の履歴 [history] の [id] のメッセージが見えるところへ動かす。下に [newerShown] 個ぶん新しいものを見せ、それで上端が画面からはみ出すなら、
 * 上端を画面の上 (すき間 [margin]) に合わせて true を返す。長いメッセージを頭から読めるように (D-160)
 */
private suspend fun LazyListState.scrollToShowTop(id: String, newerShown: Int, margin: Int, history: () -> com.giracle.android.data.HistoryState): Boolean {
    fun index() = history().messages.indexOfFirst { it.id == id }
    // 一覧の先頭に「新しい側を読み込み中」の行があると、位置が 1 つずれる
    fun loader() = if (history().atEnd) 0 else 1
    awaitLaidOut({ (index() + loader() - newerShown).coerceAtLeast(0) }, history)
    val index = index()
    if (index < 0) return false
    val lazyIndex = index + loader()
    scrollToItem((lazyIndex - newerShown).coerceAtLeast(0))
    // 下から並べているので、位置は下端から数える
    fun item() = layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }
    val height = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset
    if (item()?.let { it.offset + it.size <= height } == true) return false
    scrollToItem(lazyIndex)
    val size = item()?.size ?: return false
    scrollToItem(lazyIndex, size + margin - height)
    return true
}

/**
 * 「最新へ」のボタン。まだ見ていない新着が下にあれば「新着 3」を付け、近くにいても出す (D-164)。
 * 件数が変わったときに画面全体を組み直さないよう、State のまま受けてここで読む
 */
@Composable
private fun JumpToLatestButton(always: Boolean, far: State<Boolean>, newBelow: State<NewBelow?>, onClick: () -> Unit) {
    val new = newBelow.value
    if (!always && !far.value && new == null) return
    val colors = MaterialTheme.colorScheme
    SmallFab48(
        onClick, Modifier.testTag(TestTags.CHANNEL_JUMP_LATEST),
        color = if (new != null) colors.primary else FloatingActionButtonDefaults.containerColor,
    ) {
        if (new == null) Icon(AppIcons.ArrowDown, "最新へ")
        else Row(
            Modifier.padding(start = 8.dp, end = 12.dp).clearAndSetSemantics { contentDescription = new.spoken },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(AppIcons.ArrowDown, null)
            Text(new.label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun Loader() {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
}

@Composable
private fun Action(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, danger: Boolean = false, tag: String? = null, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val c = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    ListItem(
        leadingContent = { LegacyListLeading { Icon(icon, null, tint = c) } },
        trailingContent = trailing,
        modifier = Modifier.then(if (tag != null) Modifier.testTag(tag) else Modifier).clickable(onClick = onClick),
        shapes = legacyListItemShapes(),
    ) { Text(label, color = c) }
}

@Composable
private fun WhoReactedDialog(m: Message, code: String, onUser: (String) -> Unit, onDismiss: () -> Unit) {
    val graph = LocalGraph.current
    var page by remember { mutableStateOf(1) }
    val ids by produceState<List<String>?>(null, page) {
        val got = runCatching { graph.api.whoReacted(m.id, code, page) }.getOrDefault(emptyList())
        value = (value ?: emptyList()) + got
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { EmojiView(code, 24.dp); Text(code, style = MaterialTheme.typography.titleSmall) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (ids == null) CircularProgressIndicator()
                ids?.distinct()?.forEach { id ->
                    val u = rememberUser(id)
                    Row(Modifier.fillMaxWidth().clickable { onUser(id) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Avatar(id, 28.dp); Text(u?.name ?: "…")
                    }
                }
                val total = m.reactionSummary.firstOrNull { it.emojiCode == code }?.count ?: 0
                if ((ids?.size ?: 0) in 1 until total) TextButton(onClick = { page++ }) { Text("もっと見る") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

/**
 * 画像の全画面表示。ピンチ・ダブルタップで拡大し、拡大中は画像の外まで動かせない。タップで閉じる。
 * 拡大しても粗くならないよう、画面の 2 倍 (長辺 4096px まで) の大きさで読み込む。上の「保存」で端末に保存する
 */
@Composable
fun ImageViewer(f: FileAttached, url: String, onDismiss: () -> Unit, onSave: () -> Unit, onShare: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val ctx = LocalContext.current
        var scale by remember { mutableStateOf(1f) }
        var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        var box by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
        // 画像そのものの大きさ (読み込めたら分かる)。画面に収めたとき (Fit) の表示の大きさを求めるのに使う
        var intrinsic by remember { mutableStateOf<androidx.compose.ui.geometry.Size?>(null) }
        // 拡大した分だけ動かせる。上限は「表示している画像の大きさ × 倍率 - 画面の大きさ」の半分。
        // 画面と縦横比が違う画像 (上下・左右に余白が出る) でも、画像の端より外へは動かない
        fun clamp(o: androidx.compose.ui.geometry.Offset, s: Float): androidx.compose.ui.geometry.Offset {
            val bw = box.width.toFloat()
            val bh = box.height.toFloat()
            val i = intrinsic
            val (dw, dh) = if (i != null && i.width > 0f && i.height > 0f) {
                val fit = minOf(bw / i.width, bh / i.height)
                i.width * fit to i.height * fit
            } else bw to bh
            val mx = ((dw * s - bw) / 2f).coerceAtLeast(0f)
            val my = ((dh * s - bh) / 2f).coerceAtLeast(0f)
            return androidx.compose.ui.geometry.Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
        }
        // 画面の大きさは最初から分かる値 (displayMetrics) を使い、開いた直後に読み直さないようにする
        val maxSide = remember {
            val dm = ctx.resources.displayMetrics
            (maxOf(dm.widthPixels, dm.heightPixels) * 2).coerceIn(1024, 4096)
        }
        // INEXACT: 元より大きくは読まない (小さい画像を 4096px に引き伸ばしてメモリを使わない)
        val req = remember(url, maxSide) {
            coil3.request.ImageRequest.Builder(ctx).data(url).size(maxSide).precision(coil3.size.Precision.INEXACT).httpHeaders(urgentImageHeaders)
                // 一覧の小さい画像と、キャッシュを分ける (一覧が、ここで読んだ大きい画像を使い回してメモリを握り続けないように)
                .memoryCacheKey("$url#full").build()
        }
        val painter = rememberAsyncImagePainter(
            req, contentScale = ContentScale.Fit,
            onSuccess = { st ->
                intrinsic = st.painter.intrinsicSize
                // 読み込む前に拡大していたら、画像の大きさが分かったところで動かせる幅に収め直す
                offset = clamp(offset, scale)
            },
        )
        val state by painter.state.collectAsStateWithLifecycle()
        val failure = imageFailureOf(state)
        RetryOnReconnect(failure, LocalGraph.current.ws.state) { painter.restart() }
        Box(
            Modifier.fillMaxSize().exposeTestTags().testTag(TestTags.IMAGE_VIEWER).background(Color.Black)
                .onSizeChanged { box = it; offset = clamp(offset, scale) }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onDismiss() },
                        onDoubleTap = { p ->
                            if (scale > 1f) { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero }
                            else {
                                // 押した所を中心に 2.5 倍にする
                                val s = 2.5f
                                val c = androidx.compose.ui.geometry.Offset(box.width / 2f, box.height / 2f)
                                scale = s
                                offset = clamp((c - p) * (s - 1f), s)
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else clamp(offset + pan, scale)
                    }
                },
        ) {
            Image(
                painter, f.actualFileName, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
            )
            // 失敗したら一覧と同じ印を出す。背景を押すと閉じるので、出し直しは印を押したときだけ (#129、D-076)
            ImageFailureMark(failure, Modifier.align(Alignment.Center), onDark = true, onRetry = { painter.restart() })
            Row(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onShare) { Icon(Icons.Default.Share, "共有", tint = Color.White) }
                IconButton(onClick = onSave) { Icon(AppIcons.Download, "保存", tint = Color.White) }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "閉じる", tint = Color.White) }
            }
        }
    }
}

private val LazyListState.isAtBottom get() = firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset < BOTTOM_SLACK_PX

/** 未読の始まりが、画面のどこにあるか (一覧は新しいものが下) */
private enum class UnreadPlace { None, Visible, Above, Below }

/** 未読の始まりが、読み込んだ範囲のどこにあるか (D-150) */
internal sealed interface UnreadTarget {
    /** 未読の始まりが無い・分からない */
    data object None : UnreadTarget
    /** 読み込んだ範囲にある。[index] は一覧 (LazyColumn) での位置 */
    data class InWindow(val index: Int, val messageId: String) : UnreadTarget
    /** 読み込んだ範囲より古い側にある (通知から新しいメッセージへ飛んだ後・「最新へ」の後など) */
    data object Older : UnreadTarget
    /** 読み込んだ範囲より新しい側にある (古いメッセージへ飛んだ後・上へ読み進めて新しい側を捨てた後) */
    data object Newer : UnreadTarget
}

/**
 * 未読の始まり (開いた時点の既読の時刻 [before] より新しい、いちばん古いメッセージ) の場所。
 * [latest] はチャンネルの最後の発言 (新しい側に未読があるかを見る。分からなければ null)。
 * 既読の時刻が無い (開いたことが無い) とき・キャッシュを出している (切れていた間の投稿が無い。D-047) ときは分からない
 */
internal fun unreadTargetOf(history: HistoryState, before: String?, latest: Message?): UnreadTarget {
    if (before.isNullOrEmpty() || !history.loaded || history.fromCache) return UnreadTarget.None
    val msgs = history.messages
    if (msgs.isEmpty()) return UnreadTarget.None
    val i = msgs.indexOfLast { ChatStore.isAfter(it.createdAt, before) }
    return when {
        // 読み込んだものはどれも既読側。新しい側に未読があるときだけ、そちらにある
        i < 0 -> if (!history.atEnd && latest != null && ChatStore.isAfter(latest.createdAt, before)) UnreadTarget.Newer else UnreadTarget.None
        // いちばん古いものまで未読で、さらに古い側がある: 未読の始まりはもっと古い側にある
        i == msgs.lastIndex && !history.atTop -> UnreadTarget.Older
        // 一覧の先頭に「新しい側を読み込み中」の行があると、位置が 1 つずれる
        else -> UnreadTarget.InWindow(i + (if (history.atEnd) 0 else 1), msgs[i].id)
    }
}

/**
 * 新着線を [m] の行の下 (次に新しい [newer] との間) に引くか。[m] が既読の最後 (開いた時点の既読の時刻 [before] ちょうど) で、その次が未読のとき。
 * 読み込んだ範囲は途切れないので、最新側をまだ読み込んでいなくても、引く場所は変わらない (#287、D-152)。
 * 次が自分 ([myId]) の発言なら引かない。送った直後は、WebSocket で届いて [before] が進むまで、自分の発言が既読の最後の次に並ぶ
 */
internal fun isNewLineBelow(m: Message, newer: Message?, before: String?, myId: String?): Boolean =
    !before.isNullOrEmpty() && m.createdAt == before && newer != null && newer.createdAt != before && newer.userId != myId

/** どこまで見たか。[id] はその時刻のメッセージ (既読の時刻から決めたときは null) */
internal data class SeenUntil(val time: String, val id: String?)

/** まだ見ていない新着が下にある (D-164)。[count] は件数で、最新まで読み込んでいなくて分からなければ null */
internal data class NewBelow(val count: Int?) {
    val label get() = when { count == null -> "新着"; count > 99 -> "新着 99+"; else -> "新着 $count" }
    /** 読み上げ。押すとどうなるかを先に言う */
    val spoken get() = if (count == null) "最新へ。新着があります" else "最新へ。新着 $count 件"
}

/**
 * [seen] より新しい、まだ見ていない発言が下にあるか。自分 ([myId]) の発言・送信中のもの・システムメッセージは数えない。
 * 今の一覧から毎回数えるので、消された発言は減り、取り直し・つなぎ直しで入った分は増える。
 * 最新まで読み込んでいないときは件数を出さず、読み込んだ範囲かチャンネルの最後の発言 [latest] で、有るかだけを見る。
 * [latest] は 1 件しか分からず、システムメッセージの前に発言があったかもしれないので、システムメッセージでも有ることにする
 */
internal fun newBelowOf(history: HistoryState, seen: SeenUntil, latest: Message?, myId: String?): NewBelow? {
    val msgs = history.messages
    // 見たものが一覧にあれば、その手前まで。無ければ (消された・時刻しか分からない) 時刻で比べる
    val at = if (seen.id == null) -1 else msgs.indexOfFirst { it.id == seen.id }
    var n = 0
    for (i in msgs.indices) {
        val m = msgs[i]
        if (i == at) break
        if (m.pending) continue
        if (at < 0 && !ChatStore.isAfter(m.createdAt, seen.time)) break
        if (m.userId != myId && !m.isSystemMessage) n++
    }
    if (history.atEnd) return if (n > 0) NewBelow(n) else null
    val more = latest != null && latest.userId != myId && ChatStore.isAfter(latest.createdAt, seen.time)
    return if (n > 0 || more) NewBelow(null) else null
}

/**
 * [ids] のうち、中身を読める程度に見えている行のキー。行の半分以上か、画面より長い行なら画面の半分以上が見えているもの
 * (端に少しのぞいただけでは数えない)
 */
private fun LazyListLayoutInfo.wellShown(ids: Set<String>): List<String> {
    val height = viewportEndOffset - viewportStartOffset
    return visibleItemsInfo.mapNotNull { row ->
        val shown = minOf(row.offset + row.size, viewportEndOffset) - maxOf(row.offset, viewportStartOffset)
        (row.key as? String)?.takeIf { it in ids && shown * 2 >= minOf(row.size, height) }
    }
}

/** 自分宛ての発言を見たことにするまでの間。スクロールで通り過ぎた・位置を合わせる途中で一瞬出ただけのものを数えない (D-167) */
private const val MENTION_SEEN_MS = 500L

/** 「新着」を出すまでの間。最下部で新着を追い始める・追い終えるときの数こまより長く、読んでいる人が遅れを感じない短さ (D-164) */
private const val NEW_BELOW_GRACE_MS = 100L

/** 既読にし直す契機 (#153): 最下部にいるか・最新のメッセージ・最新側をサーバーから読み込み済みか */
private data class ReadKey(val atBottom: Boolean, val newestId: String?, val fresh: Boolean)

/**
 * 取り直しが始まってから「更新中…」を出すまでの時間 (D-094)。速い回線の取り直し (e2e の速い・遅い回線で数百 ms) では出さず、
 * 往復に秒かかる回線では出す。接続の知らせの 3 秒 (D-073) より短いのは、最新でないものを見せている間を早く知らせたいため
 */
private const val UPDATING_GRACE_MS = 1_000L

/**
 * 長押しのメニューの先頭に出す、選んだメッセージの中身 (#75、D-131)。本文の空白をまとめて 1 続きにし、
 * 本文が無い (添付だけの) ときは添付の名前を出す。どちらも無ければ空
 */
internal fun actionPreview(text: String, fileNames: List<String>): String {
    val body = text.trim().replace(Regex("\\s+"), " ")
    if (body.isNotEmpty()) return body
    return fileNames.filter { it.isNotBlank() }.joinToString("、")
}
