package com.giracle.android.notify

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.giracle.android.GiracleApp
import kotlinx.coroutines.launch

/**
 * 送信待ち (D-029) を、アプリを開かなくても送る (D-202)。つながったら OS がこれを起こす。
 * プッシュで受けているときは背面で接続を持たないので、これが無いと、次にアプリを開くまで送られない
 */
class OutboxJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val graph = (applicationContext as GiracleApp).graph
        running = true
        Log.i(TAG, "start")
        graph.scope.launch {
            try {
                graph.flushOutboxNow()
            } finally {
                running = false
                // 終わる間に入ったものも含めて、残っていれば間をあけて (30 秒から倍々) また起こしてもらう
                val again = graph.outboxNeedsNetwork()
                Log.i(TAG, "done again=$again")
                jobFinished(params, again)
            }
        }
        return true
    }

    /** 回線が切れたなど。送っている途中のものは止めない (届いたか分からなくなるため)。残りはまた起こしてもらう */
    override fun onStopJob(params: JobParameters): Boolean {
        running = false
        return true
    }

    companion object {
        private const val TAG = "OutboxJob"
        const val ID = 1
        /** その場で送るのを先にする。送れたら [cancel] するので、ふだんは起こされない */
        private const val DELAY_MS = 15_000L
        /** 動いている間に予約し直す・取り消すと、OS が止めてしまう */
        @Volatile private var running = false

        /** [keepExisting] なら、もう頼んであるものをそのままにする (起動の直後。これから始まる仕事を頼み直すと、OS が止めてしまう) */
        fun schedule(context: Context, keepExisting: Boolean) {
            if (running) return
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (keepExisting && scheduler.getPendingJob(ID) != null) return
            val job = JobInfo.Builder(ID, ComponentName(context, OutboxJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(DELAY_MS)
                .setBackoffCriteria(JobInfo.DEFAULT_INITIAL_BACKOFF_MILLIS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            runCatching { scheduler.schedule(job) }.onFailure { Log.w(TAG, "schedule failed", it) }
        }

        fun cancel(context: Context) {
            if (!running) runCatching { context.getSystemService(JobScheduler::class.java).cancel(ID) }
        }
    }
}
