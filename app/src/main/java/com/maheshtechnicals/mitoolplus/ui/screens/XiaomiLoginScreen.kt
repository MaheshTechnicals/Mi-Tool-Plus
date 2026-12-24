package com.maheshtechnicals.mitoolplus.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val COMMUNITY_SSO_URL =
    "https://sgp-api.buy.mi.com/bbs/api/global/user/login-in?callbackurl=https%3A%2F%2Fnew-ams.c.mi.com%2Fglobal%2F"
private const val PASSPORT_UNLOCK_URL =
    "https://account.xiaomi.com/pass/serviceLogin?sid=unlockApi&checkSafeAddress=true"
private const val COMMUNITY_FALLBACK_URL =
    "https://new-ams.c.mi.com/global/"

private val XIAOMI_LOGIN_URLS = listOf(
    PASSPORT_UNLOCK_URL,
    COMMUNITY_SSO_URL,
    COMMUNITY_FALLBACK_URL
)

/**
 * Old sign-in cookies would be captured again on the first page load, so "Re-Sign In" never showed the form. They are
 * removed before loading; the trusted-device cookies stay, which spares an extra OTP.
 */
private fun loadSignedOut(webView: WebView, url: String) {
    val cookies = CookieManager.getInstance()
    val removed = XiaomiCookieParser.expireCookies(
        names = XiaomiCookieParser.SIGN_IN_COOKIE_NAMES,
        getCookie = { cookies.getCookie(it) },
        setCookie = { address, value -> cookies.setCookie(address, value) }
    )
    // A cookie that could not be expired one by one: drop the whole jar rather than re-capture the old account.
    if (removed) webView.loadUrl(url) else cookies.removeAllCookies { webView.loadUrl(url) }
}

/**
 * Embedded Xiaomi Account WebView SSO screen.
 * Captures `passToken`, `userId`, `deviceId` (for Mi Unlock API) and `new_bbs_serviceToken`
 * (for Mi Apply) in one login without prompting re-login or extra OTPs later.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XiaomiLoginScreen(
    onLoginSuccess: (XiaomiCookieParser.ExtractedXiaomiAuth) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var urlIndex by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    var captured by remember { mutableStateOf(false) }
    var linkingStep by remember { mutableStateOf(false) }
    var triedCommunityFollowup by remember { mutableStateOf(false) }
    var communityFallbackTried by remember { mutableStateOf(false) }
    var pendingAuth by remember { mutableStateOf<XiaomiCookieParser.ExtractedXiaomiAuth?>(null) }
    var statusNotice by remember {
        mutableStateOf("Sign in once with your Xiaomi account — Passport & Unlock tokens stay linked end-to-end")
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewGeneration by remember { mutableIntStateOf(0) }
    // Saved, so a recreated activity does not sign the user out again in the middle of this sign-in.
    var staleCookiesRemoved by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun collectAllCookies(currentUrl: String?): Pair<String, String> {
        val cm = CookieManager.getInstance()
        val all = (listOfNotNull(currentUrl) + XiaomiCookieParser.SIGN_IN_COOKIE_URLS)
            .mapNotNull { cm.getCookie(it) }
            .joinToString("; ")
        val unlockCookies = listOfNotNull(
            cm.getCookie("https://unlock.update.miui.com/"),
            cm.getCookie("https://unlock.update.intl.miui.com/")
        ).joinToString("; ")
        return all to unlockCookies
    }

    fun finalizeCapture(auth: XiaomiCookieParser.ExtractedXiaomiAuth) {
        if (captured) return
        captured = true
        linkingStep = false
        scope.launch {
            CookieManager.getInstance().flush()
            onLoginSuccess(auth)
            delay(650)
            onBack()
        }
    }

    // While the silent Community SSO hop runs, poll cookies (the token is often set by a redirect/JS
    // without any page callback) and finish as soon as it appears. Fall back to passport-only after 15s.
    LaunchedEffect(linkingStep) {
        if (linkingStep && !captured) {
            var waited = 0L
            while (!captured && waited < 15_000L) {
                delay(700)
                waited += 700
                // Second chance for accounts whose first SSO hop issued no token (e.g. China-region
                // accounts): load the global community landing page, which can set it via its own redirect.
                if (waited in 6_300L..7_000L && !communityFallbackTried) {
                    communityFallbackTried = true
                    statusNotice = "Trying alternate community portal for Mi Apply token..."
                    webViewRef?.post { webViewRef?.loadUrl(COMMUNITY_FALLBACK_URL) }
                }
                val (all, unlockHost) = collectAllCookies(webViewRef?.url)
                val latest = XiaomiCookieParser.extractFullAuthFromCookies(all, unlockHost)
                if (latest != null && !latest.communityToken.isNullOrBlank() && !latest.passToken.isNullOrBlank()) {
                    finalizeCapture(latest)
                    return@LaunchedEffect
                }
            }
            if (!captured) {
                val (all, unlockHost) = collectAllCookies(webViewRef?.url)
                val latest = XiaomiCookieParser.extractFullAuthFromCookies(all, unlockHost) ?: pendingAuth
                if (latest != null && latest.hasAnyAuth) finalizeCapture(latest)
            }
        }
    }

    fun tryExtractAuth(url: String?, allowFollowup: Boolean) {
        if (captured || url.isNullOrBlank()) return
        val (all, unlockHost) = collectAllCookies(url)
        val auth = XiaomiCookieParser.extractFullAuthFromCookies(all, unlockHost) ?: return

        val hasPassport = !auth.passToken.isNullOrBlank() && !auth.userId.isNullOrBlank()
        val hasCommunity = !auth.communityToken.isNullOrBlank()
        val stillOnLoginForm = url.contains("account.xiaomi.com/pass/serviceLogin", ignoreCase = true) ||
            url.contains("account.xiaomi.com/fe/service/login", ignoreCase = true)

        // Everything we need is present.
        if (hasPassport && hasCommunity) {
            finalizeCapture(auth)
            return
        }

        // Passport OK but Mi Apply community token still missing: run the silent Community SSO hop once.
        // Never finish early here (previous behaviour finished on the first redirect and lost the token);
        // the linking poller above completes as soon as the token appears or times out.
        if (hasPassport && !hasCommunity && !stillOnLoginForm) {
            if (!triedCommunityFollowup) {
                triedCommunityFollowup = true
                pendingAuth = auth
                linkingStep = true
                statusNotice = "Account authenticated — linking Mi Apply community token automatically..."
                webViewRef?.post { webViewRef?.loadUrl(COMMUNITY_SSO_URL) }
            } else {
                pendingAuth = auth
            }
            return
        }

        // Community token only (no passport cookies available).
        if (hasCommunity && !hasPassport) {
            finalizeCapture(auth)
        }
    }

    fun switchEndpoint(isFallback: Boolean) {
        val next = (urlIndex + 1) % XIAOMI_LOGIN_URLS.size
        urlIndex = next
        statusNotice = if (isFallback) {
            "Switched to alternate Xiaomi sign-in portal"
        } else {
            "Loaded Xiaomi portal endpoint #${next + 1}"
        }
        webViewRef?.loadUrl(XIAOMI_LOGIN_URLS[next])
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Xiaomi Account Sign In") },
            windowInsets = WindowInsets(0, 0, 0, 0),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                }
            },
            actions = {
                IconButton(onClick = { webViewRef?.reload() }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Reload")
                }
                TextButton(onClick = { switchEndpoint(isFallback = false) }) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Switch")
                }
            }
        )

        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = MiOrange
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MiCyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = statusNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            key(webViewGeneration) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.javaScriptCanOpenWindowsAutomatically = true
                            settings.setSupportMultipleWindows(false)
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.setSupportZoom(true)
                            // Strip WebView '; wv' marker so Xiaomi Passport / OAuth behaves like standard Chrome
                            settings.userAgentString = settings.userAgentString
                                .replace("; wv)", ")")
                                .replace("; wv", "")
                                .replace("Version/4.0 ", "")

                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val reqUri = request?.url ?: return true
                                    val urlStr = reqUri.toString()
                                    val isWeb = urlStr.startsWith("http://") || urlStr.startsWith("https://")
                                    // Verification widgets (CAPTCHA) load in frames from other hosts; the
                                    // allow-list is for the page itself.
                                    if (request?.isForMainFrame == false) return !isWeb
                                    if (isWeb) {
                                        val allowed = XiaomiCookieParser.isAllowedXiaomiHost(reqUri.host)
                                        if (!allowed) {
                                            Toast.makeText(
                                                view?.context ?: return true,
                                                "Blocked external host: ${reqUri.host}",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                        return !allowed
                                    }
                                    return true
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    super.onReceivedHttpError(view, request, errorResponse)
                                    val code = errorResponse?.statusCode ?: return
                                    if (request?.isForMainFrame == true && code in listOf(403, 404)) {
                                        if (linkingStep && pendingAuth != null) {
                                            finalizeCapture(pendingAuth!!)
                                        } else if (urlIndex + 1 < XIAOMI_LOGIN_URLS.size) {
                                            view?.post { switchEndpoint(isFallback = true) }
                                        }
                                    }
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean
                                ) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    tryExtractAuth(url, allowFollowup = false)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    tryExtractAuth(url, allowFollowup = true)
                                }

                                // Unhandled, a dead renderer (low memory while the user reads an OTP in another app)
                                // takes the whole app down. Drop this WebView and build a new one.
                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    webViewRef = null
                                    progress = 0
                                    statusNotice = "The system closed the sign-in page. It has been reloaded."
                                    webViewGeneration++
                                    return true
                                }
                            }

                            webViewRef = this
                            if (staleCookiesRemoved) {
                                loadUrl(XIAOMI_LOGIN_URLS[urlIndex])
                            } else {
                                staleCookiesRemoved = true
                                loadSignedOut(this, XIAOMI_LOGIN_URLS[urlIndex])
                            }
                        }
                    },
                    onRelease = { it.destroy() }
                )
            }

            if (linkingStep && !captured) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(color = MiOrange)
                            Text("Linking Xiaomi Tokens...", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Finalizing persistent Unlock & Community access — no extra OTP needed.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (captured) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.92f)),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = StatusSuccess,
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = "Xiaomi Account Connected!",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = "Persistent unlock session linked across Mi Tool Plus.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
