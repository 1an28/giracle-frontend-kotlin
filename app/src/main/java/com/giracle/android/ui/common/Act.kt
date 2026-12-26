package com.giracle.android.ui.common

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.giracle.android.data.ChatStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 画面から始める、サーバーを変える操作 (D-216)。[rememberAct] で得る。
 * 画面を離れても最後まで行い、失敗したら離れた後でも知らせる。ログインが終わったら取り消し、何も知らせない ([ChatStore.actions])。
 * 読み込みやスクロールなど、離れたら要らなくなる処理には使わない (画面の scope で動かす)
 */
class Act internal constructor(internal val store: ChatStore, private val app: Context, private val screen: CoroutineScope) {
    /**
     * [f] を行う。失敗したら「[failed]: 理由」と知らせる。手元の状態 (ストア) への反映は [f] に書く。
     * 画面を動かす・閉じる・書き換えることは [done] に書く。始めた画面がまだあるときだけ呼ぶ (無ければ [away])
     */
    operator fun <T> invoke(failed: String, done: (T) -> Unit = {}, away: (T) -> Unit = {}, f: suspend () -> T): Job =
        store.actions.launch(Dispatchers.Main.immediate) {
            val result = try {
                f()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                app.toast("$failed: ${e.userMessage()}")
                return@launch
            }
            ensureActive()
            if (screen.isActive) done(result) else away(result)
        }

    /** 設定などを変える操作。画面に残っていれば「更新しました」と知らせてから [done] を呼ぶ */
    fun update(done: () -> Unit = {}, f: suspend () -> Unit): Job =
        invoke("更新できませんでした", done = { app.toast("更新しました"); done() }, f = f)
}

/** 呼んだ所が画面から消えたら「離れた」とみなす。ダイアログやシートを閉じるだけの操作は、その親で呼ぶ */
@Composable
fun rememberAct(): Act {
    val store = LocalStore.current
    val app = LocalContext.current.applicationContext
    val screen = rememberCoroutineScope()
    return remember(store, app, screen) { Act(store, app, screen) }
}
