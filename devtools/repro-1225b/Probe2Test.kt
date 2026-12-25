package com.giracle.android

import android.graphics.*
import android.net.Uri
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import coil3.request.*
import coil3.toBitmap
import com.giracle.android.data.*
import com.giracle.android.data.model.*
import com.giracle.android.notify.Notifier
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class Probe2Test {
    private val ctx = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val out = File("build/probe").also { it.mkdirs() }

    private fun page(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = w / 1080f * 42 }
        var y = 60f; var i = 0
        while (y < h) { c.drawText("Line ${i++}: meet at 18:30, gate B7, code 48213", 40f, y, p); y += 64f }
        return b
    }

    @Test fun tall() = runBlocking {
        for ((h, fmt) in listOf(2400 to "png", 5000 to "png", 12000 to "png", 12000 to "jpg")) {
            val f = File(ctx.cacheDir, "t$h.$fmt")
            page(1080, h).let { b -> f.outputStream().use { b.compress(if (fmt == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it) } }
            val r = ImageShrinker.shrink(ctx.contentResolver, Uri.fromFile(f), if (fmt == "png") "image/png" else "image/jpeg", f.length())
            println("SHRINK 1080x$h $fmt ${f.length()} -> ${r?.width}x${r?.height} ${r?.bytes?.size}")
            if (r != null) File(out, "sent$h$fmt.jpg").writeBytes(r.bytes)
            // 大きく開く画面と同じ頼み方 (maxSide=1720*2)
            val res = ctx.newImageLoader(ctx).execute(ImageRequest.Builder(ctx).data(f).size(3440).precision(coil3.size.Precision.INEXACT).allowHardware(false).build())
            val v = (res as SuccessResult).image
            println("VIEW 1080x$h $fmt -> ${v.width}x${v.height}")
            if (h == 12000) v.toBitmap().let { b -> File(out, "view$h$fmt.png").outputStream().use { o -> b.compress(Bitmap.CompressFormat.PNG, 100, o) } }
        }
    }

    @Test fun photoPng() {
        val b = Bitmap.createBitmap(3000, 2000, Bitmap.Config.ARGB_8888); val r = java.util.Random(1)
        b.setPixels(IntArray(6000000) { (0xFF shl 24) or r.nextInt(0xFFFFFF) }, 0, 3000, 0, 0, 3000, 2000)
        for (alpha in listOf(true, false)) {
            b.setHasAlpha(alpha); val f = File(ctx.cacheDir, "n$alpha.png"); f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val x = ImageShrinker.shrink(ctx.contentResolver, Uri.fromFile(f), "image/png", f.length())
            val y = ImageShrinker.shrink(ctx.contentResolver, Uri.fromFile(f), "image/jpeg", f.length()) // PNG の決まりだけを外す
            println("SHRINK 不透明な写真 PNG 3000x2000 ${f.length()} png扱い=${x?.bytes?.size} jpeg扱い=${y?.width}x${y?.height} ${y?.bytes?.size}")
        }
        for (h in listOf(2400, 5000)) { val f = File(ctx.cacheDir, "p$h.jpg"); page(1080, h).let { q -> f.outputStream().use { q.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
            val z = ImageShrinker.shrink(ctx.contentResolver, Uri.fromFile(f), "image/jpeg", f.length()); println("SHRINK 1080x$h jpg ${f.length()} -> ${z?.width}x${z?.height} ${z?.bytes?.size}"); z?.let { File(out, "sent$h.jpg").writeBytes(it.bytes) } }
    }

    @Test fun deletedNotice() = runBlocking {
        shadowOf(ctx).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        fun texts() = shadowOf(nm).allNotifications.flatMap { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)?.messages.orEmpty().map { m -> m.text.toString() } }
        Notifier.post(ctx, InAppNotice("bob", "間違えて送った番号 1234", "c9", "x1", sender = "bob", channelName = "g", createdAt = "2026-12-20T00:00:00Z"))
        println("NOTICE before ${texts()}")
        val store = ctx.graph.store
        store.handle(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.model.WsFrame.serializer(), """{"signal":"message::UpdateMessage","data":{"id":"x1","channelId":"c9","userId":"u2","content":"直した","isEdited":true,"createdAt":"2026-12-20T00:00:00Z"}}"""))
        Thread.sleep(300); shadowOf(android.os.Looper.getMainLooper()).idle()
        println("NOTICE edited ${texts()}")
        store.handle(com.giracle.android.data.net.AppJson.decodeFromString(com.giracle.android.data.model.WsFrame.serializer(), """{"signal":"message::MessageDeleted","data":{"messageId":"x1","channelId":"c9"}}"""))
        Thread.sleep(300); shadowOf(android.os.Looper.getMainLooper()).idle()
        println("NOTICE deleted ${texts()} isDeleted=${store.isDeleted("x1")}")
        Notifier.post(ctx, InAppNotice("bob", "次", "c9", "x2", sender = "bob", channelName = "g", createdAt = "2026-12-20T00:01:00Z"))
        println("NOTICE next ${texts()}")
    }

    @Test fun clock() = runBlocking {
        for (skewMin in listOf(-10L, 0L, 10L)) {
            val f = File(ctx.filesDir, "p$skewMin.json").also { it.delete(); File(it.path + ".used").delete() }
            val now = System.currentTimeMillis()
            // サーバーの時刻は now。端末は skewMin 分ずれている
            fun sender(recent: List<Message>) = object : Outbox.Sender {
                var sent = 0
                override suspend fun send(item: OutboxItem): String { sent++; return "n" }
                override suspend fun recent(channelId: String) = recent
                override val myUserId = "me"
            }
            fun m(ageMin: Long) = Message(id = "old", channelId = "c", userId = "me", content = "了解", createdAt = Instant.ofEpochMilli(now - ageMin * 60_000).toString())
            val ob = Outbox(f)
            ob.add("c", "了解", emptyList(), null, userId = "me", now = now + skewMin * 60_000)
            val a = sender(listOf(m(5))); ob.flush(a) // 5 分前に別に送った同じ本文
            ob.clear()
            ob.add("c", "了解", emptyList(), null, userId = "me", now = now + skewMin * 60_000)
            val b = sender(listOf(m(0))); ob.flush(b) // 実は今のが届いていた
            println("CLOCK skew=${skewMin}min 別の5分前がある:sent=${a.sent}(正1) 今のが届いていた:sent=${b.sent}(正0)")
        }
    }
}
