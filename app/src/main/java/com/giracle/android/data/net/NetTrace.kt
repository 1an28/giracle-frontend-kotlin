package com.giracle.android.data.net

import android.os.SystemClock
import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * HTTP の 1 件ごとに、待った時間・接続を作った時間・応答までの時間を記録する (D-094)。
 * 極端に遅い回線で、起動してから最新が出るまでに何がどの順で何回往復しているかを、e2e (`slowLoad`) のログで読むため。
 * `adb shell setprop log.tag.GiracleNet VERBOSE` のときだけ動く (e2e が付ける。利用者の端末では動かない)。
 * 時刻は端末全体で共通の `SystemClock.uptimeMillis()`。
 */
object NetTrace {
    const val TAG = "GiracleNet"
    private val seq = AtomicInteger()

    val factory = EventListener.Factory { call ->
        if (Log.isLoggable(TAG, Log.VERBOSE)) Listener(seq.incrementAndGet(), call.request().url.encodedPath) else EventListener.NONE
    }

    /** 回数制限の手前か、同時に送る数の上限で待たせた (D-194) */
    fun held(path: String, ms: Long) {
        if (Log.isLoggable(TAG, Log.VERBOSE)) Log.v(TAG, "net held ms=$ms path=$path")
    }

    private class Listener(private val n: Int, private val path: String) : EventListener() {
        private val t0 = SystemClock.uptimeMillis()
        private var acquired = -1L
        private var connectMs = -1L
        private var connectStart = -1L
        private var reused = true
        private var queueStart = -1L
        private var queuedMs = 0L
        private var firstAcquired = -1L
        private var retries = ""

        private fun now() = SystemClock.uptimeMillis()

        override fun callStart(call: Call) {
            Log.v(TAG, "net #$n start t=$t0 path=$path")
        }

        // OkHttp の列で並んだ間 (D-099)。同時の数は RequestBudget が抑えるので、ふつうは起きない (そちらの待ちは [held])。並ばずに出たものには呼ばれない
        override fun dispatcherQueueStart(call: Call, dispatcher: okhttp3.Dispatcher) {
            queueStart = now()
        }

        override fun dispatcherQueueEnd(call: Call, dispatcher: okhttp3.Dispatcher) {
            if (queueStart >= 0) queuedMs = now() - queueStart
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectStart = now(); reused = false
        }

        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: okhttp3.Protocol?) {
            if (connectStart >= 0) connectMs = now() - connectStart
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            acquired = now()
            if (firstAcquired < 0) firstAcquired = acquired
        }

        // 使い回した接続が切れていたなどで、OkHttp が黙ってやり直したとき (D-099)。いつ・何で失敗したかを残す
        override fun retryDecision(call: Call, exception: IOException, retry: Boolean) {
            retries += "${if (retries.isEmpty()) "" else ","}${now() - t0}:${exception.javaClass.simpleName}:$retry"
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            Log.v(TAG, "net #$n headers ms=${now() - t0} code=${response.code} path=$path")
        }

        override fun callEnd(call: Call) = end("ok")

        override fun callFailed(call: Call, ioe: IOException) = end("fail:${ioe.javaClass.simpleName}")

        private fun end(result: String) {
            // wait: 送るまでに待った時間 (同時に送れる数の上限の待ちと、接続を作る時間を含む)。queued: そのうち上限で並んだ時間。
            // connect: 新しく接続を作った時間 (使い回したら -1)。first: 最初に接続を得るまで (やり直したときだけ wait と違う)。
            // retry: やり直しの判断 (送り始めてからの ms:例外:やり直したか)
            val waited = if (acquired >= 0) acquired - t0 else -1
            val first = if (firstAcquired >= 0) firstAcquired - t0 else -1
            val retry = if (retries.isEmpty()) "" else " first=$first retry=$retries"
            Log.v(TAG, "net #$n end ms=${now() - t0} wait=$waited queued=$queuedMs connect=$connectMs reused=$reused$retry result=$result path=$path")
        }
    }
}
