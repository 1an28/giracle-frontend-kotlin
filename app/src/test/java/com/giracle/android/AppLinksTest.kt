package com.giracle.android

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.ui.platform.UriHandler
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.ui.common.AppLinkUriHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * メッセージ中のリンクを、ブラウザ以外の受け持つアプリで開く分かれ方 (#258、D-134)。
 * 受け持つアプリは「自分のアプリに入れた Activity と IntentFilter」で作る。Android 12 以降の「承認されていないアプリを
 * 暗黙の Intent の解決から外す」処理は Robolectric に無いので、ここで確かめるのは「問い合わせの結果から選ぶ部分」だけ。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppLinksTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val pm = shadowOf(app.packageManager)

    /** [host] が null なら、どのドメインも受け持つ (ブラウザ)。 */
    private fun install(pkg: String, host: String?, scheme: String = "https") {
        val cn = ComponentName(pkg, "$pkg.Main")
        pm.addActivityIfNotPresent(cn)
        val f = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme(scheme)
            if (host != null) addDataAuthority(host, null)
        }
        pm.addIntentFilterForActivity(cn, f)
    }

    private class Recorder : UriHandler {
        val opened = mutableListOf<String>()
        override fun openUri(uri: String) { opened += uri }
    }

    @Test fun browserOnlyFallsBack() {
        install("com.browser", host = null)
        assertNull(AppLinkUriHandler.appFor(app, "https://example.com/a"))
        val fb = Recorder()
        AppLinkUriHandler(app, fb).openUri("https://example.com/a")
        assertEquals(listOf("https://example.com/a"), fb.opened)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun browserPlusOneAppOpensInThatApp() {
        install("com.browser", host = null)
        install("com.twitter.android", host = "twitter.com")
        val url = "https://twitter.com/user/status/1"
        assertEquals("com.twitter.android", AppLinkUriHandler.appFor(app, url))
        val fb = Recorder()
        AppLinkUriHandler(app, fb).openUri(url)
        assertTrue(fb.opened.isEmpty())
        val started = shadowOf(app).nextStartedActivity
        assertEquals("com.twitter.android", started.`package`)
        assertEquals(url, started.dataString)
        assertEquals(Intent.ACTION_VIEW, started.action)
    }

    @Test fun appForOtherDomainIsNotUsed() {
        install("com.browser", host = null)
        install("com.twitter.android", host = "twitter.com")
        assertNull(AppLinkUriHandler.appFor(app, "https://example.com/"))
    }

    @Test fun twoAppsFallBackToSystem() {
        install("com.browser", host = null)
        install("com.twitter.android", host = "twitter.com")
        install("com.other.client", host = "twitter.com")
        assertNull(AppLinkUriHandler.appFor(app, "https://twitter.com/x"))
        val fb = Recorder()
        AppLinkUriHandler(app, fb).openUri("https://twitter.com/x")
        assertEquals(1, fb.opened.size)
    }

    @Test fun ownAppIsExcluded() {
        install("com.browser", host = null)
        install(app.packageName, host = "twitter.com")
        assertNull(AppLinkUriHandler.appFor(app, "https://twitter.com/x"))
    }

    @Test fun nonWebSchemesAreLeftToSystem() {
        install("com.browser", host = null)
        install("com.mail", host = "example.com")
        assertNull(AppLinkUriHandler.appFor(app, "mailto:a@example.com"))
        assertNull(AppLinkUriHandler.appFor(app, "tel:123"))
    }

    @Test fun failedLaunchFallsBack() {
        install("com.browser", host = null)
        install("com.twitter.android", host = "twitter.com")
        // 起動で例外になったら (受け持つアプリが無効になった等)、今までの開き方に戻る
        val ctx = object : android.content.ContextWrapper(app) {
            override fun startActivity(intent: Intent) { throw android.content.ActivityNotFoundException() }
        }
        val fb = Recorder()
        AppLinkUriHandler(ctx, fb).openUri("https://twitter.com/x")
        assertEquals(listOf("https://twitter.com/x"), fb.opened)
    }
}
