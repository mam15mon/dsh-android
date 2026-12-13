package io.github.mam15mon.dsh.feature.account

import android.content.Intent
import android.net.Uri
import java.util.Base64

/** What the Platform WebView does with a navigation, in any frame (a popup's first one included). */
internal enum class WebNav {
    /** Load it in this WebView. */
    Load,
    /** `dsh-android://account/…` (directly or as an `intent:` URL): the sign-in completion page returned to the app. */
    Returned,
    /** An `intent:` URL for some other app (started without a component, or its fallback URL). */
    IntentUrl,
    /** Another scheme (mailto:, tel:, market:, …): the app that handles it. */
    Outside,
    /** Swallow it (a `dsh-android:` link that is not the account callback). */
    Drop,
}

/**
 * The sign-in WebView's routing decisions and the "Google refuses embedded browsers" signals,
 * kept free of WebView state so they are unit-tested (SignInRoutingTest).
 *
 * Every http(s) navigation stays in the WebView, on every Platform page, whether tapped,
 * scripted or a server redirect: the OAuth flow (Platform → AWS WAF → Google / WeChat → the
 * engine's loopback callback) is bound to this WebView's cookies and to server-side session ids
 * (Google's `signin/oauth/v3/consent?as=…&xsrf=…`), so a step handed to another browser fails
 * (#13, #49: Google answers 400 malformed).
 */
internal object SignInRouting {
    const val APP_SCHEME = "dsh-android"
    private const val APP_HOST = "account"

    /** The engine's completion link `dsh-android://account/login?result=…` (the scheme is case-insensitive). */
    fun isCallback(uri: Uri?): Boolean = uri != null && uri.scheme?.lowercase() == APP_SCHEME && uri.host?.lowercase() == APP_HOST

    fun route(uri: Uri, signIn: Boolean, mainFrame: Boolean): WebNav {
        val intent = uri.scheme.equals("intent", ignoreCase = true)
        val parsed = if (intent) parseIntent(uri.toString()) ?: return WebNav.Drop else null
        val target = if (intent) parsed?.data ?: return WebNav.Drop else uri
        return when (target.scheme?.lowercase()) {
            "http", "https" -> when {
                !intent -> WebNav.Load
                !signIn && !parsed?.`package`.isNullOrBlank() && !target.host.isNullOrBlank() -> WebNav.IntentUrl
                else -> WebNav.Drop
            }
            "about", "data", "blob", "javascript" -> if (intent) WebNav.Drop else WebNav.Load
            null, "file", "content", "android.resource", "intent" -> WebNav.Drop
            APP_SCHEME -> if (signIn && mainFrame && isCallback(target)) WebNav.Returned else WebNav.Drop
            else -> if (intent) WebNav.IntentUrl else WebNav.Outside
        }
    }

    private fun parseIntent(url: String): Intent? =
        runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull()
            ?.takeUnless { it.scheme.equals("intent", ignoreCase = true) }

    /** Rebuild browsable VIEW links without page-supplied actions, components, selectors, flags or extras. */
    fun externalIntent(uri: Uri): Intent? {
        val parsed = when (route(uri, signIn = false, mainFrame = false)) {
            WebNav.Outside -> null
            WebNav.IntentUrl -> parseIntent(uri.toString()) ?: return null
            else -> return null
        }
        return Intent(Intent.ACTION_VIEW, (parsed?.data ?: uri).normalizeScheme())
            .setPackage(parsed?.`package`)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun webUrl(url: String?): String? {
        val uri = url?.let(Uri::parse) ?: return null
        if (uri.host.isNullOrBlank()) return null
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> uri.normalizeScheme().toString()
            else -> null
        }
    }

    /** Only a top-level intent may navigate its own WebView. Store links require a separate confirmation. */
    fun intentFallback(url: String, mainFrame: Boolean): String? {
        if (!mainFrame) return null
        val intent = parseIntent(url) ?: return null
        webUrl(intent.getStringExtra("browser_fallback_url"))?.let { return it }
        return intent.`package`?.takeIf { it.matches(Regex("[a-zA-Z0-9_.]+")) }?.let { "market://details?id=$it" }
    }

    /**
     * Google refuses OAuth in embedded WebViews (its "secure browsers" policy, RFC 8252): it
     * answers `Error 403: disallowed_useragent` on `accounts.google.com/signin/oauth/error…`
     * (the reason is in the base64 protobuf `authError` parameter) or the "This browser or app
     * may not be secure" page (`…/signin/rejected`, `…/deniedsigninrejected`). These URLs mean
     * the sign-in can only continue in a real browser.
     */
    fun embeddedBlocked(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (!isGoogleAccounts(uri.host)) return false
        if (url.contains(DISALLOWED, ignoreCase = true)) return true
        val path = uri.path.orEmpty().lowercase()
        if (path.endsWith("/rejected") || "deniedsigninrejected" in path) return true
        val authError = runCatching { uri.getQueryParameter("authError") }.getOrNull() ?: return false
        return decodeBase64(authError)?.contains(DISALLOWED, ignoreCase = true) == true
    }

    /** The same refusal, read from the text of a Google page (its URL does not always carry it). */
    fun blockedPageText(text: String?): Boolean =
        !text.isNullOrEmpty() && BLOCKED_TEXT.any { text.contains(it, ignoreCase = true) }

    /** Google Accounts pages, where [blockedPageText] is worth checking. */
    fun isGoogleAccounts(host: String?): Boolean = host?.lowercase()?.let { it == "accounts.google.com" || it.startsWith("accounts.google.") } == true

    private const val DISALLOWED = "disallowed_useragent"
    private val BLOCKED_TEXT = listOf(
        DISALLOWED,
        "This browser or app may not be secure",
        "此浏览器或应用可能不安全",
        "此瀏覽器或應用程式可能不安全",
        "Этот браузер или приложение могут быть небезопасны",
    )

    private fun decodeBase64(s: String): String? {
        val clean = s.trim().trimEnd('=')
        val bytes = runCatching { Base64.getUrlDecoder().decode(clean) }.getOrNull()
            ?: runCatching { Base64.getDecoder().decode(clean.replace(' ', '+')) }.getOrNull()
            ?: return null
        return String(bytes, Charsets.ISO_8859_1)
    }
}
