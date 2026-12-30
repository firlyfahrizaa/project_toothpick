package com.toothpick.downloader.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaSnifferDialog(
    initialUrl: String,
    onDownloadSniffed: (SniffedDownloadSelection) -> Unit,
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
    var selectedResourceUrl by remember { mutableStateOf<String?>(null) }
    var probingTracks by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val sniffed = remember { mutableStateListOf<SniffedResource>() }
    val seenUrls = remember { mutableSetOf<String>() }
    val generation = remember { AtomicLong() }
    val currentPageUrlRef = remember { AtomicReference(address) }
    val currentPageTitleRef = remember { AtomicReference<String?>(null) }

    fun clearMedia() {
        generation.incrementAndGet()
        sniffed.clear()
        seenUrls.clear()
        selectedResourceUrl = null
    }

    DisposableEffect(Unit) {
        onDispose {
            generation.incrementAndGet()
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

    // Probe unprobed detected media tracks on-demand when the bottom sheet is open
    LaunchedEffect(showSheet) {
        if (!showSheet) return@LaunchedEffect
        snapshotFlow {
            sniffed.filter { !it.probed && it.trackKind != SniffedTrackKind.FILE }.take(4)
        }.collect { batch ->
            if (batch.isEmpty()) return@collect
            probingTracks = true
            try {
                val results = coroutineScope {
                    batch.map { item -> async { SnifferMediaProbe.probeResource(item) } }.awaitAll()
                }
                batch.zip(results).forEach { (original, updated) ->
                    val index = sniffed.indexOfFirst { it === original }
                    if (index >= 0) sniffed[index] = updated
                }
            } finally {
                probingTracks = false
            }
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
                                    val session = generation.get()
                                    val pageUrl = currentPageUrlRef.get()
                                    val item = SnifferUrlHelper.inspectSniffedRequest(
                                        rawUrl = reqUrl,
                                        acceptHeader = accept,
                                        pageTitle = currentPageTitleRef.get(),
                                        pageUrl = pageUrl,
                                        refererHeader = ref,
                                        userAgent = ua,
                                        cookie = null,
                                    )
                                    if (item != null) {
                                        val cookie = if (item.url.startsWith("https://", true)) {
                                            runCatching { cookieManager.getCookie(item.url) }.getOrNull()
                                        } else null
                                        post {
                                            if (generation.get() == session && seenUrls.add(item.url)) {
                                                if (sniffed.size >= 128) seenUrls.remove(sniffed.removeAt(sniffed.lastIndex).url)
                                                sniffed.add(0, item.copy(cookie = cookie))
                                            }
                                        }
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                    if (!url.isNullOrBlank() && url != currentPageUrlRef.get()) {
                                        currentPageUrlRef.set(url)
                                        clearMedia()
                                        address = url
                                    }
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    clearMedia()
                                    currentPageTitleRef.set(null)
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
            ModalBottomSheet(
                onDismissRequest = {
                    showSheet = false
                    selectedResourceUrl = null
                },
            ) {
                val allItems = sniffed.toList()
                val selectedRes = selectedResourceUrl?.let { url ->
                    allItems.firstOrNull { it.url == url }
                }

                if (selectedRes == null) {
                    SniffedMediaListSheet(
                        items = allItems,
                        probing = probingTracks,
                        onClear = ::clearMedia,
                        onSelect = { res ->
                            if (res.trackKind == SniffedTrackKind.FILE) {
                                onDownloadSniffed(
                                    SniffedDownloadSelection(
                                        primary = res,
                                        mode = SnifferDownloadMode.VIDEO_WITH_AUDIO,
                                        qualityLabel = res.label,
                                    ),
                                )
                                showSheet = false
                                selectedResourceUrl = null
                            } else {
                                selectedResourceUrl = res.url
                            }
                        },
                    )
                } else {
                    SniffedQualityOptionsSheet(
                        selected = selectedRes,
                        allItems = allItems,
                        probing = probingTracks,
                        onBack = { selectedResourceUrl = null },
                        onConfirm = { selection ->
                            onDownloadSniffed(selection)
                            showSheet = false
                            selectedResourceUrl = null
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SniffedMediaListSheet(
    items: List<SniffedResource>,
    probing: Boolean,
    onClear: () -> Unit,
    onSelect: (SniffedResource) -> Unit,
) {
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Detected Media (${items.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (probing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            if (items.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Clear")
                }
            }
        }
        if (items.isEmpty()) {
            Text(
                text = "Play a video or open a page with media/files; detected streams appear here with automatic audio & quality detection.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.url }) { res ->
                    val pairedAudio = if (res.trackKind == SniffedTrackKind.VIDEO_ONLY) {
                        SnifferUrlHelper.findBestPairedAudio(res, items)
                    } else {
                        null
                    }
                    val (badgeText, badgeContainer, badgeContent) = when (res.trackKind) {
                        SniffedTrackKind.VIDEO_WITH_AUDIO -> Triple(
                            "Video + Sound",
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        SniffedTrackKind.VIDEO_ONLY -> if (pairedAudio != null) {
                            Triple(
                                "Video + Sound (Auto-merge)",
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        } else {
                            Triple(
                                "Video Only",
                                MaterialTheme.colorScheme.tertiaryContainer,
                                MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                        SniffedTrackKind.AUDIO_ONLY -> Triple(
                            "Sound Only",
                            MaterialTheme.colorScheme.secondaryContainer,
                            MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        SniffedTrackKind.STREAM_PLAYLIST -> if (res.manifestHasAudio == false) {
                            Triple(
                                "Video Only",
                                MaterialTheme.colorScheme.tertiaryContainer,
                                MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        } else {
                            Triple(
                                "Video + Sound",
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        SniffedTrackKind.FILE -> Triple(
                            "File",
                            MaterialTheme.colorScheme.surfaceContainerHighest,
                            MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    val qualityPill = when {
                        res.isStreamPlaylist && res.manifestHeights.isNotEmpty() ->
                            "${res.manifestHeights.first()}p · ${res.manifestHeights.size} qualities"
                        res.height != null -> "${res.height}p"
                        res.bitrateKbps != null -> "${res.bitrateKbps} kbps"
                        else -> res.codecLabel
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(res) },
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = res.suggestedFilename ?: res.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = badgeContainer,
                                    ) {
                                        Text(
                                            text = badgeText,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = badgeContent,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                    if (!qualityPill.isNullOrBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        ) {
                                            Text(
                                                text = qualityPill,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                imageVector = if (res.trackKind == SniffedTrackKind.FILE) {
                                    Icons.Rounded.Download
                                } else {
                                    Icons.Rounded.ChevronRight
                                },
                                contentDescription = "Options",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SniffedQualityOptionsSheet(
    selected: SniffedResource,
    allItems: List<SniffedResource>,
    probing: Boolean,
    onBack: () -> Unit,
    onConfirm: (SniffedDownloadSelection) -> Unit,
) {
    val availableModes = remember(selected, allItems) {
        SnifferUrlHelper.availableModesFor(selected, allItems)
    }
    var activeMode by remember(selected.url, availableModes) {
        mutableStateOf(SnifferUrlHelper.defaultModeFor(selected, allItems))
    }
    val choices = remember(selected, allItems, activeMode) {
        SnifferUrlHelper.buildQualityChoices(selected, allItems, activeMode)
    }
    var chosenChoiceId by remember(selected.url, activeMode, choices.map { it.id }) {
        mutableStateOf(
            choices.firstOrNull { it.primary.url == selected.url }?.id
                ?: choices.firstOrNull()?.id,
        )
    }
    val activeChoice = choices.firstOrNull { it.id == chosenChoiceId } ?: choices.firstOrNull()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Quality & Audio Options",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = selected.suggestedFilename ?: selected.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (probing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
            }
        }

        // Auto-detected audio status banner reflecting the chosen resolution/quality
        if (activeChoice != null) {
            val isSoundOnly = activeChoice.mode == SnifferDownloadMode.AUDIO_ONLY
            val bannerBg = when {
                isSoundOnly -> MaterialTheme.colorScheme.secondaryContainer
                activeChoice.hasSound -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.tertiaryContainer
            }
            val bannerFg = when {
                isSoundOnly -> MaterialTheme.colorScheme.onSecondaryContainer
                activeChoice.hasSound -> MaterialTheme.colorScheme.onPrimaryContainer
                else -> MaterialTheme.colorScheme.onTertiaryContainer
            }
            val bannerIcon = when {
                isSoundOnly -> Icons.Rounded.MusicNote
                activeChoice.hasSound -> Icons.AutoMirrored.Rounded.VolumeUp
                else -> Icons.AutoMirrored.Rounded.VolumeOff
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = bannerBg,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = bannerIcon,
                        contentDescription = null,
                        tint = bannerFg,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = activeChoice.soundSummary,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = bannerFg,
                        )
                        if (!activeChoice.hasSound && activeMode == SnifferDownloadMode.VIDEO_ONLY &&
                            SnifferDownloadMode.VIDEO_WITH_AUDIO !in availableModes
                        ) {
                            Text(
                                text = "Tip: play the video unmuted in the browser so Toothpick can capture its audio track too.",
                                style = MaterialTheme.typography.bodySmall,
                                color = bannerFg,
                            )
                        }
                    }
                }
            }
        }

        // Mode chips: Video + Sound | Video Only | Sound Only
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            FilterChip(
                selected = activeMode == SnifferDownloadMode.VIDEO_WITH_AUDIO,
                onClick = { activeMode = SnifferDownloadMode.VIDEO_WITH_AUDIO },
                enabled = SnifferDownloadMode.VIDEO_WITH_AUDIO in availableModes,
                label = { Text("Video + Sound") },
            )
            FilterChip(
                selected = activeMode == SnifferDownloadMode.VIDEO_ONLY,
                onClick = { activeMode = SnifferDownloadMode.VIDEO_ONLY },
                enabled = SnifferDownloadMode.VIDEO_ONLY in availableModes,
                label = { Text("Video Only") },
            )
            FilterChip(
                selected = activeMode == SnifferDownloadMode.AUDIO_ONLY,
                onClick = { activeMode = SnifferDownloadMode.AUDIO_ONLY },
                enabled = SnifferDownloadMode.AUDIO_ONLY in availableModes,
                label = { Text("Sound Only") },
            )
        }

        // Quality choices for the selected mode
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(choices, key = { it.id }) { choice ->
                val isSelected = choice.id == activeChoice?.id
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { chosenChoiceId = choice.id },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = { chosenChoiceId = choice.id },
                        )
                        Spacer(Modifier.width(4.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = choice.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = choice.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = {
                val chosen = activeChoice ?: return@Button
                onConfirm(
                    SniffedDownloadSelection(
                        primary = chosen.primary,
                        mode = chosen.mode,
                        qualityLabel = chosen.label,
                        maxHeight = chosen.maxHeight,
                        pairedAudio = chosen.pairedAudio,
                        audioFormat = chosen.audioFormat,
                        audioBitrateKbps = chosen.audioBitrateKbps,
                    ),
                )
            },
            enabled = activeChoice != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.Download, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            val modeTag = when (activeChoice?.mode) {
                SnifferDownloadMode.VIDEO_WITH_AUDIO -> "Video + Sound"
                SnifferDownloadMode.VIDEO_ONLY -> "Video Only"
                SnifferDownloadMode.AUDIO_ONLY -> "Sound Only"
                null -> ""
            }
            Text(
                text = if (activeChoice != null) {
                    "Download · ${activeChoice.label} ($modeTag)"
                } else {
                    "Download"
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
