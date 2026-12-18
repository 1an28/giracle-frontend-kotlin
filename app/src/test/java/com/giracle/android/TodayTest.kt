package com.giracle.android

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import com.giracle.android.ui.common.Today
import com.giracle.android.ui.common.TodayClock
import com.giracle.android.ui.common.millisUntilNextDay
import com.giracle.android.ui.common.rememberToday
import com.giracle.android.ui.common.shortTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** ホームの行の時刻は、日付が変わると書き換わる (D-138)。時計を差し替えて確かめる */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class TodayTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val tokyo = ZoneId.of("Asia/Tokyo")
    private fun at(z: String, iso: String): Instant = ZonedDateTime.parse(iso + "[" + z + "]").toInstant()

    @Test fun shortTimeChangesWhenTheDayChanges() {
        val msg = "2026-12-18T10:30:00+09:00"
        val before = Today.of(at("Asia/Tokyo", "2026-12-18T23:59:00+09:00"), tokyo)
        val after = Today.of(at("Asia/Tokyo", "2026-12-19T00:01:00+09:00"), tokyo)
        assertEquals("10:30", shortTime(msg, before))
        assertEquals("12/18", shortTime(msg, after))
        // 年をまたぐと年月日になる
        val nextYear = Today.of(at("Asia/Tokyo", "2027-01-01T00:01:00+09:00"), tokyo)
        assertEquals("2026/12/18", shortTime(msg, nextYear))
    }

    @Test fun timeZoneChangeMovesTheDayBoundary() {
        val msg = "2026-12-18T10:30:00Z"
        val now = at("UTC", "2026-12-18T20:00:00Z")
        // UTC ではまだ 18 日で、東京ではもう 19 日の朝 5 時
        assertEquals("10:30", shortTime(msg, Today.of(now, ZoneId.of("UTC"))))
        assertEquals("12/18", shortTime(msg, Today.of(now, tokyo)))
    }

    @Test fun millisUntilNextDayCountsCalendarDays() {
        assertEquals(60_000L, millisUntilNextDay(at("Asia/Tokyo", "2026-12-18T23:59:00+09:00"), tokyo))
        assertEquals(24 * 3_600_000L, millisUntilNextDay(at("Asia/Tokyo", "2026-12-18T00:00:00+09:00"), tokyo))
        // 夏時間が終わる日 (ニューヨーク 2026-11-01) は 25 時間ある
        val ny = ZoneId.of("America/New_York")
        assertEquals(25 * 3_600_000L, millisUntilNextDay(at("America/New_York", "2026-11-01T00:00:00-04:00"), ny))
    }

    @After fun restore() { TodayClock.now = { Instant.now() }; java.util.TimeZone.setDefault(null) }

    @Test fun rememberTodayFollowsTheClock() {
        // 今日を表示する画面が、端末の日付変更の知らせで組み直される
        var now = at("Asia/Tokyo", "2026-12-18T12:00:00+09:00")
        TodayClock.now = { now }
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(tokyo))
        var seen = emptyList<Today>()
        rule.setContent {
            val t by rememberToday()
            seen = seen + t
            Text(t.date.toString())
        }
        val first = seen.last()
        rule.onNodeWithText(first.date.toString()).assertIsDisplayed()
        // 同じ日付・同じタイムゾーンの知らせでは、組み直されない
        rule.activity.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_DATE_CHANGED))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertEquals(1, seen.size)
        // 日付が変わると (時計を 1 日進める)、値が変わって組み直される
        now = now.plus(java.time.Duration.ofDays(1))
        rule.activity.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_DATE_CHANGED))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertEquals(first.date.plusDays(1), seen.last().date)
    }
}
