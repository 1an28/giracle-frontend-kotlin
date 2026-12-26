package com.giracle.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.staticCompositionLocalOf

/** 画面の種類。Web 版のルート (/app/...) に対応する */
sealed interface Screen {
    data object Home : Screen
    data class Channel(val channelId: String, val messageId: String? = null) : Screen
    data class ChannelSettings(val channelId: String) : Screen
    data object Inbox : Screen
    data class Search(val channelId: String? = null, val userId: String? = null) : Screen
    data object Members : Screen
    data object ChannelBrowser : Screen
    data object Settings : Screen
    /** 設定の「通知」のタブを開いた形 */
    data object NotificationSettings : Screen
    data object ManageServer : Screen
}

/**
 * 画面遷移の履歴。ライブラリを使わない小さな実装 (依存と初期化コストを減らす)。
 * 先頭は常に Home。
 */
@Stable
class Navigator {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    val current: Screen get() = stack.last()

    /**
     * 履歴から外れた画面を、状態の鍵 ([stateKey]) と一緒に知らせる。残した状態 (スクロール位置など) を捨てるため (D-178)。
     * 外れた画面は、まだ表示されていることがある (次の描画で消える)
     */
    var onDropped: (key: String, screen: Screen) -> Unit = { _, _ -> }

    /** いま出ている画面の、状態を残す鍵 */
    val currentKey: String get() = stateKey(stack.lastIndex)

    /** 履歴の [index] 番目の画面の、状態を残す鍵。同じ画面が 2 つ重なっても別の鍵になるよう、下から何番目かを付ける */
    private fun stateKey(index: Int): String {
        val key = stack[index].stableKey()
        return key + "#" + (0 until index).count { stack[it].stableKey() == key }
    }

    /** そのチャンネルが履歴に残っているか (上に別の画面を重ねただけで、戻ってくるか) */
    fun holdsChannel(channelId: String): Boolean = stack.any { it is Screen.Channel && it.channelId == channelId }

    private val kept = HashMap<String, Any>()

    /**
     * いま出ている画面の状態のうち、保存 (Bundle) には大きすぎるもの (検索の結果など) を、履歴にある間だけメモリに持つ (D-179)。
     * プロセスが終わると消えるので、画面の側で作り直せるようにしておく
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> keepForCurrent(create: () -> T): T = kept.getOrPut(currentKey, create) as T

    private fun removeAt(index: Int) {
        val key = stateKey(index)
        dropped(key, stack.removeAt(index))
    }

    private fun dropped(key: String, s: Screen) {
        kept.remove(key)
        onDropped(key, s)
    }

    fun push(s: Screen) {
        if (stack.last() == s) return
        // 同じチャンネルを重ねて開かない。下にあったほうの状態も捨てる (開き直したら、指定のメッセージか未読の始まりから)
        if (s is Screen.Channel) {
            for (i in stack.lastIndex downTo 1) if ((stack[i] as? Screen.Channel)?.channelId == s.channelId) removeAt(i)
        }
        stack.add(s)
    }

    /** チャンネルを開く。チャンネル間の移動は積み重ねず置き換える */
    fun openChannel(channelId: String, messageId: String? = null) {
        // どこから開いたかを後で追えるよう記録する (e2e の失敗の手がかり。呼び出し元は stack trace の 2 行目)
        android.util.Log.i("GiracleNav", "openChannel $channelId msg=$messageId from=" + Throwable().stackTrace.getOrNull(1)?.let { "${it.className}.${it.methodName}:${it.lineNumber}" })
        val target = Screen.Channel(channelId, messageId)
        val top = stack.last()
        if (top !is Screen.Channel) return push(target)
        // 同じチャンネルの中で跳ぶだけなら、画面はそのまま続くので捨てない
        val left = if (top.channelId != channelId) currentKey else null
        stack[stack.lastIndex] = target
        if (left != null) dropped(left, top)
    }

    fun pop(): Boolean {
        if (stack.size <= 1) return false
        removeAt(stack.lastIndex)
        return true
    }

    fun reset() {
        while (pop()) Unit
    }
}

internal fun Screen.stableKey(): String = when (this) {
    is Screen.Channel -> "ch:$channelId"
    else -> toString()
}

/**
 * 画面の履歴を、プロセスが終わっても戻せるように文字列にする (D-032)。
 * 形式は「種類\t引数1\t引数2」。null は空文字で表す。
 */
internal object NavigatorCodec {
    fun encode(s: Screen): String = when (s) {
        Screen.Home -> "home"
        is Screen.Channel -> "channel\t${s.channelId}\t${s.messageId.orEmpty()}"
        is Screen.ChannelSettings -> "channelSettings\t${s.channelId}"
        Screen.Inbox -> "inbox"
        is Screen.Search -> "search\t${s.channelId.orEmpty()}\t${s.userId.orEmpty()}"
        Screen.Members -> "members"
        Screen.ChannelBrowser -> "channelBrowser"
        Screen.Settings -> "settings"
        Screen.NotificationSettings -> "notificationSettings"
        Screen.ManageServer -> "manageServer"
    }

    fun decode(v: String): Screen? {
        val p = v.split('\t')
        fun arg(i: Int) = p.getOrNull(i)?.takeIf { it.isNotEmpty() }
        return when (p[0]) {
            "home" -> Screen.Home
            "channel" -> arg(1)?.let { Screen.Channel(it, arg(2)) }
            "channelSettings" -> arg(1)?.let { Screen.ChannelSettings(it) }
            "inbox" -> Screen.Inbox
            "search" -> Screen.Search(arg(1), arg(2))
            "members" -> Screen.Members
            "channelBrowser" -> Screen.ChannelBrowser
            "settings" -> Screen.Settings
            "notificationSettings" -> Screen.NotificationSettings
            "manageServer" -> Screen.ManageServer
            else -> null
        }
    }

    val saver = androidx.compose.runtime.saveable.Saver<Navigator, ArrayList<String>>(
        save = { nav -> ArrayList(nav.stack.map(::encode)) },
        restore = { list ->
            Navigator().apply {
                val screens = list.mapNotNull(::decode).filter { it != Screen.Home }
                stack.addAll(screens)
            }
        },
    )
}

val LocalNavigator = staticCompositionLocalOf<Navigator> { error("Navigator not provided") }
