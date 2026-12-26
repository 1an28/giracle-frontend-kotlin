package com.giracle.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.giracle.android.data.net.AppJson
import com.giracle.android.data.net.RequestBudget
import com.giracle.android.data.net.TokenStore
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** 端末内だけの表示・操作設定 (Web 版の ClientConfig に相当 + 独自項目) */
@Immutable
@Serializable
data class ClientSettings(
    /** "system" | "light" | "dark" */
    val theme: String = "system",
    /** true: Enter で送信 / false: 送信ボタンのみ (スマホでは改行を優先するのが既定) */
    val sendWithEnter: Boolean = false,
    /** メッセージ間の余白 0..6 (Web 版の messageGapLevel) */
    val messageGapLevel: Int = 0,
    /** URL プレビューの説明文の最大文字数 (Web 版の maxUrlPreviewTextLength) */
    val maxUrlPreviewTextLength: Int = 50,
    /** メンション・返信をアプリ内通知する (Web 版の notifyInbox) */
    val notifyInbox: Boolean = true,
    /** すべての新着をアプリ内通知する (Web 版の notifyAll) */
    val notifyAll: Boolean = false,
    /** バックグラウンドでも接続を保って通知を受ける (常駐通知が出る) */
    val keepConnection: Boolean = false,
    /** 画像を自動で読み込む (通信量節約用に OFF にできる) */
    val autoLoadImages: Boolean = true,
    /** 送る写真を縮小する (長辺 2048px の JPEG。#28) */
    val shrinkImages: Boolean = true,
    /** 文字サイズの倍率 */
    val fontScale: Float = 1f,
    /** 壁紙から作った色 (Material You。Android 12 以降) を使う。既定は Web 版に近い白黒基調 */
    val dynamicColor: Boolean = false,
    /** 新しい版を GitHub に確かめて知らせる (#147、D-086) */
    val checkUpdates: Boolean = true,
)

/**
 * ログインが切れたときに消さずに残したもの (下書き・編集の途中・送信待ち・前回の場所) の持ち主 (D-186)。
 * 残したものそのものは、それぞれの保存先に置いたまま。同じサーバーに同じ人が入り直したら使い、違えば捨てる
 */
@Immutable
@Serializable
data class KeptSession(
    /** 入力されたサーバーの URL と「直接接続」(ログイン画面に入れておく) */
    val serverUrl: String,
    val direct: Boolean,
    val userId: String,
    val username: String? = null,
    /** 切れたと分かった時刻 (エポックミリ秒) */
    val at: Long,
    /** 期限切れだと確かめられた (false なら理由は分からない) */
    val expired: Boolean = false,
    /** 通信の回数制限でサーバーに消された (D-194) */
    val limited: Boolean = false,
    /** 通知から開いた発言。入り直したら開く */
    val openChannelId: String? = null,
    val openMessageId: String? = null,
) {
    /** [KEEP_MS] より古い。端末の時計が戻っていたら、まだ残す */
    fun isTooOld(now: Long = System.currentTimeMillis()): Boolean = now - at > KEEP_MS

    companion object {
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
    }
}

/**
 * SharedPreferences ベースの保存先。
 * 起動を速くするため、DataStore ではなく同期読み出しできる SharedPreferences を使う (値は少量)。
 */
class Prefs(context: Context, name: String = "giracle", private val cipher: TokenCipher = KeystoreTokenCipher()) : TokenStore {
    private val sp: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    var serverUrl: String?
        get() = sp.getString(K_SERVER, null)
        set(v) = sp.edit().putString(K_SERVER, v).apply()

    var directBackend: Boolean
        get() = sp.getBoolean(K_DIRECT, false)
        set(v) = sp.edit().putBoolean(K_DIRECT, v).apply()

    /**
     * 最後につながった WebSocket の URL (#259、D-135)。次に起動したとき先に試す。
     * サーバーの URL ごとには分けない (別のサーバーに替えると候補に入らないので使われず、つながった方で上書きされる)
     */
    var wsUrl: String?
        get() = sp.getString(K_WS_URL, null)
        set(v) = sp.edit().putString(K_WS_URL, v).apply()

    // トークンは端末の鍵で暗号化して保存する (#27、D-027)。復号は最初に使うときまで遅らせる
    // (起動直後の画面を出すには「保存されているか」だけ分かればよく、復号は最初の通信の前、裏のスレッドで済む)
    private val tokenLock = Any()
    @Volatile private var tokenLoaded = false
    @Volatile private var tokenCache: String? = null

    /** トークンが保存されているか (復号はしない) */
    val hasToken: Boolean
        get() = if (tokenLoaded) tokenCache != null else sp.contains(K_TOKEN_ENC) || sp.contains(K_TOKEN)

    private fun loadToken(): String? = synchronized(tokenLock) {
        if (tokenLoaded) return tokenCache
        val enc = sp.getString(K_TOKEN_ENC, null)
        val plain = sp.getString(K_TOKEN, null)
        val v = when {
            // 復号できない (端末の鍵が消えた) ときは、ログインし直してもらう
            enc != null -> cipher.decrypt(enc) ?: null.also { sp.edit().remove(K_TOKEN_ENC).apply() }
            plain != null -> {
                // 以前の版が平文で保存したものは、暗号化して置き換える (端末の鍵が使えなければ平文のまま)
                cipher.encrypt(plain)?.let { sp.edit().putString(K_TOKEN_ENC, it).remove(K_TOKEN).apply() }
                plain
            }
            else -> null
        }
        tokenCache = v
        tokenLoaded = true
        v
    }

    override var token: String?
        get() = if (tokenLoaded) tokenCache else loadToken()
        set(v) {
            synchronized(tokenLock) { setTokenLocked(v) }
        }

    /**
     * 今のトークンが、通信の回数制限でサーバーに消された (D-186)。この後の 401 は、ほかの端末からの削除と同じ返事になるので、
     * ここで覚えて見分ける。アプリを閉じている間をまたいでも分かるよう、端末に残す。別のトークンになったら忘れる
     */
    var rateLimited: Boolean
        get() = sp.getBoolean(K_RATE_LIMITED, false)
        private set(v) { if (v != rateLimited) sp.edit().putBoolean(K_RATE_LIMITED, v).apply() }

    override fun onRateLimited(token: String) {
        synchronized(tokenLock) { if (token == tokenCache) rateLimited = true }
        onUnauthorized(token)
    }

    override fun isDead(token: String?): Boolean = token != null && rateLimited && token == this.token

    /** 問い合わせの回数の記録 (D-194) */
    val requestMemory = object : RequestBudget.Memory {
        private val rate by lazy { context.applicationContext.getSharedPreferences("$name-rate", Context.MODE_PRIVATE) }
        override fun load(): String? = rate.getString("state", null)
        override fun save(state: String) { rate.edit().putString("state", state).apply() }
    }

    private val _unauthorized = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** 401 で断られたトークン (D-190)。続けて来たら最後の 1 つだけ渡す */
    val unauthorized: SharedFlow<String> = _unauthorized
    override fun onUnauthorized(token: String) { _unauthorized.tryEmit(token) }

    private fun setTokenLocked(v: String?) {
        if (tokenLoaded && v == tokenCache) return
        if (v != null) rateLimited = false
        tokenCache = v
        tokenLoaded = true
        val e = sp.edit()
        if (v == null) e.remove(K_TOKEN_ENC).remove(K_TOKEN)
        else {
            val enc = cipher.encrypt(v)
            if (enc != null) e.putString(K_TOKEN_ENC, enc).remove(K_TOKEN)
            // 端末の鍵が使えないとき (JVM のテストなど) は平文で保存する
            else e.putString(K_TOKEN, v).remove(K_TOKEN_ENC)
        }
        e.apply()
    }

    var userId: String?
        get() = sp.getString(K_USER, null)
        set(v) = sp.edit().putString(K_USER, v).apply()

    var lastChannelId: String?
        get() = sp.getString(K_LAST_CHANNEL, null)
        set(v) = sp.edit().putString(K_LAST_CHANNEL, v).apply()

    private val _pushEndpoint = MutableStateFlow(sp.getString(K_PUSH_ENDPOINT, null))

    /** プッシュ通知の宛先として、サーバーに登録済みの URL (解除時に使う)。null なら未登録 */
    val pushEndpointFlow: StateFlow<String?> = _pushEndpoint
    var pushEndpoint: String?
        get() = _pushEndpoint.value
        set(v) {
            _pushEndpoint.value = v
            sp.edit().putString(K_PUSH_ENDPOINT, v).apply()
        }

    /** 利用者が設定でプッシュ通知を無効にした (自動では有効にしない)。D-019 */
    var pushOptOut: Boolean
        get() = sp.getBoolean(K_PUSH_OPT_OUT, false)
        set(v) = sp.edit().putBoolean(K_PUSH_OPT_OUT, v).apply()

    /** チャンネル一覧の並び順 (ユーザーが並べ替えたもの) */
    var channelOrder: List<String>
        get() = sp.getString(K_ORDER, null)?.split(',')?.filter { it.isNotEmpty() } ?: emptyList()
        set(v) = sp.edit().putString(K_ORDER, v.joinToString(",")).apply()

    private val _forMeOnly = MutableStateFlow<Set<String>>(sp.getStringSet(K_FOR_ME_ONLY, null)?.toSet() ?: emptySet())

    /**
     * 通知を「自分宛てだけ」にしたチャンネル (D-218)。サーバーには無い設定なので、この端末だけに効く。
     * ログインしている人のもの。ログアウトで消し、期限切れなら残す (D-186)
     */
    val forMeOnlyChannels: StateFlow<Set<String>> = _forMeOnly

    fun setForMeOnly(channelId: String, on: Boolean) = synchronized(_forMeOnly) {
        val next = _forMeOnly.value.let { if (on) it + channelId else it - channelId }
        _forMeOnly.value = next
        sp.edit().putStringSet(K_FOR_ME_ONLY, next).apply()
    }

    /**
     * 「自分宛てだけ」のチャンネルの、自分宛てでない新着か。知らせを出す前に、プッシュと接続中の知らせの両方がこれで決める。
     * チャンネルが分からなければ、見落とさないよう出す方に倒す
     */
    fun silences(channelId: String?, forMe: Boolean): Boolean = !forMe && channelId != null && channelId in _forMeOnly.value

    private val _settings = MutableStateFlow(
        sp.getString(K_SETTINGS, null)?.let {
            runCatching { AppJson.decodeFromString(ClientSettings.serializer(), it) }.getOrNull()
        } ?: ClientSettings(),
    )
    val settings: StateFlow<ClientSettings> = _settings

    fun updateSettings(f: (ClientSettings) -> ClientSettings) {
        val next = f(_settings.value)
        _settings.value = next
        sp.edit().putString(K_SETTINGS, AppJson.encodeToString(ClientSettings.serializer(), next)).apply()
    }

    /** ログインが切れて残したものの持ち主 (D-186)。無ければ null */
    val kept: KeptSession?
        get() = sp.getString(K_KEPT, null)?.let { runCatching { AppJson.decodeFromString(KeptSession.serializer(), it) }.getOrNull() }

    /**
     * ログインを消す。[kept] を渡したら、残したものの持ち主として記録し、前回の場所も残す。
     * 途中でアプリが終わっても「持ち主の分からない残りもの」ができないよう、1 度に書く
     */
    fun clearSession(kept: KeptSession? = null) {
        synchronized(tokenLock) {
            tokenCache = null
            tokenLoaded = true
        }
        sp.edit().remove(K_TOKEN).remove(K_TOKEN_ENC).remove(K_USER).remove(K_RATE_LIMITED).apply {
            if (kept == null) remove(K_KEPT).remove(K_LAST_CHANNEL)
            else putString(K_KEPT, AppJson.encodeToString(KeptSession.serializer(), kept))
        }.apply()
        if (kept == null) clearForMeOnly()
    }

    /** ログインできた。残したものの持ち主の記録は、ここで役目を終える ([restore] でなければ前回の場所も消す) */
    fun startSession(userId: String, restore: Boolean) {
        sp.edit().putString(K_USER, userId).remove(K_KEPT).apply { if (!restore) remove(K_LAST_CHANNEL) }.apply()
        if (!restore) clearForMeOnly()
    }

    private fun clearForMeOnly() = synchronized(_forMeOnly) {
        _forMeOnly.value = emptySet()
        sp.edit().remove(K_FOR_ME_ONLY).apply()
    }

    private companion object {
        const val K_SERVER = "serverUrl"
        const val K_DIRECT = "directBackend"
        const val K_WS_URL = "wsUrl"
        const val K_TOKEN = "token"
        const val K_TOKEN_ENC = "tokenEnc"
        const val K_USER = "userId"
        const val K_LAST_CHANNEL = "lastChannel"
        const val K_RATE_LIMITED = "rateLimited"
        const val K_KEPT = "keptSession"
        const val K_ORDER = "channelOrder"
        const val K_SETTINGS = "clientSettings"
        const val K_FOR_ME_ONLY = "forMeOnlyChannels"
        const val K_PUSH_ENDPOINT = "pushEndpoint"
        const val K_PUSH_OPT_OUT = "pushOptOut"
    }
}
