package com.giracle.android.ui.common

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import androidx.compose.ui.platform.UriHandler

/**
 * メッセージ中のリンクを、その URL を受け持つブラウザ以外のアプリがあればそのアプリで開く (#258、D-134)。
 *
 * Android 12 以降は、ドメインを承認されていないアプリには web Intent が解決されず、既定のブラウザが開く。
 * 暗黙の `startActivity` は承認済みのアプリしか選ばないので、承認の絞り込みを受けない問い合わせ
 * (カテゴリ DEFAULT も `MATCH_DEFAULT_ONLY` も付けない `queryIntentActivities`) で受け持つアプリを探し、
 * ブラウザを除いた残りがちょうど 1 つなら、そのパッケージを指定して開く。
 * 0 個・2 個以上・開けなかったときは [fallback] (今までの開き方) に任せる。
 */
class AppLinkUriHandler(private val context: Context, private val fallback: UriHandler) : UriHandler {
    override fun openUri(uri: String) {
        if (!openInApp(context, uri)) fallback.openUri(uri)
    }

    companion object {
        /** ブラウザ以外のアプリで開けたら true。何も起こさなかった・開けなかったときは false */
        fun openInApp(context: Context, url: String): Boolean {
            val pkg = runCatching { appFor(context, url) }.getOrNull() ?: return false
            val intent = viewIntent(url).setPackage(pkg)
            if (context.findActivity() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

        /** [url] を受け持つブラウザ以外のアプリのパッケージ。ちょうど 1 つのときだけ返す */
        internal fun appFor(context: Context, url: String): String? {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrEmpty()) return null
            val pm = context.packageManager
            // ブラウザ = どのドメインの URL も受け持つアプリ。特定のドメインだけを受け持つアプリは、この問い合わせに出ない
            val browsers = pm.queryViewers(viewIntent("$scheme://app-links.invalid/")).map { it.activityInfo.packageName }.toSet()
            val own = context.packageName.removeSuffix(".debug")
            val apps = pm.queryViewers(viewIntent(url)).map { it.activityInfo.packageName }
                .filter { it !in browsers && it.removeSuffix(".debug") != own }.distinct()
            return apps.singleOrNull()
        }

        /** カテゴリは BROWSABLE だけ。DEFAULT を付けて `MATCH_DEFAULT_ONLY` で問い合わせると、承認されたアプリだけに絞られる */
        internal fun viewIntent(url: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)

        @Suppress("QueryPermissionsNeeded") // <queries> に VIEW + http(s) を書いてある (AndroidManifest.xml)
        private fun PackageManager.queryViewers(intent: Intent): List<ResolveInfo> =
            if (Build.VERSION.SDK_INT >= 33) queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            else @Suppress("DEPRECATION") queryIntentActivities(intent, PackageManager.MATCH_ALL)

        private fun Context.findActivity(): Activity? {
            var c: Context? = this
            while (c is ContextWrapper) {
                if (c is Activity) return c
                c = c.baseContext
            }
            return null
        }
    }
}
