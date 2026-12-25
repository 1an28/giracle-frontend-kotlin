package com.giracle.android

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.InAppNotice
import com.giracle.android.notify.Notifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 通知を会話の形にまとめる動き (D-022・#26) と、払って消したときに会話を忘れること */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun notice(id: String, t: String? = null) = InAppNotice("bob (#general)", "本文 $id", "ch1", id, sender = "bob", channelName = "general", createdAt = t)

    private fun lines(): Int {
        val nm = app.getSystemService(NotificationManager::class.java)
        val n = shadowOf(nm).allNotifications.single()
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!.messages.size
    }

    @Test fun dismissForgetsConversation() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notifier.post(app, notice("m1"))
        Notifier.post(app, notice("m2"))
        assertEquals(2, lines())
        // 払って消すと届く削除の知らせが付いている
        assertNotNull(shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single().deleteIntent)
        // 払って消した後の通知には、前の発言を並べない
        Notifier.forgetChannel(app, "ch1")
        Notifier.post(app, notice("m3"))
        assertEquals(1, lines())
    }

    @Test fun readElsewhereCancels() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        Notifier.post(app, notice("r1", "2026-11-13T00:00:05Z"))
        // 通知より前の既読時刻では消さない
        Notifier.cancelRead(app, mapOf("ch1" to "2026-11-13T00:00:04Z"))
        assertEquals(1, shadowOf(nm).allNotifications.size)
        // 通知のメッセージまで既読になったら消す
        Notifier.cancelRead(app, mapOf("ch1" to "2026-11-13T00:00:05Z"))
        assertEquals(0, shadowOf(nm).allNotifications.size)
    }

    /** 通知から返信した会話は、返信で既読時刻が進んでも消さない (#38 と #49 の組み合わせ) */
    @Test fun replyKeepsNotification() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        Notifier.cancelChannel(app, "ch1")
        Notifier.post(app, notice("k1", "2026-11-13T00:00:07Z"))
        Notifier.keepAfterReply("ch1")
        Notifier.cancelRead(app, mapOf("ch1" to "2026-11-13T00:00:08Z"))
        assertEquals(1, shadowOf(nm).allNotifications.size)
        // 次に新しい通知が来たら、また既読で消える
        Notifier.post(app, notice("k2", "2026-11-13T00:00:09Z"))
        Notifier.cancelRead(app, mapOf("ch1" to "2026-11-13T00:00:09Z"))
        assertEquals(0, shadowOf(nm).allNotifications.size)
    }

    /** 行の時刻と通知の時刻は送信時刻。遅れて届いた古いメッセージは時刻の順の位置に入る (#192、D-101) */
    @Test fun linesUseSentTime() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        Notifier.cancelChannel(app, "ch1")
        Notifier.post(app, notice("t2", "2026-11-30T12:30:00Z"))
        Notifier.post(app, notice("t1", "2026-11-30T12:29:00Z"))
        val n = shadowOf(nm).allNotifications.single()
        val msgs = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!.messages
        assertEquals(listOf("本文 t1", "本文 t2"), msgs.map { it.text.toString() })
        assertEquals(listOf(1796041740000L, 1796041800000L), msgs.map { it.timestamp })
        // 通知の時刻は一番新しい行
        assertEquals(1796041800000L, n.`when`)
        Notifier.cancelChannel(app, "ch1")
    }

    @Test fun sentAtFallsBackToNow() {
        assertEquals(1000L, Notifier.sentAt(null, now = 1000L))
        assertEquals(1000L, Notifier.sentAt("壊れた時刻", now = 1000L))
        // 未来 (時計のずれ) は今の時刻にする
        assertEquals(1000L, Notifier.sentAt("2099-01-01T00:00:00Z", now = 1000L))
        assertEquals(1796041740000L, Notifier.sentAt("2026-11-30T12:29:00.000Z", now = Long.MAX_VALUE))
    }
}
