package com.giracle.android.notify

import coil3.network.httpHeaders
import com.giracle.android.data.net.urgentImageHeaders
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.LruCache
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.giracle.android.ui.ChannelShortcuts
import kotlinx.coroutines.withTimeoutOrNull
import com.giracle.android.AppGraph
import com.giracle.android.GiracleApp
import com.giracle.android.MainActivity
import com.giracle.android.R
import com.giracle.android.data.ChatStore
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.OutboxItem
import com.giracle.android.data.NoticePhoto
import com.giracle.android.data.Revision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Android の通知。
 * - WebSocket で受け取ったメンション・返信・(設定次第で) 全新着を、アプリが背面にあるときだけ通知にする
 *   (前面にあるときは画面内のバナーで知らせる。Root.kt)
 * - アプリを閉じているときは、プッシュ通知 ([PushServiceImpl]、D-019) から呼ばれる
 * 通知には「返信」「既読にする」のボタンを付ける ([NotificationActionReceiver]、D-022)。
 */
object Notifier {
    const val CH_MESSAGES = "messages"
    const val CH_CONNECTION = "connection"
    // プッシュと WebSocket の両方から同時に呼ばれるので、番号はスレッドをまたいで重ならないようにする
    private val nextId = java.util.concurrent.atomic.AtomicInteger(1000)

    fun init(context: Context, graph: AppGraph) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_MESSAGES, "メッセージ", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "メンション・返信・新着メッセージ"
        })
        nm.createNotificationChannel(NotificationChannel(CH_CONNECTION, "接続の維持", NotificationManager.IMPORTANCE_MIN).apply {
            description = "バックグラウンドで接続を保っている間に表示されます"
            setShowBadge(false)
        })
        graph.scope.launch {
            graph.storeFlow.collectLatest { store ->
                store.notices.collect { n -> if (!store.appInForeground) post(context, n) }
            }
        }
        graph.scope.launch {
            // 別の端末で既読にした (既読時刻が通知のメッセージ以降になった) チャンネルの通知を消す (#49)。
            // 既読時刻は、前面に戻ったときの読み込み直しと、つながっている間の WebSocket (ReadTimeUpdated) で更新される
            graph.storeFlow.collectLatest { store ->
                store.readTimes.collect { rt -> cancelRead(context, rt) }
            }
        }
        graph.scope.launch {
            // 直した・消した発言の文を、通知に残さない (D-205)。つながっている間に知らせが届いたものだけ
            graph.storeFlow.collectLatest { store ->
                store.revisions.collect { r -> revise(context, r) }
            }
        }
        graph.scope.launch {
            // アカウントが変わったら、前のアカウントのアイコンを使わない
            graph.storeFlow.collect { synchronized(icons) { icons.evictAll() } }
        }
        graph.scope.launch(Dispatchers.IO) {
            // 端末の再起動などで、消えた知らせが来ないまま無くなった通知の写真を消す (D-189)
            synchronized(conversations) { NoticePhotos.keepChannels(context, postedChannels(context) + conversations.keys) }
        }
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** チャンネルごとの、通知に出している最近のメッセージ (会話の形でまとめる。D-022) */
    private class Line(val messageId: String?, var senderId: String?, val sender: String, var text: String, var time: Long, val isMe: Boolean = false, var forMe: Boolean = false) {
        var icon: IconCompat? = null
        /** 通知に載せたか。アイコンを待っている間は false */
        var posted = false
        /** このメッセージで鳴らしたか */
        var alerted = false
        /** 添付の写真 (D-189)。取れるまで [photoUri] は null で、文だけを出す */
        var photo: NoticePhoto? = null
        var photoUri: Uri? = null
        var photoJob: Job? = null
        /** 発言が消された (D-205)。アイコンを待っている間に消されても、出さないため */
        var deleted = false
    }

    /** 送信者のアイコン (丸く切り抜いたもの)。通知のたびに読み込まないよう覚えておく (#26) */
    private val icons = LruCache<String, IconCompat>(32)
    private const val ICON_PX = 128
    private const val ICON_TIMEOUT_MS = 3000L

    /** 送信者のアイコンを読み込む。間に合わない・失敗したときは null (名前だけで出す) */
    private suspend fun senderIcon(context: Context, userId: String): IconCompat? {
        val graph = (context.applicationContext as GiracleApp).graph
        val url = graph.api.iconUrl(userId)
        // アイコンが替わっていないか裏で確かめる。替わっていれば次の通知から新しいものを使う (#148、D-082)
        graph.avatars.check(url)
        val key = "$userId#${graph.avatars.versionOf(url)}"
        synchronized(icons) { icons.get(key) }?.let { return it }
        val bmp = withTimeoutOrNull(ICON_TIMEOUT_MS) {
            val req = ImageRequest.Builder(context).data(url).size(ICON_PX).httpHeaders(urgentImageHeaders).allowHardware(false).build()
            (SingletonImageLoader.get(context).execute(req) as? SuccessResult)?.image?.toBitmap()
        } ?: return null
        val icon = IconCompat.createWithBitmap(circle(bmp))
        synchronized(icons) { icons.put(key, icon) }
        return icon
    }

    private fun circle(src: Bitmap): Bitmap {
        val size = minOf(src.width, src.height)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawBitmap(src, ((size - src.width) / 2f), ((size - src.height) / 2f), paint)
        return out
    }
    /**
     * メッセージの送信時刻 (サーバーの時刻) を、通知に使う時刻 (ミリ秒) にする。分からない・読めないときは今の時刻。
     * 端末とサーバーの時計のずれで未来になるときも今の時刻にする (未来の時刻は、通知欄の並びで Android に無視される)
     */
    internal fun sentAt(createdAt: String?, now: Long = System.currentTimeMillis()): Long {
        val t = createdAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return now
        return minOf(t, now)
    }

    private val conversations = HashMap<String, ArrayDeque<Line>>()
    /** チャンネルごとの、最後に出した通知の元 (自分の返信を足して出し直すときに使う。#38) */
    private val lastNotices = HashMap<String, InAppNotice>()
    private const val MAX_LINES = 8

    /** チャンネルごとの、最後に鳴らした時刻 (elapsedRealtime)。自分宛て (メンション・返信) は [forMe] にも別に覚える (D-161) */
    private class LastAlert(val any: Long, val forMe: Long?)
    private val lastAlerts = HashMap<String, LastAlert>()
    private const val ALERT_GAP_MS = 20_000L
    private const val ALERT_GAP_FOR_ME_MS = 5_000L

    /**
     * 前に鳴らしてから間が空いていて、鳴らしてよいか (D-161)。自分宛ては、前の自分宛てとだけ比べる
     * (ふつうの新着が鳴った直後でも鳴らす)。[conversations] のロックの中で呼ぶ
     */
    private fun shouldAlert(channelId: String, forMe: Boolean, now: Long): Boolean {
        val last = lastAlerts[channelId] ?: return true
        return if (forMe) last.forMe == null || now - last.forMe >= ALERT_GAP_FOR_ME_MS else now - last.any >= ALERT_GAP_MS
    }

    private const val TAG_PREFIX = "ch:"
    private fun channelTag(channelId: String) = TAG_PREFIX + channelId

    /**
     * @param ownReply 通知から送った自分の返信 (#38)。会話に「自分」の発言として足し、音は鳴らさずに出し直す
     */
    suspend fun post(context: Context, n: InAppNotice, tag: String? = null, ownReply: String? = null) {
        if (!canPost(context)) return
        val ch = n.channelId
        if (ch == null) {
            val id = nextId.getAndIncrement()
            notify(
                context, tag ?: n.messageId ?: id.toString(),
                builder(context, n, id).setContentTitle(n.title).setContentText(n.body).setStyle(NotificationCompat.BigTextStyle().bigText(n.body)),
            )
            return
        }
        // 出すまでの間に消された発言は出さない (D-205)
        if (ownReply == null && n.messageId != null && (context.applicationContext as GiracleApp).graph.store.isDeleted(n.messageId)) return
        // チャンネルごとに 1 つの通知にまとめ、会話の形 (MessagingStyle) で最近のメッセージを並べる。
        // 同じメッセージ (WebSocket とプッシュの両方から来た場合など) は 1 回だけ足す
        val line: Line
        val senders = synchronized(conversations) {
            val q = conversations.getOrPut(ch) { ArrayDeque() }
            val same = if (ownReply == null && n.messageId != null) q.firstOrNull { it.messageId == n.messageId } else null
            if (same != null) {
                // ふつうの新着として間引いたものが、後から自分宛てとして届いたら、鳴らすために出し直す (D-161)。
                // 「すべての新着」のときのメンションは、この順で 2 回届く
                if (!n.forMe || same.forMe) return
                same.forMe = true
                if (same.alerted) return
                line = same
            } else if (ownReply != null) {
                line = Line(null, null, "自分", ownReply, System.currentTimeMillis(), isMe = true)
                q.addLast(line)
            } else {
                // 行の時刻は受け取った時刻ではなく送信時刻にする。遅れて届いたプッシュでも、いつのメッセージか分かるように (#192、D-101)。
                // 遅れて届いたものが前に出した行より古いこともあるので、時刻の順の位置に差し込む (同じ時刻なら後ろ)
                line = Line(n.messageId, n.senderId, n.sender ?: n.title, n.body, sentAt(n.createdAt), forMe = n.forMe).apply { photo = n.photo }
                val at = q.indexOfFirst { it.time > line.time }.let { if (it < 0) q.size else it }
                q.add(at, line)
                lastNotices[ch] = n
            }
            while (q.size > MAX_LINES) q.removeFirst().photoJob?.cancel()
            q.mapNotNull { it.senderId }.distinct()
        }
        val graph = (context.applicationContext as GiracleApp).graph
        val channelName = n.channelName ?: runCatching {
            graph.store.channels.value.firstOrNull { it.id == ch }?.name
        }.getOrNull()
        // 送信者ごとに 1 回だけアイコンを読む (#26)
        val iconsById = senders.associateWith { senderIcon(context, it) }
        // チャンネルのショートカットと結び付けると、Android 11 以降で「会話」として通知欄の上段に出る (#26)
        ChannelShortcuts.publish(context, ch, channelName)

        // アイコンを待つ間に、同じチャンネルの別の通知が先に出ることがある。古い中身で上書きしないよう、
        // 今の会話を読むところから通知を出すところまでを 1 つのロックで行う (D-161)
        synchronized(conversations) {
            val lines = conversations[ch] ?: return
            // もう通知に載り、待つ間に消された (払った・読んだ)
            if (line.posted && line !in lines) return
            if (line.deleted) return
            // 同じメッセージの、もう一方の知らせが先に鳴らした
            if (line.alerted) return
            val latest = lastNotices[ch] ?: n
            lines.forEach { l -> l.senderId?.let { iconsById[it] }?.let { l.icon = it } }
            val builder = channelBuilder(context, ch, latest, lines, channelName)
            if (ownReply != null) {
                builder.setOnlyAlertOnce(true).setSilent(true)
                if (notify(context, channelTag(ch), builder)) markPosted(context, ch, lines)
                return
            }
            val now = SystemClock.elapsedRealtime()
            val alert = shouldAlert(ch, line.forMe, now)
            // 鳴らさないときも中身は更新する。通知欄に残っていなければ、この設定でも Android が鳴らす
            builder.setOnlyAlertOnce(!alert)
            if (!notify(context, channelTag(ch), builder)) return
            markPosted(context, ch, lines)
            loadPhoto(context, graph, ch, line, channelName)
            if (alert) {
                line.alerted = true
                lastAlerts[ch] = LastAlert(any = now, forMe = if (line.forMe) now else lastAlerts[ch]?.forMe)
            }
        }
    }

    /**
     * 直した・消した発言を、出してある通知に映し、鳴らさずに差し替える (D-205)。ほかの人の発言が残らなければ通知を消す。
     * 通知が無い (払った・読んだ) ときや、文が変わらないときは何もしない
     */
    internal fun revise(context: Context, r: Revision): Unit = synchronized(conversations) {
        val ch = r.channelId
        val lines = conversations[ch] ?: return
        val line = lines.firstOrNull { it.messageId == r.messageId } ?: return
        val last = lastNotices[ch] ?: return
        if (r.text != null) {
            if (line.text == r.text) return
            line.text = r.text
            // 写真だけの発言に文が付いた
            line.photo = line.photo?.copy(alone = false)
            if (last.messageId == r.messageId) lastNotices[ch] = last.copy(body = r.text)
        } else {
            line.deleted = true
            line.photoJob?.cancel()
            lines.remove(line)
            val rest = lines.lastOrNull { !it.isMe }
            if (rest == null) {
                // 載せた発言が無くても、自分の返信だけの会話は残さない
                conversations.remove(ch)
                if (ch in postedChannels(context)) NotificationManagerCompat.from(context).cancel(channelTag(ch), 0)
                NoticePhotos.keepOnly(context, ch, emptySet())
                lastNotices.remove(ch)
                lastAlerts.remove(ch)
                return
            }
            // 押したとき・ボタン・既読で消すときの元を、残った中で最後の発言にする。返信した会話は既読で消さない決まり (#38) を保つ
            if (last.messageId == r.messageId) lastNotices[ch] = last.copy(
                title = rest.sender, body = rest.text, messageId = rest.messageId, sender = rest.sender, senderId = rest.senderId,
                createdAt = if (lines.last().isMe) null else java.time.Instant.ofEpochMilli(rest.time).toString(),
                forMe = rest.forMe, photo = rest.photo,
            )
        }
        if (ch !in postedChannels(context)) return
        val n = lastNotices[ch] ?: return
        val graph = (context.applicationContext as GiracleApp).graph
        val name = n.channelName ?: graph.store.channels.value.firstOrNull { it.id == ch }?.name
        // まだ載せていない発言 (アイコン待ち) は、待っている側が鳴らして出す
        val shown = lines.filter { it.posted || it.isMe }
        if (shown.isEmpty()) return
        if (notify(context, channelTag(ch), channelBuilder(context, ch, n, shown, name).setOnlyAlertOnce(true))) markPosted(context, ch, shown)
    }

    /**
     * 出してある通知に、後から分かったもの (送信者のアイコン・送信時刻・チャンネル名・文・写真) を足し、鳴らさずに差し替える (D-200)。
     * [alreadyRead] は、ほかの端末で読んでいたと後から分かったとき。その発言が最後なら通知を消す。
     * 待つ間に通知が消えた (払った・読んだ・ログアウトした) ら、出し直さない
     */
    suspend fun fill(context: Context, n: InAppNotice, alreadyRead: Boolean) {
        val ch = n.channelId ?: return
        val line = synchronized(conversations) {
            val q = conversations[ch] ?: return
            val l = q.firstOrNull { it.messageId != null && it.messageId == n.messageId } ?: return
            // 文を変えるのは、分からないまま出していたときだけ。先に出した文は、その後に直されているかもしれないので戻さない
            if (n.createdAt != null && l.text == ChatStore.NO_BODY) l.text = n.body
            // 最後の発言がこれなら、押したとき・既読で消すときの元も差し替える。もう返信していたら、既読で消さない決まり (#38) を保つ
            if (lastNotices[ch]?.messageId == n.messageId) lastNotices[ch] = n.copy(body = l.text, createdAt = n.createdAt.takeIf { !q.last().isMe })
            if (n.createdAt != null) {
                l.senderId = n.senderId
                l.time = sentAt(n.createdAt)
                // 文があるなら、写真に置き換えず並べる
                l.photo = if (l.text == n.body) n.photo else n.photo?.copy(alone = false)
                q.sortBy { it.time }
            }
            l
        }
        if (alreadyRead) {
            if (synchronized(conversations) { lastNotices[ch]?.createdAt == n.createdAt }) cancelChannel(context, ch)
            return
        }
        val graph = (context.applicationContext as GiracleApp).graph
        val channelName = n.channelName ?: graph.store.channels.value.firstOrNull { it.id == ch }?.name
        val icon = n.senderId?.let { senderIcon(context, it) }
        ChannelShortcuts.publish(context, ch, channelName)
        synchronized(conversations) {
            val lines = conversations[ch]?.takeIf { line in it } ?: return
            if (ch !in postedChannels(context)) return
            if (icon != null) line.icon = icon
            if (!notify(context, channelTag(ch), channelBuilder(context, ch, lastNotices[ch] ?: n, lines, channelName).setOnlyAlertOnce(true))) return
            markPosted(context, ch, lines)
            loadPhoto(context, graph, ch, line, channelName)
        }
    }

    /** 通知に載せた印を付け、もう載っていない発言の写真を消す。ロックの中で呼ぶ */
    private fun markPosted(context: Context, ch: String, lines: List<Line>) {
        lines.forEach { it.posted = true }
        NoticePhotos.keepOnly(context, ch, lines.filter { it.photoUri != null }.mapNotNull { it.messageId })
    }

    /**
     * 写真を裏で取り、取れたら鳴らさずに通知を差し替える (D-189)。先に文だけで出してあるので、待っても通知は遅れない。
     * 待つ間に通知が消えた (払った・読んだ・ログアウトした) ら、出し直さない。ロックの中で呼ぶ
     */
    private fun loadPhoto(context: Context, graph: AppGraph, ch: String, line: Line, channelName: String?) {
        val photo = line.photo ?: return
        val messageId = line.messageId ?: return
        if (line.photoJob != null || !NoticePhotos.allowed(context, graph, photo)) return
        line.photoJob = graph.scope.launch {
            val bytes = NoticePhotos.load(context, graph, photo) ?: return@launch
            synchronized(conversations) {
                val lines = conversations[ch]?.takeIf { line in it } ?: return@launch
                // 払った知らせ (deleteIntent) が届く前でも、通知欄に無ければ出し直さない
                if (ch !in postedChannels(context)) return@launch
                val latest = lastNotices[ch] ?: return@launch
                line.photoUri = NoticePhotos.write(context, ch, messageId, bytes) ?: return@launch
                // setSilent は使わない (上に出ている途中の知らせが、差し替えで引っ込みうるため)
                notify(context, channelTag(ch), channelBuilder(context, ch, latest, lines, channelName).setOnlyAlertOnce(true))
            }
        }
    }

    /** 通知欄に会話の通知が出ているチャンネル。失敗の知らせ ([postError]) に置き換わったものは含まない */
    private fun postedChannels(context: Context): Set<String> =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.notification.category == NotificationCompat.CATEGORY_MESSAGE }
            .mapNotNullTo(HashSet()) { n -> n.tag?.takeIf { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX) }

    /** どの通知にも共通の部分。押すと [n] のメッセージを開く */
    private fun builder(context: Context, n: InAppNotice, id: Int): NotificationCompat.Builder {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_CHANNEL, n.channelId)
            putExtra(MainActivity.EXTRA_MESSAGE, n.messageId)
        }
        val pi = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
    }

    /** チャンネルの通知。[n] は最後に届いたもの (題・押したとき・ボタンの対象) */
    private fun channelBuilder(context: Context, ch: String, n: InAppNotice, lines: List<Line>, channelName: String?): NotificationCompat.Builder {
        val id = nextId.getAndIncrement()
        val builder = builder(context, n, id)
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("自分").build())
            .setConversationTitle(channelName?.let { "#$it" })
            .setGroupConversation(channelName != null)
        lines.forEach { l ->
            // 自分の発言は送り手を null にする (MessagingStyle の決まり: null は利用者自身)
            if (l.isMe) { style.addMessage(l.text, l.time, null as Person?); return@forEach }
            val person = Person.Builder().setName(l.sender).apply {
                if (l.senderId != null) setKey(l.senderId)
                l.icon?.let { setIcon(it) }
            }.build()
            // 写真は最初の 1 枚。畳んだ通知には最後の行が出るので、本文や枚数の文は写真の後に置く (D-189)
            l.photoUri?.let { uri ->
                style.addMessage(NotificationCompat.MessagingStyle.Message("[画像]", l.time, person).setData(NoticePhotos.MIME, uri))
                if (l.photo?.alone == true) return@forEach
            }
            style.addMessage(l.text, l.time, person)
        }
        builder.setStyle(style).setContentTitle(n.title).setContentText(n.body)
        // 通知の時刻 (見出しに出る時刻・通知欄の並び) も、一番新しい行の送信時刻にする (#192、D-101)
        builder.setWhen(lines.maxOf { it.time }).setShowWhen(true)
        lines.lastOrNull { it.senderId != null && it.senderId == n.senderId }?.icon?.let { builder.setLargeIcon(it.toIcon(context)) }
        builder.setShortcutId(ChannelShortcuts.shortcutId(ch))
        // 通知から直接「返信」「既読にする」 (D-022)。対象は一番新しいメッセージ
        fun action(act: String, req: Int) = PendingIntent.getBroadcast(
            context, req,
            Intent(context, NotificationActionReceiver::class.java).setAction(act)
                .putExtra(NotificationActionReceiver.EXTRA_CHANNEL, ch)
                .putExtra(NotificationActionReceiver.EXTRA_MESSAGE, n.messageId)
                .putExtra(NotificationActionReceiver.EXTRA_TAG, channelTag(ch)),
            // 返信は入力した文字を受け取るため、書き換え可能 (MUTABLE) にする必要がある
            PendingIntent.FLAG_UPDATE_CURRENT or (if (act == NotificationActionReceiver.ACTION_REPLY) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE),
        )
        // 通知を払って消したら、覚えている会話も忘れる。以前は忘れず、次の通知に払ったはずの発言まで並んでいた
        builder.setDeleteIntent(action(NotificationActionReceiver.ACTION_DISMISSED, id * 2 + 1_000_000))
        val input = RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY).setLabel("返信").build()
        builder.addAction(
            NotificationCompat.Action.Builder(R.drawable.ic_stat_message, "返信", action(NotificationActionReceiver.ACTION_REPLY, id * 2))
                .addRemoteInput(input)
                .setAllowGeneratedReplies(true)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .setShowsUserInterface(false)
                .build(),
        )
        if (n.messageId != null) builder.addAction(
            NotificationCompat.Action.Builder(R.drawable.ic_stat_message, "既読にする", action(NotificationActionReceiver.ACTION_MARK_READ, id * 2 + 1))
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false)
                .build(),
        )
        return builder
    }

    /** 通知を出す。権限が無くて出せなければ false */
    private fun notify(context: Context, tag: String, builder: NotificationCompat.Builder): Boolean = try {
        NotificationManagerCompat.from(context).notify(tag, 0, builder.build())
        true
    } catch (_: SecurityException) {
        false
    }

    /**
     * 通知から送った返信を、その通知の会話に「自分」の発言として足す (#38)。
     * 元の通知が分からない (プロセスが作り直された) ときは false (呼び出し側で通知を消す)
     */
    suspend fun appendOwnReply(context: Context, channelId: String, text: String): Boolean {
        val last = synchronized(conversations) { lastNotices[channelId]?.takeIf { conversations.containsKey(channelId) } } ?: return false
        post(context, last, ownReply = text)
        return true
    }

    /** 既読時刻 [readTimes] が、通知に出している一番新しいメッセージ以降になったチャンネルの通知を消す (#49) */
    fun cancelRead(context: Context, readTimes: Map<String, String>) {
        val done = synchronized(conversations) {
            lastNotices.filter { (ch, n) ->
                val t = n.createdAt ?: return@filter false
                val read = readTimes[ch] ?: return@filter false
                !com.giracle.android.data.ChatStore.isAfter(t, read)
            }.keys.toList()
        }
        done.forEach { cancelChannel(context, it) }
    }

    /**
     * 通知から返信したチャンネルの通知を、既読による消去 (#49) の対象から外す。返信すると既読時刻が進むが、
     * 返信した会話の通知は残す決まり (#38) のため。次に新しい通知が来たら、また対象になる。
     * 返信したのは読んだということなので、次の 1 件は間を空けずに鳴らす (D-161)
     */
    fun keepAfterReply(channelId: String) {
        synchronized(conversations) {
            lastNotices[channelId]?.let { lastNotices[channelId] = it.copy(createdAt = null) }
            lastAlerts.remove(channelId)
        }
    }

    /** 通知が払って消されたとき。通知はもう無いので、覚えている会話だけ忘れる */
    fun forgetChannel(context: Context, channelId: String) {
        synchronized(conversations) { forgetPosted(context, channelId) }
    }

    /**
     * ログアウトしたとき。前の人の会話と写真が次の人に見えないよう、会話の通知を消して忘れる (D-189)。
     * 返信を送れていない知らせは残す (書きかけが残っていることを伝えるもの。中身は出していない。D-186)
     */
    fun signOut(context: Context) {
        synchronized(conversations) {
            conversations.values.forEach { q -> q.forEach { it.photoJob?.cancel() } }
            conversations.clear()
            lastNotices.clear()
            lastAlerts.clear()
            val nm = NotificationManagerCompat.from(context)
            postedChannels(context).forEach { nm.cancel(channelTag(it), 0) }
            NoticePhotos.keepChannels(context, emptySet())
        }
    }

    /**
     * 通知に載せた発言と、鳴らした時刻を忘れる (次の 1 件は鳴る。D-161)。
     * アイコンを待っていてまだ載せていない発言は残す (忘れると、一度も出ないまま消える)。ロックの中で呼ぶ
     */
    private fun forgetPosted(context: Context, channelId: String) {
        val q = conversations[channelId]
        q?.removeAll { l -> l.posted.also { if (it) l.photoJob?.cancel() } }
        NoticePhotos.keepOnly(context, channelId, emptySet())
        if (q.isNullOrEmpty()) {
            conversations.remove(channelId)
            lastNotices.remove(channelId)
        }
        lastAlerts.remove(channelId)
    }

    /** チャンネルの通知を消す (そのチャンネルを開いたとき・通知のボタンで操作したとき) */
    fun cancelChannel(context: Context, channelId: String) {
        synchronized(conversations) {
            forgetPosted(context, channelId)
            NotificationManagerCompat.from(context).cancel(channelTag(channelId), 0)
        }
    }

    private const val SESSION_TAG = "giracle-session"

    /** 背面にいる間にログインが切れた (D-190)。誰のログインかは出さない */
    fun postSessionEnded(context: Context) =
        postError(context, "ログインが切れました", SESSION_TAG, "新着は届きません。アプリを開いて入り直してください")

    fun cancelSessionEnded(context: Context) = NotificationManagerCompat.from(context).cancel(SESSION_TAG, 0)

    /** 返信 [localId] が送信待ちになったと知らせる。前の返信の知らせがまだ出ていれば、合わせて 1 つにする。送れたら [updateWaiting] が消す (D-202) */
    fun postWaiting(context: Context, localId: String, tag: String?, message: String, detail: String, items: () -> List<OutboxItem>) {
        val before = waitingNotices(context).firstOrNull { it.tag == tag }?.let(::waitingIds).orEmpty()
        postError(context, message, tag, detail, waitingFor = before + localId)
        updateWaiting(context, items()) // 出す間に送れていたら、もう知らせは来ない
    }

    private fun waitingNotices(context: Context) = context.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.notification.extras.containsKey(EXTRA_WAITING) }

    private fun waitingIds(n: android.service.notification.StatusBarNotification): List<String> =
        n.notification.extras.getStringArray(EXTRA_WAITING)?.toList().orEmpty()

    /**
     * [postWaiting] の知らせを、送信待ちの箱の中身 [items] に合わせる。知らせた返信が箱から無くなっていれば (送れた・取り消した) 消し、
     * 断られていれば、そう知らせる。同じ会話の新しい通知に置き換わっていたら触らない
     */
    fun updateWaiting(context: Context, items: List<OutboxItem>) {
        for (n in waitingNotices(context)) {
            val ids = waitingIds(n)
            val left = items.filter { it.localId in ids }
            if (left.isEmpty()) NotificationManagerCompat.from(context).cancel(n.tag, n.id)
            else if (left.all { it.error != null }) postError(context, "返信を送れませんでした", n.tag, REJECTED_DETAIL)
        }
    }

    const val REJECTED_DETAIL = "書いた文は残してあります。アプリを開いて確かめてください"
    private const val EXTRA_WAITING = "giracle.waiting"

    /** 通知のボタンでの操作が失敗したことを、元の通知を置き換えて知らせる (タップでアプリを開く) */
    fun postError(context: Context, message: String, tag: String?, detail: String = "アプリを開いてもう一度試してください", waitingFor: List<String>? = null) {
        if (!canPost(context)) return
        // 待っている写真の差し替えで、この知らせを上書きしない (D-189)
        synchronized(conversations) { conversations[tag?.removePrefix(TAG_PREFIX)]?.forEach { it.photoJob?.cancel() } }
        val pi = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(message)
            .setContentText(detail)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .apply { if (waitingFor != null) addExtras(android.os.Bundle().apply { putStringArray(EXTRA_WAITING, waitingFor.toTypedArray()) }) }
            .build()
        try {
            NotificationManagerCompat.from(context).notify(tag ?: "giracle-error", 0, notif)
        } catch (_: SecurityException) {
        }
    }
}
