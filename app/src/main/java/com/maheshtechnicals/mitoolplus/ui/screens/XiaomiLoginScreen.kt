package com.maheshtechnicals.mitoolplus.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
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

private val XIAOMI_LOGIN_URLS = listOf(
    "https://sgp-api.buy.mi.com/bbs/api/global/user/login-in?callbackurl=https%3A%2F%2Fnew-ams.c.mi.com%2Fglobal%2F",
    "https://new-ams.c.mi.com/global/"
)

/**
 * Embedded Xiaomi Account & Community WebView login screen.
 * Captures `new_bbs_serviceToken` and `userId` cookies automatically upon login success.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XiaomiLoginScreen(
    onLoginSuccess: (userId: String?, serviceToken: String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var urlIndex by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    var captured by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf("Sign in to your Xiaomi account — unlock token is captured automatically") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            webViewRef?.apply {
                stopLoading()
                destroy()
            }
        }
    }

    fun tryExtractAuth(url: String?) {
        if (captured || url.isNullOrBlank()) return
        val cm = CookieManager.getInstance()
        val cookies = listOfNotNull(
            cm.getCookie(url),
            cm.getCookie("https://new-ams.c.mi.com/global/"),
            cm.getCookie("https://c.mi.com/"),
            cm.getCookie("https://c.mi.com/global/"),
            cm.getCookie("https://sgp-api.buy.mi.com/"),
            cm.getCookie("https://account.xiaomi.com/")
        ).joinToString("; ")

        val auth = XiaomiCookieParser.extractAuthFromCookies(cookies)
        if (auth != null) {
            captured = true
            scope.launch {
                onLoginSuccess(auth.userId, auth.serviceToken)
                cm.flush()
                delay(700)
                onBack()
            }
        }
    }

    fun switchEndpoint(isFallback: Boolean) {
        val next = (urlIndex + 1) % XIAOMI_LOGIN_URLS.size
        urlIndex = next
        if (isFallback) {
            statusNotice = "Switched to fallback Xiaomi portal endpoint"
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
                            // Strip WebView '; wv' marker so Xiaomi WAF/OAuth accepts browser login cleanly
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
                                    if (urlStr.startsWith("http://") || urlStr.startsWith("https://")) {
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
                                    if (request?.isForMainFrame == true && errorResponse?.statusCode == 403) {
                                        if (urlIndex + 1 < XIAOMI_LOGIN_URLS.size) {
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
                                    tryExtractAuth(url)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    tryExtractAuth(url)
                                }
                            }

                            loadUrl(XIAOMI_LOGIN_URLS.first())
                            webViewRef = this
                        }
                    }
                )

                if (captured) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.92f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = StatusSuccess,
                                    modifier = Modifier.size(56.dp)
                                )
                                Text(
                                    text = "Xiaomi Account Connected!",
                                    style = MaterialTheme.typography.titleLarge
                                )
                                Text(
                                    text = "Unlock permission token linked across Mi Tool Plus.",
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
