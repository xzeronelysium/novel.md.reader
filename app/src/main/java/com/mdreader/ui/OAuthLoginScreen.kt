package com.mdreader.ui

import android.os.Message
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mdreader.data.AccountStore
import com.mdreader.data.comments.CommentsRepository
import com.mdreader.data.comics.ComicHttp
import kotlinx.coroutines.delay

/**
 * Browser sign-in for one source: the site's own OAuth page (Google, and Discord for
 * BatCave) runs in a WebView with the app's browser user agent, and the screen watches
 * for the sign-in to land — Asura's tokens in localStorage, the cookie sessions for
 * BatCave and Free Web Novel — then stores the account and closes.
 */
/** The sign-in providers the browser flow offers. */
enum class OAuthProvider { GOOGLE, DISCORD }

@Composable
fun OAuthLoginScreen(
    sourceId: String,
    provider: OAuthProvider,
    repository: CommentsRepository,
    onDone: () -> Unit,
    onCancel: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val title = when (sourceId) {
        AccountStore.SOURCE_ASURA -> "Sign in to Asura Scans"
        AccountStore.SOURCE_BATCAVE ->
            if (provider == OAuthProvider.DISCORD) "Sign in to BatCave with Discord"
            else "Sign in to BatCave with Google"
        else -> "Sign in to Free Web Novel with Google"
    }
    val startUrl = when (sourceId) {
        AccountStore.SOURCE_ASURA -> "https://asurascans.com/api/auth/google"
        AccountStore.SOURCE_BATCAVE ->
            if (provider == OAuthProvider.DISCORD) {
                "https://batcave.biz/index.php?do=auth-social&provider=discord&action=start"
            } else {
                "https://batcave.biz/index.php?do=auth-social&action=go&provider=google"
            }
        else -> "https://freewebnovel.com/login"
    }

    androidx.activity.compose.BackHandler { onCancel() }

    var webView by remember { mutableStateOf<WebView?>(null) }
    var asuraResult by remember { mutableStateOf<String?>(null) }
    var finished by remember { mutableStateOf(false) }

    fun finish() {
        if (!finished) {
            finished = true
            onDone()
        }
    }

    fun harvestAsuraTokens(view: WebView) {
        view.evaluateJavascript(ASURA_TOKEN_JS) { result ->
            if (!result.isNullOrEmpty() && result != "\"\"") {
                asuraResult = result
            }
        }
    }

    fun popupClient(main: WebView): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val onProvider = url.contains("accounts.google.com") || url.contains("discord.com")
            if (!onProvider) {
                main.loadUrl(url)
                view.destroy()
                return true
            }
            return false
        }
    }

    LaunchedEffect(sourceId, provider) {
        while (!finished) {
            // Asura's tokens land in localStorage whenever its landing script runs, which
            // is not always a page-finish we can lean on: keep asking the page directly.
            if (sourceId == AccountStore.SOURCE_ASURA) {
                webView?.let { harvestAsuraTokens(it) }
            }
            val done = when (sourceId) {
                AccountStore.SOURCE_ASURA -> {
                    val raw = asuraResult
                    raw != null && repository.finishAsuraOAuth(raw) != null
                }

                AccountStore.SOURCE_BATCAVE -> repository.pollBatCaveAccount() != null
                else -> repository.pollFwnAccount() != null
            }
            if (done) finish() else delay(1_800)
        }
    }

    DisposableEffect(Unit) {
        onDispose { webView?.destroy() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ScreenPad, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clickable(onClick = onCancel)
                    .semantics {
                        contentDescription = "Cancel sign-in"
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
                Spacer(Modifier.height(3.dp))
                Micro(text = "Sign-in happens on the site itself")
            }
        }
        Hairline()

        AndroidView(
            factory = { context ->
                WebView(context).also { view ->
                    webView = view
                    view.settings.javaScriptEnabled = true
                    view.settings.domStorageEnabled = true
                    // Google's sign-in flow opens popup windows (account chooser, 2FA
                    // prompts); a WebView that drops new windows loses the flow midway
                    // and Google restarts it. Take popups into a throwaway view and hand
                    // their final redirect back to the main view.
                    view.settings.setSupportMultipleWindows(true)
                    view.settings.javaScriptCanOpenWindowsAutomatically = true
                    // A plain Chrome string with no embedded-webview marker: Google's
                    // sign-in page turns embedded webviews away, and this is the same
                    // browser identity the rest of the app presents.
                    view.settings.userAgentString = ComicHttp.BROWSER_UA
                    CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
                    view.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            parent: WebView,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message,
                        ): Boolean {
                            val popup = WebView(parent.context).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = ComicHttp.BROWSER_UA
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                webViewClient = popupClient(parent)
                            }
                            val transport = resultMsg.obj as? WebView.WebViewTransport
                                ?: return false
                            transport.webView = popup
                            resultMsg.sendToTarget()
                            return true
                        }
                    }
                    if (sourceId == AccountStore.SOURCE_ASURA) {
                        view.webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String) {
                                harvestAsuraTokens(view)
                            }
                        }
                    }
                    view.loadUrl(startUrl)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }
}

private const val ASURA_TOKEN_JS =
    "(function(){var h=location.hash||'';var m=h.match(/access_token=([^&]+)/);" +
        "var a=(m&&decodeURIComponent(m[1]))||localStorage.getItem('access_token')||'';" +
        "if(!a)return '';" +
        "return JSON.stringify({a:a,r:localStorage.getItem('refresh_token')||''," +
        "u:localStorage.getItem('user')||''})})()"
