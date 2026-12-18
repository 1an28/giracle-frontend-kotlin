package com.giracle.android.ui.common

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 「今日」(D-138)。日付と、その日付を決めたタイムゾーン。表示が「今日なら時刻、それ以外は日付」のように今日で変わる画面は、
 * `Instant.now()` を組み立てのたびに読まず、これを読む。日付が変わる (または時計・タイムゾーンが変わる) ときだけ値が変わるので、
 * 読んでいる画面はその時にだけ組み直される。行ごとのタイマーは持たない
 */
@Immutable
data class Today(val date: LocalDate, val zone: ZoneId) {
    companion object {
        fun of(now: Instant, zone: ZoneId): Today = Today(now.atZone(zone).toLocalDate(), zone)
        fun now(): Today = of(TodayClock.now(), ZoneId.systemDefault())
    }
}

/** 今の時刻の口。テストが時計を差し替えるためのもので、ふだんは端末の時計 */
internal object TodayClock {
    @JvmField @Volatile var now: () -> Instant = { Instant.now() }
}

/** [now] から、次の 0 時 ([zone] の) までのミリ秒。夏時間などで 1 日が 24 時間でなくても、暦で数える */
fun millisUntilNextDay(now: Instant, zone: ZoneId): Long {
    val next = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
    return (next.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(1L)
}

/**
 * 今日を返す State。次の 0 時に値を更新し、端末の日付・時刻・タイムゾーンの変更と、画面が前に出てきたとき (寝ている間は
 * `delay` が進まないため) にも確かめ直す。同じ日付・同じタイムゾーンなら値は変わらず、組み直しは起きない
 */
@Composable
fun rememberToday(): State<Today> {
    val context = LocalContext.current
    val today = remember { mutableStateOf(Today.now()) }
    // 値は変わらなくても、時計が飛んだら次の 0 時までの待ちを数え直したい。State にすると読んだ画面が組み直されるので、Channel で知らせる
    val recheck = remember { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                recheck.trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        // 端末の知らせは自分のアプリだけが受ければよい (他のアプリから送られても困らないが、受ける理由も無い)
        androidx.core.content.ContextCompat.registerReceiver(context, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { recheck.trySend(Unit) }
    LaunchedEffect(recheck) {
        while (true) {
            val now = Today.now()
            if (now != today.value) today.value = now
            // 次の 0 時まで待つ。途中で知らせが来たら、すぐ確かめ直して待ちを数え直す
            withTimeoutOrNull(millisUntilNextDay(TodayClock.now(), now.zone)) { recheck.receive() }
        }
    }
    return today
}

/**
 * 画面の全体で共有する「今日」(D-139)。Root が [rememberToday] を 1 回だけ読んで渡す。
 * 時刻の出し分けをする関数 ([friendlyTime]・[dayLabel]・[sameDay] の @Composable 版) がこれを読むので、呼ぶ側は何も渡さなくてよい。
 * 日付かタイムゾーンが変わったときにだけ、読んでいる所が組み直される
 */
val LocalToday = compositionLocalOf { Today.now() }
