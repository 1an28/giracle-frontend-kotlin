package com.giracle.android.data

import com.giracle.android.data.net.RequestBudget
import com.giracle.android.data.net.await
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * ユーザーのアイコン・バナーが変わったら、表示を新しいものに替える (アイコンは #148、D-082。バナーは #152、D-126)。
 * URL ごとに確かめるので、URL が変わらない画像ならアイコン以外にも使える。
 *
 * 画像の読み込み (Coil 3) は、ディスクに残した画像を期限なしで使い続ける (Coil 3 の既定。サーバーの Cache-Control を見ない)。
 * サーバーはアイコンを変えても知らせを出さず (`/user/change-icon` はシグナルを送らない)、URL も変わらない。
 * そのため、他の人がアイコンを変えても、このアプリでは古いまま残っていた。
 *
 * ここでは、表示されたアイコンを [ttlMillis] に 1 回まで (アプリのプロセスが起きた直後は必ず 1 回) 裏でサーバーに取りに行き、
 * 手元の画像と中身が違えば手元の画像を捨てて [versionOf] を進める。[versionOf] を見ている表示は読み込み直す。
 * 手元に画像が無ければ、表示のための読み込みがサーバーから取るので、裏では取りに行かない ([loads]、D-201)。
 * 圏外などで取りに行けなかったときは何もしない (古いアイコンを出したままにする。頭文字に戻さない)。
 */
class AvatarFreshness(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val cache: IconCache,
    private val ttlMillis: Long = 30 * 60 * 1000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** 手元に残っている画像の読み書き (本番は Coil のキャッシュ)。テストで差し替える */
    interface IconCache {
        /** ディスクに残っている画像の中身。無ければ null */
        fun diskBytes(url: String): ByteArray?
        /** メモリに読み込み済みの画像があるか */
        fun inMemory(url: String): Boolean
        /** ディスクとメモリから捨てる */
        fun evict(url: String)
    }

    /** URL → 最後にサーバーへ確かめに行った時刻 */
    private val checkedAt = ConcurrentHashMap<String, Long>()
    /** URL → 最後にサーバーから中身を受け取った時刻 (確かめでも、表示のための読み込みでも) */
    private val confirmedAt = ConcurrentHashMap<String, Long>()
    private val versions = MutableStateFlow<Map<String, Int>>(emptyMap())
    /**
     * 一度に取りに行く数を抑える。OkHttp の同じサーバーへの同時接続は既定で 5 つで、履歴・API・画像と共有している。
     * 起動直後にアイコンが並んでも、履歴などの取得を待たせないよう 2 つまでにする
     */
    private val gate = Semaphore(2)

    /** 表示中の画像を読み込み直すための番号。アイコンが替わるたびに増える */
    val versionsFlow: StateFlow<Map<String, Int>> get() = versions

    fun versionOf(url: String): Int = versions.value[url] ?: 0

    /**
     * アイコンを表示するときに呼ぶ。期限内に確かめていれば何もしない (呼ぶだけなら軽い)。
     * [force] は自分でアイコンを変えた直後など、期限に関係なく確かめるとき。
     */
    fun check(url: String, force: Boolean = false) {
        val t = now()
        if (!force) {
            val last = checkedAt[url]
            if (last != null && t - last < ttlMillis) return
        }
        checkedAt[url] = t
        scope.launch { gate.withPermit { refresh(url, force) } }
    }

    private fun isConfirmed(url: String) = confirmedAt[url].let { it != null && now() - it < ttlMillis }

    private fun confirm(url: String) {
        val t = now()
        confirmedAt[url] = t
        checkedAt[url] = t
    }

    /**
     * 表示のための読み込み (Coil) に挟む。Coil の手元に無い画像を取るとき、OkHttp の控え (1 日もつ) ではなくサーバーから取り、
     * 確かめたことにする (D-201)。確かめたばかりなら控えを使う (替わったと分かって読み込み直すとき)。圏外なら控えを使う
     */
    val loads = Interceptor { chain ->
        val req = chain.request()
        val url = req.url.toString()
        if (!checkedAt.containsKey(url) || isConfirmed(url)) return@Interceptor chain.proceed(req)
        val res = try {
            chain.proceed(req.newBuilder().cacheControl(CacheControl.FORCE_NETWORK).build())
        } catch (e: IOException) {
            // 次の表示で確かめる
            checkedAt.remove(url)
            if (chain.call().isCanceled()) throw e
            val kept = chain.proceed(req.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build())
            if (kept.isSuccessful) return@Interceptor kept
            kept.close()
            throw e
        }
        if (res.isSuccessful || res.code == 404) confirm(url) else checkedAt.remove(url)
        res
    }

    private suspend fun refresh(url: String, force: Boolean) {
        // 手元に無ければ、表示のための読み込みが取る。順番を待つ間にそれが済んでいれば、もう新しい
        if (!force && (isConfirmed(url) || withContext(Dispatchers.IO) { !cache.inMemory(url) && cache.diskBytes(url) == null })) return
        // OkHttp の HTTP キャッシュにも 1 日分 (immutable) 残るので、必ずサーバーに確かめる
        val req = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .tag(RequestBudget.Kind::class.java, RequestBudget.Kind.Check).build()
        val fresh = runCatching {
            http.newCall(req).await().use { res ->
                // バナーを置いていない人は 404。「画像が無い」と分かったので、期限まで確かめ直さない
                if (res.code == 404) return@use ABSENT
                if (!res.isSuccessful) return@use null
                withContext(Dispatchers.IO) {
                    val body = res.body
                    if (body.contentLength() > MAX_BYTES) null else body.bytes().takeIf { it.size <= MAX_BYTES }
                }
            }
        }.getOrNull() ?: run {
            // 取りに行けなかったら次の表示でまた試す
            checkedAt.remove(url)
            return
        }
        confirm(url)
        val changed = withContext(Dispatchers.IO) {
            val old = cache.diskBytes(url)
            when {
                // 前は画像があったのに消えた。手元に残っている古い画像を捨てる
                fresh === ABSENT -> old != null || cache.inMemory(url)
                old != null -> !old.contentEquals(fresh)
                // ディスクから消えていてメモリだけに残っている。比べられないので読み込み直す (HTTP キャッシュは今更新した)
                else -> cache.inMemory(url)
            }
        }
        if (changed) {
            withContext(Dispatchers.IO) { cache.evict(url) }
            versions.update { it + (url to ((it[url] ?: 0) + 1)) }
            // 捨てたのと同じころにディスクから読んでいた古い画像が、捨てた後にメモリへ入りうる。読み込み直す前にもう一度捨てる
            withContext(Dispatchers.IO) { cache.evict(url) }
        }
    }

    private companion object {
        /**
         * これより大きいものは比べずに諦める。アイコンはサーバーで 125px に縮められるが、バナーは縮められない
         * (サーバーが受け付ける元の画像は 10MB まで。webp に直すか、GIF は色を減らして保存する)
         */
        const val MAX_BYTES = 16L * 1024 * 1024
        /** サーバーに画像が無かった (404) ことを表す印。中身と比べないので同じものかどうかで見分ける */
        val ABSENT = ByteArray(0)
    }
}
