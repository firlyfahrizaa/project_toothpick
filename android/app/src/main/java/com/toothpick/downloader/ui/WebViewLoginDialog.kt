package com.toothpick.downloader.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.toothpick.downloader.auth.LoginPlatform
import org.json.JSONTokener

private const val MOBILE_CHROME_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.6943.137 Mobile Safari/537.36"

private fun usernameExtractJs(platformKey: String): String = when (platformKey) {
    "instagram" -> """
        (function(){
          var m = document.cookie.match(/(?:^|;\s*)ds_user=([^;]+)/);
          if (m && m[1]) return decodeURIComponent(m[1]);
          try { if (window._sharedData && window._sharedData.config && window._sharedData.config.viewer && window._sharedData.config.viewer.username) return window._sharedData.config.viewer.username; } catch(e){}
          var img = document.querySelector("img[alt$=\"'s profile picture\"]");
          if (img && img.alt) return img.alt.replace(/'s profile picture$/i, '');
          var links = document.querySelectorAll('a[href^="/"][role="link"]');
          for (var i=0;i<links.length;i++){
            var h = (links[i].getAttribute('href')||'').replace(/^\/|\/$/g,'');
            if (h && h.indexOf('/')===-1 && !/^(explore|reels|direct|accounts|p|reel|stories)$/i.test(h)) return h;
          }
          return '';
        })()
    """.trimIndent()
    "threads" -> """
        (function(){
          var a = document.querySelector('a[href^="/@"]');
          if (a) { var h = (a.getAttribute('href')||'').split('/')[1] || ''; if (h.startsWith('@')) return h.slice(1); }
          var img = document.querySelector("img[alt$=\"'s profile picture\"]");
          if (img && img.alt) return img.alt.replace(/'s profile picture$/i, '');
          return '';
        })()
    """.trimIndent()
    "tiktok" -> """
        (function(){
          try {
            var el = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
            if (el) {
              var m = (el.textContent||'').match(/"uniqueId"\s*:\s*"([^"]+)"/);
              if (m && m[1]) return m[1];
            }
          } catch(e){}
          var p = document.querySelector('[data-e2e="profile-icon"] a[href^="/@"], a[href^="/@"]');
          if (p) { var seg = (p.getAttribute('href')||'').split('/')[1] || ''; if (seg.startsWith('@')) return seg.slice(1); }
          return '';
        })()
    """.trimIndent()
    "twitter" -> """
        (function(){
          var a = document.querySelector('a[data-testid="AppTabBar_Profile_Link"]');
          if (a) { var h = (a.getAttribute('href')||'').replace(/^\/|\/$/g,''); if (h && h.indexOf('/')===-1) return h; }
          var sw = document.querySelector('[data-testid="SideNav_AccountSwitcher_Button"]');
          if (sw && sw.innerText) { var m = sw.innerText.match(/@([A-Za-z0-9_]{1,30})/); if (m) return m[1]; }
          return '';
        })()
    """.trimIndent()
    "youtube" -> """
        (function(){
          var h = document.querySelector('#channel-handle, yt-formatted-string#account-name');
          if (h && h.textContent && h.textContent.trim()) return h.textContent.trim();
          var av = document.querySelector('button#avatar-btn img');
          if (av && av.alt && av.alt.trim() && !/avatar/i.test(av.alt)) return av.alt.trim();
          try { if (window.ytcfg && window.ytcfg.get) { var em = window.ytcfg.get('DELEGATED_SESSION_ID') || ''; if (em) return em; } } catch(e){}
          return '';
        })()
    """.trimIndent()
    "facebook" -> """
        (function(){
          var el = document.querySelector('[aria-label="Your profile"] span, a[href*="profile.php"] span, a[aria-label*="Profile"]');
          if (el && el.textContent && el.textContent.trim()) return el.textContent.trim();
          return '';
        })()
    """.trimIndent()
    "reddit" -> """
        (function(){
          var a = document.querySelector('a[href^="/user/"]');
          if (a) { var m = (a.getAttribute('href')||'').match(/^\/user\/([^\/?#]+)/); if (m && m[1] && m[1] !== 'me') return m[1]; }
          var btn = document.querySelector('[data-testid="user-drawer-button"]');
          if (btn && btn.textContent) { var t = btn.textContent.trim(); if (t) return t; }
          return '';
        })()
    """.trimIndent()
    else -> "''"
}

private fun parseJsStringResult(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    val parsed = runCatching { JSONTokener(raw).nextValue()?.toString() }.getOrNull() ?: raw
    val clean = parsed.trim().trim('"').trim()
    return clean.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewLoginDialog(
    platform: LoginPlatform,
    hasAuthCookies: () -> Boolean,
    onSaveCookies: (detectedUsername: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var progress by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun extractUsernameAndSave(wv: WebView?) {
        if (wv == null) {
            onSaveCookies(null)
            return
        }
        var done = false
        val finish: (String?) -> Unit = { name ->
            if (!done) {
                done = true
                onSaveCookies(name)
            }
        }
        wv.postDelayed({ finish(null) }, 450L)
        runCatching {
            wv.evaluateJavascript(usernameExtractJs(platform.key)) { raw ->
                wv.post { finish(parseJsStringResult(raw)) }
            }
        }.onFailure {
            finish(null)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close")
                        }
                    },
                    title = {
                        Text(
                            text = "Sign in · ${platform.label}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    actions = {
                        TextButton(onClick = { extractUsernameAndSave(webViewRef) }) {
                            Icon(Icons.Rounded.Check, contentDescription = null)
                            Text("Save")
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                loadError?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(
                                onClick = {
                                    loadError = null
                                    webViewRef?.let { wv ->
                                        if (wv.url.isNullOrBlank()) {
                                            wv.loadUrl(platform.loginUrl)
                                        } else {
                                            wv.reload()
                                        }
                                    }
                                },
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                }
                AndroidView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            setLayerType(View.LAYER_TYPE_HARDWARE, null)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            @Suppress("DEPRECATION")
                            settings.databaseEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.javaScriptCanOpenWindowsAutomatically = true
                            settings.setSupportMultipleWindows(false)
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.userAgentString = MOBILE_CHROME_UA

                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)

                            var cookiesCleared = false
                            var autoSaved = false

                            fun checkAndAutoSave(view: WebView?) {
                                view?.post {
                                    if (autoSaved || !cookiesCleared) return@post
                                    if (hasAuthCookies()) {
                                        autoSaved = true
                                        cm.flush()
                                        view.postDelayed({ extractUsernameAndSave(view) }, 350L)
                                    }
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val scheme = request?.url?.scheme?.lowercase()
                                    return scheme != "http" && scheme != "https"
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    loadError = null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    checkAndAutoSave(view)
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean,
                                ) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    checkAndAutoSave(view)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?,
                                ) {
                                    super.onReceivedError(view, request, error)
                                    if (request?.isForMainFrame == true) {
                                        val desc = error?.description?.toString()?.takeIf { it.isNotBlank() }
                                            ?: "Failed to load login page"
                                        loadError = desc
                                    }
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewRef = this
                            cm.removeAllCookies {
                                cm.flush()
                                post {
                                    cookiesCleared = true
                                    loadUrl(platform.loginUrl)
                                }
                            }
                        }
                    },
                    onRelease = { wv ->
                        wv.stopLoading()
                        wv.destroy()
                    },
                )
            }
        }
    }
}
