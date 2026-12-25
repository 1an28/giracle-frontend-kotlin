package com.giracle.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.core.app.NotificationCompat.MessagingStyle
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.InAppNotice
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.notify.Notifier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 直した・消した発言の文を、出してある通知に残さない (D-205)。知らせはストアに WebSocket の形で渡す */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticeRevisionTest {
    private val app = ApplicationProvider.getApplicationContext<GiracleApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)

    @Before fun setUp() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    @After fun tearDown() = Notifier.signOut(app)

    private fun post(id: String, minute: Int) = runBlocking {
        Notifier.post(app, InAppNotice("$id の人 (#g)", "本文 $id", "ch1", id, sender = "$id の人", channelName = "g", createdAt = "2026-12-20T00:0$minute:00Z"))
    }
    private fun ws(json: String) = runBlocking { app.graph.store.handle(AppJson.decodeFromString(WsFrame.serializer(), json)) }
    private fun edit(id: String, text: String) = ws("""{"signal":"message::UpdateMessage","data":{"id":"$id","channelId":"ch1","userId":"u2","content":"$text","isEdited":true,"createdAt":"2026-12-20T00:01:00Z"}}""")
    private fun delete(id: String) = ws("""{"signal":"message::MessageDeleted","data":{"messageId":"$id","channelId":"ch1"}}""")
    private fun notice(): Notification? = shadowOf(nm).allNotifications.singleOrNull()
    private fun texts() = notice()?.let { MessagingStyle.extractMessagingStyleFromNotification(it)!!.messages.map { m -> m.text.toString() } }.orEmpty()
    private fun waitTexts(vararg expected: String) {
        val end = System.currentTimeMillis() + 5_000
        while (texts() != expected.toList() && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals(expected.toList(), texts())
    }
    private fun title() = notice()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun editReplacesQuietly() {
        post("e1", 1); post("e2", 2)
        edit("e2", "直した")
        waitTexts("本文 e1", "直した")
        assertEquals("直した", title())
        assertTrue("鳴らさない", notice()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun deleteRemovesLine() {
        post("d1", 1); post("d2", 2)
        delete("d2")
        waitTexts("本文 d1")
        assertEquals("本文 d1", title())
        // 残った発言まで読んだら、今までどおり消える
        Notifier.cancelRead(app, mapOf("ch1" to "2026-12-20T00:00:59Z"))
        assertEquals(1, shadowOf(nm).size())
        Notifier.cancelRead(app, mapOf("ch1" to "2026-12-20T00:01:00Z"))
        assertEquals(0, shadowOf(nm).size())
    }

    @Test fun deleteOfOnlyMessageCancels() {
        post("o1", 1)
        delete("o1")
        waitTexts()
        assertEquals(0, shadowOf(nm).size())
        // 次の通知に、消した発言は並ばない。後から同じ発言の知らせが来ても出さない
        post("o2", 2); post("o1", 1)
        assertEquals(listOf("本文 o2"), texts())
    }

    @Test fun ownReplyAloneIsNotKept() {
        post("r1", 1)
        runBlocking { Notifier.keepAfterReply("ch1"); Notifier.appendOwnReply(app, "ch1", "了解") }
        assertEquals(listOf("本文 r1", "了解"), texts())
        delete("r1")
        waitTexts()
    }

    /** 払った通知を、後から直しても出し直さない */
    @Test fun dismissedStaysGone() {
        post("g1", 1)
        nm.cancelAll()
        edit("g1", "直した")
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals(0, shadowOf(nm).size())
    }
}
