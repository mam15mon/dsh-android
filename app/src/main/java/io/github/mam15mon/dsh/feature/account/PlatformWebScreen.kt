package io.github.mam15mon.dsh.feature.account

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.account.AccountRepository
import io.github.mam15mon.dsh.core.account.PlatformPage
import io.github.mam15mon.dsh.core.designsystem.BtnVariant
import io.github.mam15mon.dsh.core.designsystem.DButton
import io.github.mam15mon.dsh.core.designsystem.DDialog
import io.github.mam15mon.dsh.core.designsystem.DTopBar
import io.github.mam15mon.dsh.core.designsystem.Dsh
import io.github.mam15mon.dsh.core.designsystem.DshType
import io.github.mam15mon.dsh.core.designsystem.HDivider
import io.github.mam15mon.dsh.core.designsystem.IconBtn
import io.github.mam15mon.dsh.core.designsystem.Radius
import io.github.mam15mon.dsh.core.platform.Browser
import kotlinx.coroutines.delay

/**
 * DeepSeek Platform inside the app: the sign-in authorization page and plain Platform pages
 * (充值 / 用量 / account) in a WebView under a DSH top bar, so the flow never depends on how the
 * default browser treats Custom Tabs (some OEM browsers open them as a full browser task whose
 * Back lands on the browser's home page).
 *
 * Sign-in: Platform redirects to the engine's loopback callback (`http://127.0.0.1:<port>/oauth/callback`,
 * cleartext allowed only for loopback in network_security_config); the engine validates and
 * exchanges the code and answers with its completion page, which navigates to
 * `dsh-android://account/login?result=…` (as an `intent:` URL when the engine knows the package).
 * That navigation is intercepted here and closes the screen; the attempt settling closes it too
 * (AccountRepository.apply). Back walks the page history, then pops the screen; closing cancels the attempt.
 *
 * Every http(s) navigation, popups included (a child WebView over the page, so `window.opener`
 * works), stays in this WebView session: the OAuth steps (Platform → Google / WeChat → loopback)
 * are bound to its cookies (SignInRouting, #13 / #49). Non-web schemes, in any frame and as a
 * popup's first URL, require confirmation before leaving the app. Payment cashiers (Alipay's
 * 打开支付宝APP付款) launch their app from a hidden iframe or a window.open after an async step,
 * not from a main-frame link (#98). When no app takes it, a notice says so; the top bar's
 * 在浏览器中打开 is the way out on plain pages.
 *
 * Providers that refuse embedded browsers (Google's `disallowed_useragent` / "This browser or app
 * may not be secure") are detected from the URL or page text, and the screen offers 用浏览器登录:
 * the whole flow again in a Custom Tab (AccountRepository.signInWithBrowser). The link below the
 * page offers the same at any time.
 */
@Composable
fun PlatformWebScreen(page: PlatformPage, account: AccountRepository) = key(page) {
    val c = Dsh.colors
    val context = LocalContext.current
    var web by remember { mutableStateOf<WebView?>(null) }
    val windows = remember { PlatformWindows() }
    val popup = windows.popups.lastOrNull()
    val hasUrl = remember { mutableStateMapOf<WebView, Boolean>() }
    var progress by remember { mutableIntStateOf(0) }
    var pageTitle by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var blocked by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    val initialUrl = remember(page) { SignInRouting.webUrl(page.url) }
    fun unavailable() {
        notice = Notice(if (page.signIn) R.string.web_app_unavailable_short else R.string.web_app_unavailable)
    }
    val close: () -> Unit = {
        if (popup != null) { windows.close(popup); failed = false; blocked = false } else account.closePage()
    }
    // This screen is a destination (PlatformWebRoute): Back walks the popup's and then the page's
    // history here, and with none left the NavHost pops the destination (MainActivity then closes the page).
    var canGoBack by remember { mutableStateOf(false) }
    BackHandler(popup != null || (canGoBack && web != null)) {
        blocked = false
        failed = false
        val p = popup
        when {
            p == null -> web?.goBack()
            p.canGoBack() -> p.goBack()
            else -> windows.close(p)
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, web) {
        val w = web
        val obs = LifecycleEventObserver { _, e ->
            when (e) { Lifecycle.Event.ON_RESUME -> w?.onResume(); Lifecycle.Event.ON_PAUSE -> w?.onPause(); else -> Unit }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(notice) { if (notice != null) { delay(4000); notice = null } }

    windows.pending?.let { link ->
        val store = link.storePackage
        val dismiss: () -> Unit = { windows.dismiss(link) }
        DDialog(dismiss, stringResource(R.string.open_in_app), buttons = {
            DButton(stringResource(R.string.cancel), dismiss, variant = BtnVariant.Outline)
            DButton(stringResource(R.string.continue_), {
                if (!windows.confirm(link) { openOutside(context, it) }) unavailable()
            })
        }) {
            val message = if (store == null) stringResource(R.string.web_confirm_external, link.intent.scheme.orEmpty())
                else stringResource(R.string.web_confirm_store, store)
            Text(message, style = DshType.s14, color = c.labelSecondary)
        }
    }

    val title = if (page.signIn) stringResource(R.string.web_sign_in_title)
        else pageTitle?.takeUnless { it.isBlank() || it.startsWith("http") || it.startsWith("data:") } ?: stringResource(R.string.web_platform_title)
    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().navigationBarsPadding().imePadding()) {
        DTopBar(title, onBack = null) {
            // Sign-in has its own way out (用浏览器登录, below the page); a plain page (a payment
            // cashier, …) opens as it is in the default browser.
            if (!page.signIn) IconBtn(R.drawable.dsw_globe_outline, {
                val url = SignInRouting.webUrl((windows.popups.lastOrNull() ?: web)?.url)
                if (url == null || !runCatching { Browser.openExternal(context, url) }.getOrDefault(false)) {
                    notice = Notice(R.string.web_browser_unavailable)
                }
            }, contentDescription = stringResource(R.string.web_open_in_browser), iconSize = 18.dp, tint = c.labelPrimary,
                enabled = (popup ?: web)?.let { hasUrl[it] } == true)
            IconBtn(R.drawable.dsw_close_outline, close, contentDescription = stringResource(R.string.close), iconSize = 18.dp, tint = c.labelPrimary)
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (progress in 1..99) Box(Modifier.fillMaxWidth(progress / 100f).fillMaxHeight().background(c.brandPrimary))
        }
        HDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (initialUrl != null) {
                AndroidView(
                    factory = { ctx ->
                        val hooks = WebHooks(
                            onProgress = { progress = it }, onTitle = { pageTitle = it }, onFailed = { failed = it }, onHistory = { canGoBack = it },
                            onGone = { web = null; account.closePage() },
                            canOpenPopup = { windows.pending == null && it === (windows.popups.lastOrNull() ?: web) },
                            onPopup = { windows.push(it); failed = false },
                            onClose = { if (it === windows.popups.lastOrNull()) failed = false; windows.close(it) },
                            onUrl = { view, url -> hasUrl[view] = SignInRouting.webUrl(url) != null },
                            onBlocked = { if (page.signIn) blocked = true },
                            onExternal = { if (it.view === (windows.popups.lastOrNull() ?: web)) windows.request(it) },
                            onUnavailable = ::unavailable,
                        )
                        WebView(ctx).also { setUp(it, page, c.bgBase.toArgb(), account, hooks, main = true); web = it; it.loadUrl(initialUrl) }
                    },
                    modifier = Modifier.fillMaxSize(),
                    onRelease = { w ->
                        if (web === w) web = null
                        w.stopLoading()
                        CookieManager.getInstance().flush()
                        w.destroy()
                    },
                )
            }
            windows.popups.forEach { p ->
                key(p) {
                    AndroidView(factory = { p }, modifier = Modifier.fillMaxSize(), onRelease = { w -> hasUrl.remove(w); w.stopLoading(); w.destroy() })
                }
            }
            if (failed || initialUrl == null) Column(Modifier.fillMaxSize().background(c.bgBase).padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(if (initialUrl == null) R.string.web_invalid_link else R.string.web_load_failed), style = DshType.s14, color = c.labelSecondary, textAlign = TextAlign.Center)
                DButton(stringResource(R.string.retry), { failed = false; (popup ?: web)?.reload() }, variant = BtnVariant.Outline, enabled = initialUrl != null)
            }
            if (blocked) Column(Modifier.fillMaxSize().background(c.bgBase).padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.web_blocked_title), style = DshType.base16m, color = c.labelPrimary, textAlign = TextAlign.Center)
                Text(stringResource(R.string.web_blocked_desc), style = DshType.s14, color = c.labelSecondary, textAlign = TextAlign.Center)
                DButton(stringResource(R.string.web_use_browser), { blocked = false; account.signInWithBrowser() })
                DButton(stringResource(R.string.back), {
                    blocked = false
                    when { popup != null -> windows.close(popup); web?.canGoBack() == true -> web?.goBack() }
                }, variant = BtnVariant.Outline)
            }
            // The dsh toast (as AccountToastHost), over the bottom of the page.
            Box(Modifier.fillMaxSize().padding(bottom = 24.dp), contentAlignment = Alignment.BottomCenter) {
                androidx.compose.animation.AnimatedVisibility(notice != null, enter = fadeIn(), exit = fadeOut()) {
                    var shown by remember { mutableIntStateOf(R.string.web_app_unavailable) }
                    notice?.let { shown = it.text }  // kept while fading out
                    Text(stringResource(shown),
                        Modifier.padding(horizontal = 24.dp).widthIn(max = 420.dp).clip(Radius.md).background(c.toastBg).padding(horizontal = 16.dp, vertical = 10.dp),
                        style = DshType.s14, color = Color.White)
                }
            }
        }
        if (page.signIn) {
            HDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.web_use_browser_hint), style = DshType.xs13, color = c.labelTertiary)
                Text(stringResource(R.string.web_use_browser), Modifier.clip(Radius.sm).clickable(enabled = initialUrl != null) { account.signInWithBrowser() }.padding(horizontal = 4.dp, vertical = 2.dp),
                    style = DshType.xs13, color = c.link)
            }
        }
    }
}

/** A notice over the page; a new instance each time, so the same text shows (and times out) again. */
private class Notice(@StringRes val text: Int)

internal data class AppLink(
    val view: WebView, val intent: Intent, val fallback: String?, val emptyPopup: Boolean, val storePackage: String? = null,
)

/** Keep the opener mounted when a cashier creates a second, app-only popup. */
internal class PlatformWindows {
    val popups = mutableStateListOf<WebView>()
    var pending by mutableStateOf<AppLink?>(null)
        private set

    fun push(view: WebView) {
        pending = null
        popups.add(view)
    }

    fun close(view: WebView) {
        if (pending?.view === view) pending = null
        popups.remove(view)
    }

    fun request(link: AppLink) {
        if (pending == null) pending = link
    }

    fun dismiss(link: AppLink) {
        if (pending !== link) return
        pending = null
        if (link.emptyPopup) close(link.view)
    }

    /** Consume each confirmation once. False means that no application was available. */
    fun confirm(link: AppLink, open: (Intent) -> Boolean): Boolean {
        if (pending !== link) return true
        pending = null
        val opened = open(link.intent)
        val fallback = link.fallback
        if (!opened && fallback != null) {
            if (fallback.startsWith("market:")) {
                val uri = Uri.parse(fallback)
                val store = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                pending = link.copy(intent = store, fallback = null, storePackage = uri.getQueryParameter("id"))
            } else link.view.loadUrl(fallback)
            return true
        }
        if (link.emptyPopup) close(link.view)
        return opened
    }
}

private const val TAG = "PlatformWeb"

/** What the WebViews (the page's and its popups') report to the screen. */
private class WebHooks(
    val onProgress: (Int) -> Unit,
    val onTitle: (String?) -> Unit,
    val onFailed: (Boolean) -> Unit,
    val onHistory: (canGoBack: Boolean) -> Unit,
    val onGone: () -> Unit,
    val canOpenPopup: (WebView) -> Boolean,
    val onPopup: (WebView) -> Unit,
    val onClose: (WebView) -> Unit,
    val onUrl: (WebView, String?) -> Unit,
    val onBlocked: () -> Unit,
    val onExternal: (AppLink) -> Unit,
    val onUnavailable: () -> Unit,
)

/** Settings and clients of the page's WebView and of its popups (the same session and routing). */
@SuppressLint("SetJavaScriptEnabled")
private fun setUp(web: WebView, page: PlatformPage, background: Int, account: AccountRepository, hooks: WebHooks, main: Boolean): Unit = with(web) {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    setBackgroundColor(background)
    with(settings) {
        // What sign-in providers' and payment cashiers' pages need in a WebView: JavaScript, DOM
        // storage, popups (multiple windows, scripted window.open too: providers and cashiers open
        // theirs after an async step, when the tap's user gesture has expired), and cookies incl.
        // third-party ones (below).
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION") run { allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false }
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = true
        setSupportMultipleWindows(true)
        setSupportZoom(false)
        // The mobile Chrome UA minus the WebView markers ("; wv", "Version/4.0"): Platform's login
        // (and the AWS WAF challenge in front of it) is meant for a regular mobile browser.
        userAgentString = userAgentString.replace("; wv", "").replace(Regex(" Version/[\\d.]+"), "")
    }
    CookieManager.getInstance().let { it.setAcceptCookie(true); it.setAcceptThirdPartyCookies(web, true) }

    // A popup that has not shown a web page yet: one opened only to launch an app closes again.
    var showedWeb = false

    /** true = handled here (the WebView must not load it). */
    fun route(view: WebView, uri: Uri, mainFrame: Boolean): Boolean {
        if (page.signIn && mainFrame && SignInRouting.embeddedBlocked(uri.toString())) hooks.onBlocked()
        when (val nav = SignInRouting.route(uri, page.signIn, mainFrame)) {
            WebNav.Load -> return false
            WebNav.Returned -> account.onSignInReturned()
            WebNav.IntentUrl, WebNav.Outside -> {
                val intent = SignInRouting.externalIntent(uri)
                if (intent != null) {
                    val fallback = if (nav == WebNav.IntentUrl) SignInRouting.intentFallback(uri.toString(), mainFrame) else null
                    hooks.onExternal(AppLink(view, intent, fallback, !main && !showedWeb))
                    return true
                }
                hooks.onUnavailable()
            }
            WebNav.Drop -> Unit
        }
        if (!main && !showedWeb && mainFrame) view.post { hooks.onClose(view) }
        return true
    }

    webViewClient = object : WebViewClient() {
        // Every frame: an iframe's app link (alipays://, weixin://, intent:…) leaves like a page's;
        // its http(s) loads stay (route → Load).
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            route(view, request.url, request.isForMainFrame)

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            hooks.onFailed(false)
            hooks.onUrl(view, url)
            if (SignInRouting.webUrl(url) != null) showedWeb = true
            if (page.signIn && SignInRouting.embeddedBlocked(url)) hooks.onBlocked()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // Google's refusal page does not always say so in its URL: read the page text.
            if (!page.signIn || !SignInRouting.isGoogleAccounts(url?.let(Uri::parse)?.host)) return
            view.evaluateJavascript(BODY_TEXT) { text -> if (SignInRouting.blockedPageText(text)) hooks.onBlocked() }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            hooks.onUrl(view, url)
            if (main) hooks.onHistory(view.canGoBack())
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            // An app link that reached the loader anyway (a navigation the WebView did not offer to
            // shouldOverrideUrlLoading, e.g. a new window's first one on some versions): route it now.
            if (error.errorCode == WebViewClient.ERROR_UNSUPPORTED_SCHEME && route(view, request.url, request.isForMainFrame)) {
                if (request.isForMainFrame && view.canGoBack()) view.goBack()
                return
            }
            if (request.isForMainFrame) { Log.i(TAG, "load failed: ${error.errorCode}"); hooks.onFailed(true) }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // An error page from Google Accounts itself (400 malformed, 403 disallowed_useragent):
            // the browser is the way out.
            if (page.signIn && request.isForMainFrame && response.statusCode >= 400 && SignInRouting.isGoogleAccounts(request.url.host)) {
                Log.i(TAG, "Google answered ${response.statusCode} on ${request.url.path}")
                hooks.onBlocked()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "renderer gone (crash=${detail.didCrash()})")
            hooks.onGone()
            return true
        }
    }
    webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) = hooks.onProgress(newProgress)
        override fun onReceivedTitle(view: WebView, title: String?) { if (main) hooks.onTitle(title) }

        /**
         * target=_blank / window.open, with or without a live user gesture: a child WebView over the
         * page, in the same session and with the same routing (a sign-in provider's popup reports
         * back to its opener). Its first URL is routed like any navigation; a window opened only to
         * launch an app (window.open('alipays://…')) closes again.
         */
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!hooks.canOpenPopup(view)) return false
            val child = WebView(view.context)
            setUp(child, page, background, account, hooks, main = false)
            (resultMsg.obj as WebView.WebViewTransport).webView = child
            hooks.onPopup(child)
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) { if (!main) hooks.onClose(window) }
    }
}

private const val BODY_TEXT = "(function(){return document.body?document.body.innerText.slice(0,4000):''})()"

private fun openOutside(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (e: ActivityNotFoundException) {
    false
} catch (e: SecurityException) {
    false
}
