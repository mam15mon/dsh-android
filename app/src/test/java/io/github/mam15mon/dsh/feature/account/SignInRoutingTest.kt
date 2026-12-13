package io.github.mam15mon.dsh.feature.account

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.net.URLEncoder
import java.util.Base64

/** #49 / #13: the sign-in WebView keeps the OAuth flow, recognizes the callback, and spots Google's embedded-browser refusal. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Suppress("DEPRECATION") @SQLiteMode(SQLiteMode.Mode.LEGACY)
class SignInRoutingTest {
    private fun route(url: String) = SignInRouting.route(Uri.parse(url), signIn = true, mainFrame = true)

    @Test fun `every http(s) step of the flow stays in the WebView`() {
        listOf(
            "https://platform.deepseek.com/sign_in?redirect=x",
            // The tap on an account in Google's chooser (#49) and the consent step bound to the WebView session.
            "https://accounts.google.com/signin/oauth/v3/consent?as=S123&xsrf=t&part=AJi8hAM",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=c&redirect_uri=https%3A%2F%2Fplatform.deepseek.com",
            "https://open.weixin.qq.com/connect/qrconnect?appid=a",
            "http://127.0.0.1:41234/oauth/callback?code=c&state=s",
            "HTTPS://Example.com/privacy",
            "about:blank", "data:text/html,x", "blob:https://platform.deepseek.com/1", "javascript:void(0)",
        ).forEach { assertEquals(it, WebNav.Load, route(it)) }
    }

    @Test fun `the completion link is the callback, directly or as an intent URL`() {
        assertEquals(WebNav.Returned, route("dsh-android://account/login?result=ok"))
        assertEquals(WebNav.Returned, route("DSH-Android://account/login?result=failed"))
        assertEquals(WebNav.Returned, route("intent://account/login?result=ok#Intent;scheme=dsh-android;package=io.github.mam15mon.dsh;end"))
        assertEquals(WebNav.Returned, route("intent://account/login?result=cancelled#Intent;scheme=dsh-android;end"))
        assertEquals(WebNav.Drop, route("dsh-android://settings/x"))
        assertTrue(SignInRouting.isCallback(Uri.parse("dsh-android://account/login?result=ok")))
        assertFalse(SignInRouting.isCallback(Uri.parse("https://account/login")))
        assertFalse(SignInRouting.isCallback(null))
    }

    @Test fun `other apps' schemes leave the WebView`() {
        assertEquals(WebNav.IntentUrl, route("intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;S.browser_fallback_url=https%3A%2F%2Fexample.com;end"))
        assertEquals(WebNav.Outside, route("weixin://dl/business/?t=x"))
        assertEquals(WebNav.Outside, route("mailto:support@deepseek.com"))
        assertEquals(WebNav.Outside, route("market://details?id=x"))
    }

    private fun fallback(url: String) = SignInRouting.intentFallback(url, mainFrame = true)

    @Test fun `only the sign-in main frame can finish login`() {
        for (url in listOf("dsh-android://account/login", "intent://account/login#Intent;scheme=dsh-android;end")) {
            assertEquals(WebNav.Drop, SignInRouting.route(Uri.parse(url), signIn = true, mainFrame = false))
            assertEquals(WebNav.Drop, SignInRouting.route(Uri.parse(url), signIn = false, mainFrame = true))
            assertEquals(null, SignInRouting.externalIntent(Uri.parse(url)))
        }
        assertEquals(WebNav.Drop, route("intent://settings/x#Intent;scheme=dsh-android;end"))
    }

    @Test fun `iframe payment links never replace the main frame`() {
        val link = "intent://wap/pay#Intent;scheme=weixin;S.browser_fallback_url=https%3A%2F%2Fexample.com;end"
        assertEquals(WebNav.IntentUrl, SignInRouting.route(Uri.parse(link), signIn = false, mainFrame = false))
        assertEquals(null, SignInRouting.intentFallback(link, mainFrame = false))
        assertEquals("https://example.com", fallback(link))
        assertEquals(null, fallback("intent://x#Intent;scheme=x;S.browser_fallback_url=https%3Amissinghost;end"))
    }

    @Test fun `only sanitized browsable app links can leave the WebView`() {
        for (url in listOf("", "content://p/x", "file:///x", "javascript:void(0)", "https://example.com",
            "intent://x#Intent;scheme=file;end", "intent://x#Intent;scheme=javascript;end", "intent:%%%")) {
            assertEquals(url, null, SignInRouting.externalIntent(Uri.parse(url)))
        }
        val intent = SignInRouting.externalIntent(Uri.parse(
            "intent://wap/pay#Intent;scheme=weixin;action=other;component=com.x/.A;S.extra=x;package=com.x;end"))!!
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertEquals("weixin://wap/pay", intent.dataString)
        assertEquals("com.x", intent.`package`)
        assertEquals(null, intent.component)
        assertEquals(null, intent.selector)
        assertEquals(null, intent.extras)
        assertTrue(intent.hasCategory(android.content.Intent.CATEGORY_BROWSABLE))
    }

    @Test fun `browser action requires a current nonempty web URL`() {
        listOf(null, "", "about:blank", "alipays://pay", "https:").forEach { assertEquals(null, SignInRouting.webUrl(it)) }
        assertEquals("https://example.com", SignInRouting.webUrl("HTTPS://example.com"))
    }

    @Test fun `normalize app schemes without changing query data`() {
        val expected = "alipays://platformapi/startApp?code=A%2Fb"
        for (url in listOf("ALIPAYS://platformapi/startApp?code=A%2Fb",
            "intent://platformapi/startApp?code=A%2Fb#Intent;scheme=ALIPAYS;end")) {
            assertEquals(expected, SignInRouting.externalIntent(Uri.parse(url))?.dataString)
        }
    }

    @Test fun `a package-targeted HTTPS intent needs confirmation and only its own main frame can fall back`() {
        val url = "intent://pay.example/checkout#Intent;scheme=https;package=com.example.pay;" +
            "S.browser_fallback_url=https%3A%2F%2Fpay.example%2Fweb;end"
        val uri = Uri.parse(url)
        assertEquals(WebNav.Drop, route(url))
        assertEquals(WebNav.Drop, SignInRouting.route(Uri.parse("intent://pay.example/#Intent;scheme=https;end"), false, true))
        for (main in listOf(true, false)) {
            assertEquals(WebNav.IntentUrl, SignInRouting.route(uri, signIn = false, mainFrame = main))
            val view = WebView(RuntimeEnvironment.getApplication())
            val windows = PlatformWindows()
            val link = AppLink(view, SignInRouting.externalIntent(uri)!!, SignInRouting.intentFallback(url, main), false)
            assertEquals("com.example.pay", link.intent.`package`)
            assertEquals("https://pay.example/checkout", link.intent.dataString)
            val previous = shadowOf(view).lastLoadedUrl
            windows.request(link)
            assertEquals(previous, shadowOf(view).lastLoadedUrl)
            assertEquals(main, windows.confirm(link) { false })
            assertEquals(if (main) "https://pay.example/web" else previous, shadowOf(view).lastLoadedUrl)
            view.destroy()
        }
    }

    @Test fun `missing payment app never launches the store without separate confirmation`() {
        val windows = PlatformWindows()
        val view = WebView(RuntimeEnvironment.getApplication())
        val url = "intent://wap/pay#Intent;scheme=weixin;package=com.example.pay;end"
        val link = AppLink(view, SignInRouting.externalIntent(Uri.parse(url))!!, fallback(url), false)
        val schemes = mutableListOf<String?>()
        windows.request(link)
        windows.confirm(link) { schemes.add(it.scheme); false }
        assertEquals(listOf("weixin"), schemes)
        val store = windows.pending!!
        assertEquals("com.example.pay", store.storePackage)
        windows.confirm(store) { schemes.add(it.scheme); true }
        assertEquals(listOf("weixin", "market"), schemes)
        assertEquals(null, windows.pending)
        view.destroy()
    }

    @Test fun `cancel and confirm a nested payment popup without losing its cashier`() {
        val windows = PlatformWindows()
        val cashier = WebView(RuntimeEnvironment.getApplication())
        val first = WebView(RuntimeEnvironment.getApplication())
        val second = WebView(RuntimeEnvironment.getApplication())
        windows.push(cashier)
        var launches = 0
        val open: (Intent) -> Boolean = { launches++; true }
        val intent = SignInRouting.externalIntent(Uri.parse("alipays://platformapi/startApp"))!!
        windows.push(first)
        val cancelled = AppLink(first, intent, null, true)
        windows.request(cancelled)
        assertEquals(0, launches)
        windows.dismiss(cancelled)
        windows.confirm(cancelled, open)
        assertEquals(0, launches)
        assertEquals(cashier, windows.popups.last())
        windows.push(second)
        val accepted = AppLink(second, intent, null, true)
        windows.request(accepted)
        windows.close(first)
        assertEquals(second, windows.popups.last())
        windows.confirm(accepted, open)
        windows.confirm(accepted, open)
        assertEquals(1, launches)
        assertEquals(cashier, windows.popups.single())
        listOf(first, second, cashier).forEach { it.destroy() }
    }

    @Test fun `payment cashiers' app links leave the WebView (#98)`() {
        assertEquals(WebNav.Outside, route("alipays://platformapi/startapp?saId=10000007&qrcode=https%3A%2F%2Fqr.alipay.com%2Fx"))
        assertEquals(WebNav.Outside, route("ALIPAYS://platformapi/startApp?appId=20000067"))
        assertEquals(WebNav.Outside, route("alipay://alipayclient/?x"))
        assertEquals(WebNav.Outside, route("weixin://wap/pay?prepayid=x"))
        assertEquals(WebNav.IntentUrl, route("intent://platformapi/startapp?saId=10000007#Intent;scheme=alipays;package=com.eg.android.AlipayGphone;end"))
        // The cashier's own pages (the same-site hop before the jump) stay.
        assertEquals(WebNav.Load, route("https://mclient.alipay.com/cashier/mobilepay.htm?x=1"))
        assertEquals(WebNav.Load, route("https://render.alipay.com/p/s/i/?scheme=alipays%3A%2F%2Fplatformapi"))
    }

    @Test fun `an intent URL no app takes falls back as in Chrome`() {
        // S.browser_fallback_url first (http(s) only), else the package's store page, else nothing.
        assertEquals("https://example.com/a?b=1", fallback(
            "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fa%3Fb%3D1;end"))
        assertEquals("market://details?id=com.eg.android.AlipayGphone", fallback(
            "intent://platformapi/startapp#Intent;scheme=alipays;package=com.eg.android.AlipayGphone;end"))
        assertEquals("market://details?id=com.x", fallback(
            "intent://a#Intent;scheme=x;package=com.x;S.browser_fallback_url=javascript%3Aalert(1);end"))
        assertEquals(null, fallback("intent://a#Intent;scheme=x;end"))
        assertEquals(null, fallback("intent:%%%"))
    }

    @Test fun `Google's embedded-browser refusal is detected from its URL`() {
        // authError is a base64 protobuf: field 1 = the error code.
        val proto = byteArrayOf(0x0a, 20) + "disallowed_useragent".toByteArray() + byteArrayOf(0x12, 3) + "abc".toByteArray()
        val std = Base64.getEncoder().encodeToString(proto)
        val url = Base64.getUrlEncoder().withoutPadding().encodeToString(proto)
        assertTrue(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/error?authError=${URLEncoder.encode(std, "UTF-8")}&client_id=c"))
        assertTrue(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/error/v2?authError=$url"))
        assertTrue(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/error?authError=x&error=disallowed_useragent"))
        assertTrue(SignInRouting.embeddedBlocked("https://accounts.google.com/v3/signin/rejected?continue=x"))
        assertTrue(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/v2/deniedsigninrejected?flowName=GlifWebSignIn"))

        val other = Base64.getEncoder().encodeToString(byteArrayOf(0x0a, 14) + "deleted_client".toByteArray())
        assertFalse(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/error?authError=${URLEncoder.encode(other, "UTF-8")}"))
        assertFalse(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/v3/consent?as=S1&xsrf=t"))
        assertFalse(SignInRouting.embeddedBlocked("https://accounts.google.com/o/oauth2/v2/auth?client_id=c"))
        assertFalse(SignInRouting.embeddedBlocked("https://platform.deepseek.com/help?q=disallowed_useragent"))
        assertFalse(SignInRouting.embeddedBlocked("https://accounts.google.com/signin/oauth/error?authError=%%%"))
        assertFalse(SignInRouting.embeddedBlocked(null))
        assertFalse(SignInRouting.embeddedBlocked(""))
    }

    @Test fun `and from the text of a Google page`() {
        assertTrue(SignInRouting.blockedPageText("\"Access blocked: …\\nError 403: disallowed_useragent\""))
        assertTrue(SignInRouting.blockedPageText("Couldn't sign you in\nThis browser or app may not be secure. Learn more"))
        assertTrue(SignInRouting.blockedPageText("无法让您登录\n此浏览器或应用可能不安全。"))
        assertFalse(SignInRouting.blockedPageText("Choose an account\nto continue to platform.deepseek.com"))
        assertFalse(SignInRouting.blockedPageText(null))
        assertTrue(SignInRouting.isGoogleAccounts("accounts.google.com"))
        assertTrue(SignInRouting.isGoogleAccounts("Accounts.Google.co.jp"))
        assertFalse(SignInRouting.isGoogleAccounts("platform.deepseek.com"))
        assertFalse(SignInRouting.isGoogleAccounts(null))
    }
}
