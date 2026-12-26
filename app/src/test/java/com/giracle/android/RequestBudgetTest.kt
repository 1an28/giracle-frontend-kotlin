package com.giracle.android

import com.giracle.android.data.net.RequestBudget
import com.giracle.android.data.net.RequestBudget.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import kotlin.random.Random

/** 問い合わせを数えて、サーバーの回数制限の手前で待たせる (D-194)。時計は偽物 */
class RequestBudgetTest {
    private var t = 1_000L
    private var saved: String? = null
    private val memory = object : RequestBudget.Memory {
        override fun load() = saved
        override fun save(state: String) { saved = state }
    }
    private fun budget(wallOffset: Long = 1_700_000_000_000L) = RequestBudget(memory, { t }, { t + wallOffset })
    private fun RequestBudget.fill(kind: Kind, max: Int = 1000): Int {
        var n = 0
        while (n < max) { val e = tryEnter("A", kind) ?: break; e.onSend(); e.close(); n++ }
        return n
    }

    /** サーバーと同じ数え方 (Middlewares.ts の consumeBucket): 最初の 1 回から 60 秒の固定の区切り */
    private class Server { var count = 0; var resetAt = -1L; var worst = 0
        fun hit(now: Long) { if (resetAt < now) { count = 1; resetAt = now + 60_000 } else count++; worst = maxOf(worst, count) } }

    /** 届くまで・返るまでの遅れと、出したい量をでたらめに変えて 10 分。どの区切りでも上限を超えない */
    @Test fun neverReachesTheServerLimit() {
        repeat(60) { seed ->
            val r = Random(seed); val b = RequestBudget(null, { t }, { t }); val server = Server()
            val events = PriorityQueue<Triple<Long, Int, () -> Unit>>(compareBy({ it.first }, { it.second }))
            var order = 0
            val until = t + 600_000
            while (t < until) {
                while (events.isNotEmpty() && events.peek()!!.first <= t) events.poll()!!.third()
                repeat(if (r.nextInt(4) == 0) r.nextInt(30) else r.nextInt(3)) {
                    val e = b.tryEnter("A", Kind.entries.random(r)) ?: return@repeat
                    e.onSend()
                    val slow = if (r.nextInt(5) == 0) 20_000L else 300L
                    val at = t + r.nextLong(slow); val back = at + r.nextLong(slow)
                    events += Triple(at, order++) { server.hit(at) }
                    events += Triple(back, order++) { e.close() }
                }
                t += r.nextLong(1, 400)
            }
            assertTrue("seed $seed: ${server.worst}", server.worst in 150..200)
        }
    }

    @Test fun lessUrgentWaitsFirst() {
        val b = budget()
        assertEquals(100, b.fill(Kind.Check))
        assertNull(b.tryEnter("A", Kind.Check))
        assertEquals(40, b.fill(Kind.Image))
        assertEquals(40, b.fill(Kind.Read))
        assertEquals(10, b.fill(Kind.Write))
        assertNotNull("ログインの確かめなどは止めない", b.tryEnter("A", Kind.Write, force = true))
        t += 61_001
        assertEquals(0, b.fill(Kind.Check, 0)); assertNotNull(b.tryEnter("A", Kind.Check))
    }

    /** 検索で探し続けても、履歴を開く分と送信の分が残る (D-217) */
    @Test fun scanningLeavesRoomForHistory() {
        val b = budget()
        assertEquals(160, b.fill(Kind.Scan))
        assertEquals(20, b.fill(Kind.Read))
        assertEquals(10, b.fill(Kind.Write))
    }

    @Test fun imagesLeaveRoomForOthers() {
        val b = budget()
        val images = generateSequence { b.tryEnter("A", Kind.Image) }.toList()
        assertEquals(15, images.size)
        assertNull("名前も、画像と合わせて 15 まで (D-209)", b.tryEnter("A", Kind.Name))
        assertEquals(3, generateSequence { b.tryEnter("A", Kind.Read) }.count())
        assertNotNull(b.tryEnter("A", Kind.Write))
        images[0].onSend(); images[0].close()
        assertNotNull(b.tryEnter("A", Kind.Read))
        val budget = budget()
        assertEquals(15, generateSequence { budget.tryEnter("A", Kind.Name) }.count())
        assertEquals("名前が並んでいても、チャンネルを開く 3 件 (履歴 2・ピン留め 1) は出せる", 3, generateSequence { budget.tryEnter("A", Kind.Read) }.count())
    }

    /** 名前が何十件も並んで待っていても、履歴は別の列なので、空けてある分をすぐ使える (D-209) */
    @Test fun waitingNamesDoNotBlockHistory() {
        val b = budget()
        assertEquals(15, generateSequence { b.tryEnter("A", Kind.Name) }.count())
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val names = List(30) { Thread { b.enter("A", Kind.Name) { !stop.get() } }.apply { start() } }
        try {
            val end = System.currentTimeMillis() + 10_000
            while (names.any { it.state != Thread.State.TIMED_WAITING }) { check(System.currentTimeMillis() < end); Thread.sleep(5) }
            repeat(3) { assertNotNull(b.tryEnter("A", Kind.Read)) }
            assertEquals("名前は並んだまま", 18, b.size)
        } finally { stop.set(true); names.forEach { it.join(5_000) } }
    }

    /** 控えから出たもの・通信に出る前に失敗したものは数えない。OkHttp の中での送り直しは数える */
    @Test fun countsOnlyWhatIsSent() {
        val b = budget()
        b.tryEnter("A", Kind.Image)!!.close()
        assertEquals(0, b.size)
        b.tryEnter("A", Kind.Image)!!.run { onSend(); onSend(); close() }
        assertEquals(2, b.size)
        b.tryEnter("B", Kind.Image)
        assertEquals("入り直したら 0 から", 1, b.size)
    }

    /** アプリが終わって、すぐ開き直した。端末の経過時間の時計は変わる */
    @Test fun remembersAcrossRestart() {
        budget().fill(Kind.Read)
        t += 30_000
        val gone = t; t = 5 // 時計が 0 から
        val again = budget(1_700_000_000_000L + gone - 5)
        assertNull(again.tryEnter("A", Kind.Read))
        t += 32_000
        assertNotNull(again.tryEnter("A", Kind.Read))
    }

    /** サーバーの上限が既定より低い。1 度断られたら、次のログインから控えめにする */
    @Test fun learnsALowerLimit() {
        val b = budget(); b.fill(Kind.Read, 101); b.onLimited()
        assertEquals(72, budget().run { t += 62_000; fill(Kind.Read) })
        b.onServerChanged(); t += 62_000
        assertEquals(180, budget().fill(Kind.Read))
    }
}
