package com.toothpick.downloader.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSnifferDialog(
    initialUrl: String,
    onDownloadSniffed: (SniffedResource) -> Unit,
    onDismiss: () -> Unit,
) {
    var address by remember {
        mutableStateOf(
            if (initialUrl.startsWith("http://") || initialUrl.startsWith("https://")) {
                initialUrl
            } else {
                "https://duckduckgo.com"
            },
        )
    }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val sniffed = remember { mutableStateListOf<SniffedResource>() }
    val seenUrls = remember { Collections.synchronizedSet(mutableSetOf<String>()) }
    val currentPageUrlRef = remember { AtomicReference(address) }
    val currentPageTitleRef = remember { AtomicReference<String?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.apply {
                    stopLoading()
                    onPause()
                    destroy()
                }
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close")
                        }
                    },
                    title = { Text("Media Sniffer", maxLines = 1) },
                    actions = {
                        if (canGoBack) {
                            IconButton(onClick = { webViewRef?.goBack() }) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                            }
                        }
                        IconButton(onClick = { webViewRef?.reload() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Reload")
                        }
                        IconButton(onClick = { showSheet = true }) {
                            BadgedBox(
                                badge = {
                                    if (sniffed.isNotEmpty()) {
                                        Badge { Text(sniffed.size.toString()) }
                                    }
                                },
                            ) {
                                Icon(Icons.Rounded.Radar, contentDescription = "Sniffed Media")
                            }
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        placeholder = { Text("Enter URL...") },
                    )
                    FilledTonalButton(
                        onClick = {
                            val trimmed = address.trim()
                            if (trimmed.isNotEmpty()) {
                                val target = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                                    trimmed
                                } else {
                                    "https://$trimmed"
                                }
                                currentPageUrlRef.set(target)
                                webViewRef?.loadUrl(target)
                            }
                        },
                        modifier = Modifier.height(48.dp),
                    ) { Text("Go") }
                }

                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.setSupportMultipleWindows(false)
                            val ua = WebViewLoginHelper.sanitizeWebViewUserAgent(settings.userAgentString)
                            settings.userAgentString = ua
                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val target = request?.url?.toString()
                                    return when (val action = SnifferUrlHelper.resolveNavigationOverride(target)) {
                                        SnifferNavAction.Allow -> false
                                        is SnifferNavAction.LoadFallback -> {
                                            currentPageUrlRef.set(action.url)
                                            post {
                                                address = action.url
                                                view?.loadUrl(action.url)
                                            }
                                            true
                                        }
                                        SnifferNavAction.Block -> true
                                    }
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString() ?: return null
                                    val accept = request.requestHeaders["Accept"]
                                    val ref = request.requestHeaders["Referer"]
                                    val pageUrl = currentPageUrlRef.get()
                                    val cookie = runCatching {
                                        val reqCookie = cookieManager.getCookie(reqUrl)?.takeIf { it.isNotBlank() }
                                        val pageCookie = pageUrl?.let { cookieManager.getCookie(it) }?.takeIf { it.isNotBlank() }
                                        reqCookie ?: pageCookie
                                    }.getOrNull()

                                    val item = SnifferUrlHelper.inspectSniffedRequest(
                                        rawUrl = reqUrl,
                                        acceptHeader = accept,
                                        pageTitle = currentPageTitleRef.get(),
                                        pageUrl = pageUrl,
                                        refererHeader = ref,
                                        userAgent = ua,
                                        cookie = cookie,
                                    )
                                    if (item != null && seenUrls.add(item.url)) {
                                        post { sniffed.add(0, item) }
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                                        currentPageUrlRef.set(url)
                                        address = url
                                    }
                                    canGoBack = view?.canGoBack() == true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                                        currentPageUrlRef.set(url)
                                        address = url
                                    }
                                    view?.title?.takeIf { it.isNotBlank() }?.let { currentPageTitleRef.set(it) }
                                    canGoBack = view?.canGoBack() == true
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onReceivedTitle(view: WebView?, title: String?) {
                                    if (!title.isNullOrBlank()) {
                                        currentPageTitleRef.set(title)
                                    }
                                }
                            }
                            loadUrl(address)
                        }
                    },
                )
            }
        }

        if (showSheet) {
            ModalBottomSheet(onDismissRequest = { showSheet = false }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Detected Media (${sniffed.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (sniffed.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    sniffed.clear()
                                    seenUrls.clear()
                                },
                            ) {
                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Clear")
                            }
                        }
                    }
                    if (sniffed.isEmpty()) {
                        Text(
                            text = "Play a video or open a page with media/files; detected streams appear here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height((sniffed.size.coerceAtMost(5) * 76).dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(sniffed, key = { it.url }) { res ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = res.label,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = res.suggestedFilename ?: res.url,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        FilledTonalButton(
                                            onClick = {
                                                onDownloadSniffed(res)
                                                showSheet = false
                                            },
                                        ) {
                                            Icon(Icons.Rounded.Download, contentDescription = "Download")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
