package com.toothpick.downloader.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toothpick.downloader.auth.LoginPlatform
import com.toothpick.downloader.auth.SupportedLoginPlatforms
import com.toothpick.downloader.data.DownloadRepository
import com.toothpick.downloader.data.HybridInspection
import com.toothpick.downloader.formatBytes
import com.toothpick.downloader.formatSpeed
import com.toothpick.downloader.hybrid.YtdlpChannel
import com.toothpick.downloader.hybrid.YtdlpFormatOption
import com.toothpick.downloader.hybrid.assetThumbnailUrl
import com.toothpick.downloader.hybrid.isCarouselItems
import com.toothpick.downloader.storage.MediaStoreExporter
import com.toothpick.downloader.update.AppUpdater
import com.toothpick.downloader.update.ReleaseInfo
import kotlinx.coroutines.launch
import uniffi.toothpick_core.DownloadItem
import uniffi.toothpick_core.DownloadStatus
import uniffi.toothpick_core.ExtractedMedia
import uniffi.toothpick_core.MediaAsset
import uniffi.toothpick_core.MediaCategory
import uniffi.toothpick_core.Platform

enum class TopTab(val label: String, val icon: ImageVector) {
    GRAB("Grab", Icons.Rounded.Link),
    QUEUE("Queue", Icons.Rounded.Download),
    LIBRARY("Library", Icons.Rounded.FolderOpen),
    SETTINGS("Settings", Icons.Rounded.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToothpickAppUi(
    repository: DownloadRepository,
    sharedUrl: String?,
    onSharedUrlConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val downloads by repository.downloads.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val appScope = rememberCoroutineScope()
    var currentTab by rememberSaveable { mutableStateOf(TopTab.GRAB) }
    var pendingUpdateRelease by remember { mutableStateOf<ReleaseInfo?>(null) }
    val updateSignatureMismatch by repository.updateSignatureMismatch.collectAsState()

    LaunchedEffect(sharedUrl) {
        if (!sharedUrl.isNullOrBlank()) {
            repository.updateGrabUrl(sharedUrl)
            currentTab = TopTab.GRAB
            onSharedUrlConsumed()
        }
    }

    LaunchedEffect(Unit) {
        repository.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(Unit) {
        repository.checkAutoUpdateIfAllowed()?.let { rel ->
            pendingUpdateRelease = rel
        }
    }

    pendingUpdateRelease?.let { rel ->
        UpdatePromptDialog(
            currentVersion = AppUpdater.currentVersionName(context),
            release = rel,
            onUpdateNow = {
                pendingUpdateRelease = null
                repository.downloadAppUpdate(rel)
                currentTab = TopTab.QUEUE
            },
            onLater = {
                pendingUpdateRelease = null
            },
            onDontShowToday = {
                repository.dismissUpdateForToday()
                pendingUpdateRelease = null
            },
        )
    }

    updateSignatureMismatch?.let { mismatch ->
        UpdateSignatureMismatchDialog(
            filename = mismatch.filename,
            onDismiss = {
                repository.dismissUpdateSignatureMismatch()
            },
        )
    }

    val activeCount = downloads.count {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.PROBING ||
            it.status == DownloadStatus.QUEUED
    }
    val useRail = LocalConfiguration.current.screenWidthDp >= 600

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                key(data) {
                    val dismissState = rememberSwipeToDismissBoxState(
                        confirmValueChange = { value ->
                            if (value != SwipeToDismissBoxValue.Settled) {
                                data.dismiss()
                                true
                            } else {
                                false
                            }
                        },
                    )
                    SwipeToDismissBox(
                        state = dismissState,
                        backgroundContent = {},
                        content = { Snackbar(snackbarData = data) },
                    )
                }
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = when (currentTab) {
                            TopTab.GRAB -> "Toothpick"
                            TopTab.QUEUE -> "Queue"
                            TopTab.LIBRARY -> "Library"
                            TopTab.SETTINGS -> "Settings"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                },
            )
        },
        bottomBar = {
            if (!useRail) {
                NavigationBar {
                    TopTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = {
                                TabIconWithBadge(tab, activeCount)
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (useRail) {
                NavigationRail {
                    TopTab.entries.forEach { tab ->
                        NavigationRailItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = { TabIconWithBadge(tab, activeCount) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                when (currentTab) {
                    TopTab.GRAB -> GrabScreen(
                        repository = repository,
                        activeDownloads = downloads.filter {
                            it.status == DownloadStatus.DOWNLOADING ||
                                it.status == DownloadStatus.PROBING ||
                                it.status == DownloadStatus.QUEUED
                        },
                        onOpenQueue = { currentTab = TopTab.QUEUE },
                        onOpenSettings = { currentTab = TopTab.SETTINGS },
                    )
                    TopTab.QUEUE -> QueueScreen(
                        items = downloads.filter { it.status != DownloadStatus.COMPLETED },
                        repository = repository,
                    )
                    TopTab.LIBRARY -> LibraryScreen(
                        repository = repository,
                        items = downloads.filter { it.status == DownloadStatus.COMPLETED },
                        onDeleteItems = { ids, deleteFromStorage ->
                            if (ids.isEmpty()) return@LibraryScreen
                            appScope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                val pending = repository.stageDelete(ids, deleteFromStorage)
                                val label = when {
                                    ids.size == 1 && deleteFromStorage -> "Deleted 1 file & storage"
                                    ids.size == 1 -> "Removed 1 item"
                                    deleteFromStorage -> "Deleted ${ids.size} files & storage"
                                    else -> "Removed ${ids.size} items"
                                }
                                val result = snackbarHostState.showSnackbar(
                                    message = label,
                                    actionLabel = "Undo",
                                    duration = SnackbarDuration.Long,
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    repository.undoPendingDelete(pending)
                                } else {
                                    repository.commitPendingDelete(pending)
                                }
                            }
                        },
                    )
                    TopTab.SETTINGS -> SettingsScreen(repository = repository)
                }
            }
        }
    }
}

@Composable
private fun TabIconWithBadge(tab: TopTab, activeCount: Int) {
    if (tab == TopTab.QUEUE && activeCount > 0) {
        BadgedBox(badge = { Badge { Text(activeCount.toString()) } }) {
            Icon(tab.icon, contentDescription = tab.label)
        }
    } else {
        Icon(tab.icon, contentDescription = tab.label)
    }
}

@Composable
private fun GrabScreen(
    repository: DownloadRepository,
    activeDownloads: List<DownloadItem>,
    onOpenQueue: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val grab by repository.grabState.collectAsState()
    var showSniffer by remember { mutableStateOf(false) }
    var activePreview by remember { mutableStateOf<PreviewPayload?>(null) }
    var activeLoginPlatform by remember { mutableStateOf<LoginPlatform?>(null) }

    val urlInput = grab.urlInput
    val inspecting = grab.inspecting
    val inspection = grab.inspection
    val extractError = grab.extractError
    val selectedIds = grab.selectedIds
    val nativeFilter = grab.nativeFilter
    val ytdlpAudioMode = grab.ytdlpAudioMode
    val selectedYtdlpOption = grab.selectedYtdlpOption
    val includeSubtitles = grab.includeSubtitles
    val allowPlaylist = grab.allowPlaylist
    val livePhotoMode = grab.livePhotoMode
    val livePhotoDurationSec = grab.livePhotoDurationSec
    val livePhotoLoop = grab.livePhotoLoop
    val videoWithAudio = grab.videoWithAudio
    val extractAudioFromVideo = grab.extractAudioFromVideo
    val activeAccountId = grab.activeAccountId
    val savedAccounts by repository.savedAccounts.collectAsState()
    val selectedAccountByPlatform by repository.selectedAccountByPlatform.collectAsState()
    val urlPlatformKey = remember(urlInput, savedAccounts) {
        if (urlInput.isBlank()) null else repository.cookieJar.platformKeyForUrl(urlInput)
    }
    val urlPlatformAccounts = remember(urlPlatformKey, savedAccounts) {
        if (urlPlatformKey != null) savedAccounts.filter { it.platformKey == urlPlatformKey } else emptyList()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Media & File Grabber",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        AssistChip(
                            onClick = { showSniffer = true },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Radar,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = { Text("Sniffer", maxLines = 1, softWrap = false) },
                        )
                    }

                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { repository.updateGrabUrl(it) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(
                                text = "Paste link or magnet:?",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        singleLine = true,
                        maxLines = 1,
                        shape = RoundedCornerShape(14.dp),
                        trailingIcon = {
                            if (urlInput.isNotEmpty()) {
                                IconButton(onClick = { repository.clearGrab() }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Clear URL")
                                }
                            } else {
                                IconButton(onClick = {
                                    val clip = clipboard.getText()?.text.orEmpty().trim()
                                    if (clip.isNotEmpty()) repository.updateGrabUrl(clip)
                                }) {
                                    Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste URL")
                                }
                            }
                        },
                    )

                    if (urlPlatformKey != null && urlPlatformAccounts.size >= 2) {
                        val selectedAccId = selectedAccountByPlatform[urlPlatformKey]
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item(key = "auto") {
                                FilterChip(
                                    selected = selectedAccId == null,
                                    onClick = { repository.selectPlatformAccount(urlPlatformKey, null) },
                                    label = { Text("Auto", maxLines = 1, softWrap = false) },
                                )
                            }
                            items(urlPlatformAccounts, key = { it.id }) { acc ->
                                FilterChip(
                                    selected = selectedAccId == acc.id,
                                    onClick = { repository.selectPlatformAccount(urlPlatformKey, acc.id) },
                                    label = { Text(acc.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }

                    Button(
                        onClick = { repository.checkGrabLink() },
                        enabled = urlInput.isNotBlank() && !inspecting,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        if (inspecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Checking...")
                        } else {
                            Icon(Icons.Rounded.Search, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Check Link")
                        }
                    }

                    if (extractError != null) {
                        val guidance = remember(urlInput, extractError, urlPlatformAccounts) {
                            ExtractionErrorGuide.build(
                                url = urlInput,
                                rawError = extractError,
                                hasSavedAccountForPlatform = urlPlatformAccounts.isNotEmpty(),
                                savedAccountCountForPlatform = urlPlatformAccounts.size,
                            )
                        }
                        ExtractionErrorCard(
                            guidance = guidance,
                            onSignInPlatform = { platform -> activeLoginPlatform = platform },
                            onOpenSniffer = { showSniffer = true },
                            onOpenSettings = onOpenSettings,
                            onDownloadDirect = {
                                repository.enqueue(urlInput)
                                repository.clearGrab()
                            },
                        )
                    }
                }
            }
        }

        when (val cur = inspection) {
            is HybridInspection.Native -> {
                val media = cur.media
                val videos = media.items.filter { it.category == MediaCategory.VIDEO }
                val photos = media.items.filter { it.category == MediaCategory.PHOTO }
                val audios = media.items.filter { it.category == MediaCategory.AUDIO }
                val isCarousel = isCarouselItems(media.items)
                val categoryCount = listOf(videos.isNotEmpty(), photos.isNotEmpty(), audios.isNotEmpty()).count { it }
                val visibleItems = if (nativeFilter != null && categoryCount > 1) {
                    media.items.filter { it.category == nativeFilter }
                } else {
                    media.items
                }

                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                item {
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(platformDisplayName(media.platform), maxLines = 1, softWrap = false) },
                                    )
                                }
                                item {
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(contentSummaryLabel(media.items), maxLines = 1, softWrap = false) },
                                    )
                                }
                            }

                            val previewThumb = media.thumbnailUrl
                                ?: media.items.firstNotNullOfOrNull { assetThumbnailUrl(it) }
                            val previewHeaders = sanitizePreviewHeaders(
                                (videos.firstOrNull()?.headers
                                    ?: photos.firstOrNull()?.headers
                                    ?: audios.firstOrNull()?.headers).orEmpty(),
                            )
                            val openPreviewForAsset: (MediaAsset?) -> Unit = { target ->
                                val sourceItems = if (target != null && !isCarousel) media.items else visibleItems
                                val payload = buildPreviewPayloadForAssets(
                                    title = media.title,
                                    assets = sourceItems,
                                    fallbackThumb = previewThumb,
                                    targetAssetId = target?.id,
                                ) ?: previewThumb?.let { thumb ->
                                    PreviewPayload(
                                        title = media.title,
                                        slides = listOf(
                                            PreviewSlide(
                                                title = media.title,
                                                type = PreviewMediaType.PHOTO,
                                                mediaUrl = thumb,
                                                thumbnailUrl = thumb,
                                                headers = previewHeaders,
                                            ),
                                        ),
                                    )
                                }
                                if (payload != null) {
                                    activePreview = payload
                                }
                            }

                            MediaPreviewBanner(
                                thumbnailUrl = previewThumb,
                                hasPlayableVideo = videos.isNotEmpty(),
                                photoCount = photos.size,
                                videoCount = if (isCarousel) videos.size else if (videos.isNotEmpty()) 1 else 0,
                                audioCount = audios.size,
                                headers = previewHeaders,
                                onOpenPreview = { openPreviewForAsset(null) },
                            )

                            if (!media.author.isNullOrBlank()) {
                                Text(
                                    text = media.author!!,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            Text(
                                text = media.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            val isTikTokPhotoPost = media.platform == Platform.TIK_TOK && photos.isNotEmpty()
                            if (categoryCount > 1 || isTikTokPhotoPost) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (categoryCount > 1) {
                                        item {
                                            FilterChip(
                                                selected = !livePhotoMode && nativeFilter == null,
                                                onClick = {
                                                    val defaultAll = if (isCarousel) {
                                                        val visual = media.items.filter { it.category != MediaCategory.AUDIO }
                                                        (if (visual.isNotEmpty()) visual else media.items).map { it.id }.toSet()
                                                    } else {
                                                        null
                                                    }
                                                    repository.selectGrabNativeFilter(
                                                        category = null,
                                                        selectedIds = defaultAll,
                                                    )
                                                },
                                                label = { Text("All (${media.items.size})", maxLines = 1, softWrap = false) },
                                            )
                                        }
                                    }
                                    if (isTikTokPhotoPost) {
                                        item {
                                            FilterChip(
                                                selected = livePhotoMode,
                                                onClick = {
                                                    repository.setGrabLivePhotoMode(
                                                        enabled = true,
                                                        photoIds = photos.map { it.id }.toSet(),
                                                    )
                                                },
                                                label = { Text("Live Photo (Video)", maxLines = 1, softWrap = false) },
                                            )
                                        }
                                    }
                                    if (videos.isNotEmpty()) {
                                        item {
                                            FilterChip(
                                                selected = !livePhotoMode && nativeFilter == MediaCategory.VIDEO,
                                                onClick = {
                                                    val defaultVids = if (isCarousel) {
                                                        videos.map { it.id }.toSet()
                                                    } else {
                                                        setOf(videos.first().id)
                                                    }
                                                    repository.selectGrabNativeFilter(
                                                        MediaCategory.VIDEO,
                                                        defaultVids,
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        if (videos.size > 1 && isCarousel) "Videos (${videos.size})" else "Video",
                                                        maxLines = 1,
                                                        softWrap = false,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                    if (photos.isNotEmpty()) {
                                        item {
                                            FilterChip(
                                                selected = !livePhotoMode && nativeFilter == MediaCategory.PHOTO,
                                                onClick = {
                                                    repository.selectGrabNativeFilter(
                                                        MediaCategory.PHOTO,
                                                        photos.map { it.id }.toSet(),
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        if (photos.size > 1) "Photos (${photos.size})" else "Photo",
                                                        maxLines = 1,
                                                        softWrap = false,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                    if (audios.isNotEmpty()) {
                                        item {
                                            FilterChip(
                                                selected = !livePhotoMode && nativeFilter == MediaCategory.AUDIO,
                                                onClick = {
                                                    repository.selectGrabNativeFilter(
                                                        MediaCategory.AUDIO,
                                                        audios.map { it.id }.toSet(),
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        when {
                                                            media.platform == Platform.TIK_TOK -> "Sound Only"
                                                            audios.size > 1 -> "Audio (${audios.size})"
                                                            else -> "Audio Only"
                                                        },
                                                        maxLines = 1,
                                                        softWrap = false,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            val hasSelectedVideo = media.items.any { it.category == MediaCategory.VIDEO && it.id in selectedIds }
                            val isNonTikTokVideoMode = media.platform != Platform.TIK_TOK &&
                                videos.isNotEmpty() &&
                                (nativeFilter == MediaCategory.VIDEO || (nativeFilter == null && hasSelectedVideo))
                            if (isNonTikTokVideoMode) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item {
                                        FilterChip(
                                            selected = videoWithAudio && !extractAudioFromVideo,
                                            onClick = { repository.setGrabVideoAudioMode(withAudio = true, extractAudioOnly = false) },
                                            label = { Text("With Audio", maxLines = 1, softWrap = false) },
                                        )
                                    }
                                    item {
                                        FilterChip(
                                            selected = !videoWithAudio && !extractAudioFromVideo,
                                            onClick = { repository.setGrabVideoAudioMode(withAudio = false, extractAudioOnly = false) },
                                            label = { Text("No Audio (Muted)", maxLines = 1, softWrap = false) },
                                        )
                                    }
                                    item {
                                        FilterChip(
                                            selected = extractAudioFromVideo,
                                            onClick = { repository.setGrabVideoAudioMode(withAudio = true, extractAudioOnly = true) },
                                            label = { Text("Extract MP3", maxLines = 1, softWrap = false) },
                                        )
                                    }
                                }
                            }

                            if (isTikTokPhotoPost && livePhotoMode) {
                                val selectedPhotosCount = photos.count { it.id in selectedIds }.coerceAtLeast(1)
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "Duration: ${livePhotoDurationSec}s",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = if (audios.isNotEmpty()) "Video + Sound" else "Video (no sound)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Slider(
                                            value = livePhotoDurationSec.toFloat(),
                                            onValueChange = { v ->
                                                repository.setGrabLivePhotoDuration(kotlin.math.round(v).toInt())
                                            },
                                            valueRange = 3f..60f,
                                            steps = 56,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            FilterChip(
                                                selected = !livePhotoLoop,
                                                onClick = { repository.setGrabLivePhotoLoop(false) },
                                                label = { Text("Pause (1s)", maxLines = 1, softWrap = false) },
                                            )
                                            FilterChip(
                                                selected = livePhotoLoop,
                                                onClick = { repository.setGrabLivePhotoLoop(true) },
                                                label = { Text("Loop", maxLines = 1, softWrap = false) },
                                            )
                                        }
                                        if (selectedPhotosCount > 1) {
                                            val perPhoto = livePhotoDurationSec.toFloat() / selectedPhotosCount
                                            Text(
                                                text = "$selectedPhotosCount photos · ~${"%.1f".format(perPhoto)}s per photo",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }

                            if (visibleItems.size > 1) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "${visibleItems.size} items",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(onClick = {
                                        val allSelected = visibleItems.all { it.id in selectedIds }
                                        if (allSelected) {
                                            repository.setGrabSelection(selectedIds - visibleItems.map { it.id }.toSet())
                                        } else {
                                            repository.setGrabSelection(selectedIds + visibleItems.map { it.id }.toSet())
                                        }
                                    }) {
                                        Text(if (visibleItems.all { it.id in selectedIds }) "Clear" else "Select All")
                                    }
                                }
                            }

                            visibleItems.forEach { asset ->
                                val checked = asset.id in selectedIds
                                val canPreview = asset.category != MediaCategory.FILE
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (checked) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    onClick = { repository.toggleGrabSelection(asset.id) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { repository.toggleGrabSelection(asset.id) },
                                        )
                                        if (isCarousel || asset.category != MediaCategory.FILE) {
                                            AssetThumbnailBox(
                                                asset = asset,
                                                onClick = if (canPreview) ({ openPreviewForAsset(asset) }) else null,
                                            )
                                            Spacer(Modifier.width(10.dp))
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = asset.qualityLabel,
                                                style = MaterialTheme.typography.labelLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = asset.filename,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        asset.sizeBytes?.toLong()?.takeIf { it > 0L }?.let { sz ->
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = formatBytes(sz),
                                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (canPreview) {
                                            IconButton(onClick = { openPreviewForAsset(asset) }) {
                                                Icon(
                                                    imageVector = when (asset.category) {
                                                        MediaCategory.VIDEO -> Icons.Rounded.PlayArrow
                                                        MediaCategory.AUDIO -> Icons.Rounded.Audiotrack
                                                        else -> Icons.Rounded.Visibility
                                                    },
                                                    contentDescription = "Preview ${asset.qualityLabel}",
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Button(
                                onClick = {
                                    if (isTikTokPhotoPost && livePhotoMode) {
                                        val chosenPhotos = photos.filter { it.id in selectedIds }
                                        if (chosenPhotos.isNotEmpty()) {
                                            repository.enqueueTikTokLivePhoto(
                                                title = media.title,
                                                sourceUrl = media.sourceUrl,
                                                photos = chosenPhotos,
                                                audio = audios.firstOrNull(),
                                                durationSec = livePhotoDurationSec,
                                                loopContinuous = livePhotoLoop,
                                                accountId = activeAccountId,
                                            )
                                            repository.clearGrab()
                                        }
                                    } else {
                                        val chosen = media.items.filter { it.id in selectedIds }
                                        if (chosen.isNotEmpty()) {
                                            repository.enqueueAssets(
                                                assets = chosen,
                                                accountId = activeAccountId,
                                                stripAudio = isNonTikTokVideoMode && !videoWithAudio && !extractAudioFromVideo,
                                                extractAudioOnly = isNonTikTokVideoMode && extractAudioFromVideo,
                                            )
                                            repository.clearGrab()
                                        }
                                    }
                                },
                                enabled = selectedIds.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    when {
                                        isTikTokPhotoPost && livePhotoMode -> "Download Live Photo (${livePhotoDurationSec}s MP4)"
                                        isNonTikTokVideoMode && extractAudioFromVideo -> "Extract MP3 (${selectedIds.size})"
                                        nativeFilter == MediaCategory.AUDIO -> if (selectedIds.size > 1) "Download Audio (${selectedIds.size})" else "Download Audio"
                                        nativeFilter == MediaCategory.PHOTO && selectedIds.size > 1 -> "Download ${selectedIds.size} Photos"
                                        else -> "Download (${selectedIds.size})"
                                    },
                                )
                            }
                        }
                    }
                }
            }
            is HybridInspection.Ytdlp -> {
                val info = cur.info
                val videoOptions = info.options.filter { !it.isAudioOnly }
                val audioOptions = info.options.filter { it.isAudioOnly }
                val displayedOptions = if (ytdlpAudioMode) audioOptions else videoOptions

                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                item {
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(info.platformLabel, maxLines = 1, softWrap = false) },
                                    )
                                }
                                item {
                                    val typeLabel = buildString {
                                        append(if (info.isPlaylist) "Playlist (${info.playlistCount})" else "Video & MP3")
                                        info.durationSec?.takeIf { it > 0 }?.let {
                                            append(" · ")
                                            append(formatDuration(it))
                                        }
                                    }
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(typeLabel, maxLines = 1, softWrap = false) },
                                    )
                                }
                            }

                            MediaPreviewBanner(
                                thumbnailUrl = info.thumbnailUrl,
                                hasPlayableVideo = info.previewQualities.isNotEmpty() || !info.previewVideoUrl.isNullOrBlank(),
                                photoCount = 0,
                                headers = info.previewHeaders,
                                onOpenPreview = {
                                    buildYtdlpPreviewPayload(info)?.let { activePreview = it }
                                },
                            )

                            if (!info.uploader.isNullOrBlank()) {
                                Text(
                                    text = info.uploader,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Text(
                                text = info.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = !ytdlpAudioMode,
                                    onClick = {
                                        repository.setGrabYtdlpMode(false, videoOptions.firstOrNull())
                                    },
                                    label = { Text("Video (MP4)", maxLines = 1, softWrap = false) },
                                )
                                FilterChip(
                                    selected = ytdlpAudioMode,
                                    onClick = {
                                        repository.setGrabYtdlpMode(true, audioOptions.firstOrNull())
                                    },
                                    label = { Text("Audio (MP3)", maxLines = 1, softWrap = false) },
                                )
                            }

                            if (!ytdlpAudioMode) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = videoWithAudio,
                                        onClick = { repository.setGrabVideoWithAudio(true) },
                                        label = { Text("With Audio", maxLines = 1, softWrap = false) },
                                    )
                                    FilterChip(
                                        selected = !videoWithAudio,
                                        onClick = { repository.setGrabVideoWithAudio(false) },
                                        label = { Text("No Audio (Muted)", maxLines = 1, softWrap = false) },
                                    )
                                }
                            }

                            if (!ytdlpAudioMode && (info.hasSubtitles || info.isPlaylist)) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (info.hasSubtitles) {
                                        item {
                                            FilterChip(
                                                selected = includeSubtitles,
                                                onClick = { repository.setGrabSubtitles(!includeSubtitles) },
                                                label = { Text("Embed Subtitles", maxLines = 1, softWrap = false) },
                                            )
                                        }
                                    }
                                    if (info.isPlaylist) {
                                        item {
                                            FilterChip(
                                                selected = allowPlaylist,
                                                onClick = { repository.setGrabPlaylist(!allowPlaylist) },
                                                label = { Text("Full Playlist (${info.playlistCount})", maxLines = 1, softWrap = false) },
                                            )
                                        }
                                    }
                                }
                            }

                            displayedOptions.forEach { opt ->
                                val selected = selectedYtdlpOption?.id == opt.id
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    onClick = { repository.selectGrabYtdlpOption(opt) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(
                                            selected = selected,
                                            onClick = { repository.selectGrabYtdlpOption(opt) },
                                        )
                                        Text(
                                            text = opt.label,
                                            style = MaterialTheme.typography.labelLarge,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        opt.estimatedSizeBytes?.takeIf { it > 0L }?.let { sz ->
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = "~${formatBytes(sz)}",
                                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }

                            Button(
                                onClick = {
                                    val chosen = selectedYtdlpOption ?: displayedOptions.firstOrNull()
                                    if (chosen != null) {
                                        repository.enqueueYtdlp(
                                            info = info,
                                            option = chosen,
                                            includeSubtitles = includeSubtitles,
                                            allowPlaylist = allowPlaylist,
                                            includeAudio = videoWithAudio,
                                            accountId = activeAccountId,
                                        )
                                        repository.clearGrab()
                                    }
                                },
                                enabled = selectedYtdlpOption != null,
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (ytdlpAudioMode) "Download MP3" else "Download Video")
                            }
                        }
                    }
                }
            }
            is HybridInspection.Torrent -> {
                val info = cur.info
                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                item {
                                    AssistChip(
                                        onClick = {},
                                        label = { Text("BitTorrent · No-Seed", maxLines = 1, softWrap = false) },
                                    )
                                }
                                item {
                                    AssistChip(
                                        onClick = {},
                                        label = {
                                            Text(
                                                "${info.files.size} file(s) · ${formatBytes(info.totalBytes.toLong())}",
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                            Text(
                                text = info.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Download-only mode: P2P upload/seeding is disabled. Disconnects swarm at 100%.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            info.files.forEach { f ->
                                val key = f.index.toString()
                                val checked = key in selectedIds
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (checked) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    onClick = { repository.toggleGrabSelection(key) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { repository.toggleGrabSelection(key) },
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = f.path,
                                                style = MaterialTheme.typography.labelLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = formatBytes(f.sizeBytes.toLong()),
                                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    val indices = selectedIds.mapNotNull { it.toUIntOrNull() }
                                    repository.enqueueTorrent(info.source, indices, info.name)
                                    repository.clearGrab()
                                },
                                enabled = selectedIds.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Download (${selectedIds.size}) · No-Seed")
                            }
                        }
                    }
                }
            }
            null -> {}
        }

        if (activeDownloads.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Active (${activeDownloads.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FilledTonalButton(onClick = onOpenQueue) {
                        Text("Open Queue")
                    }
                }
            }
            items(activeDownloads.take(3), key = { it.id }) { item ->
                DownloadRowCard(item = item, repository = repository)
            }
        }
    }

    if (showSniffer) {
        MediaSnifferDialog(
            initialUrl = urlInput,
            onDownloadSniffed = { selection -> repository.enqueueSniffedSelection(selection) },
            onDismiss = { showSniffer = false },
        )
    }

    activePreview?.let { payload ->
        MediaPreviewDialog(
            payload = payload,
            refreshVideo = remember(payload) { suspend { repository.refreshVideoPreview(urlInput, activeAccountId) } },
            onDismiss = { activePreview = null },
        )
    }

    activeLoginPlatform?.let { platform ->
        WebViewLoginDialog(
            platform = platform,
            hasAuthCookies = { repository.cookieJar.hasAuthCookiesInWebView(platform) },
            onSaveCookies = { detectedUsername ->
                if (repository.saveWebViewCookies(platform, detectedUsername)) {
                    activeLoginPlatform = null
                    repository.checkGrabLink()
                }
            },
            onDismiss = { activeLoginPlatform = null },
        )
    }
}

@Composable
private fun QueueScreen(
    items: List<DownloadItem>,
    repository: DownloadRepository,
) {
    if (items.isEmpty()) {
        EmptyState(
            icon = Icons.Rounded.Speed,
            title = "Queue is clear",
            subtitle = "Paste any direct file link in Grab or share a link from another app to start a multi-segment download.",
        )
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(items, key = { it.id }) { item ->
            DownloadRowCard(item = item, repository = repository)
        }
    }
}

@Composable
private fun DownloadRowCard(
    item: DownloadItem,
    repository: DownloadRepository,
) {
    val total = item.totalBytes?.toLong() ?: 0L
    val downloaded = item.downloadedBytes.toLong()
    val progress = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = categoryIcon(item.category),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.filename,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val pct = if (total > 0L) ((downloaded * 100L) / total).coerceIn(0L, 100L) else null
                    val meta = buildString {
                        if (downloaded == 0L && total == 0L && item.status == DownloadStatus.DOWNLOADING) {
                            append("Connecting...")
                        } else {
                            append(formatBytes(downloaded))
                            if (total > 0L) {
                                append(" / ")
                                append(formatBytes(total))
                                if (pct != null && item.status == DownloadStatus.DOWNLOADING) {
                                    append(" ($pct%)")
                                }
                            }
                        }
                        if (item.status != DownloadStatus.DOWNLOADING) {
                            append(" · ")
                            append(item.status.name.lowercase().replaceFirstChar { it.uppercase() })
                        }
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (item.status == DownloadStatus.DOWNLOADING) {
                        val speedLabel = if (item.speedBps > 0u) {
                            buildString {
                                append("↓ ")
                                append(formatSpeed(item.speedBps.toLong()))
                                if (item.activeSegments > 1u) {
                                    append(" · ${item.activeSegments}x")
                                }
                            }
                        } else {
                            "Preparing stream..."
                        }
                        Text(
                            text = speedLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFeatureSettings = "tnum",
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (repository.isLocalManagedId(item.id)) {
                    if (item.status == DownloadStatus.DOWNLOADING) {
                        IconButton(onClick = { repository.cancel(item.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Cancel download")
                        }
                    }
                } else if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.PROBING ||
                    item.status == DownloadStatus.QUEUED) {
                    IconButton(onClick = { repository.pause(item.id) }) {
                        Icon(Icons.Rounded.Pause, contentDescription = "Pause")
                    }
                } else if (item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.FAILED || item.status == DownloadStatus.CANCELLED) {
                    IconButton(onClick = { repository.resume(item.id) }) {
                        Icon(
                            if (item.status == DownloadStatus.FAILED) Icons.Rounded.Refresh else Icons.Rounded.PlayArrow,
                            contentDescription = "Resume",
                        )
                    }
                }
                IconButton(onClick = { repository.remove(item.id, deleteFile = true) }) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove")
                }
            }

            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.PROBING) {
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp))
                }
            }

            if (item.status == DownloadStatus.FAILED && !item.errorMessage.isNullOrBlank()) {
                Text(
                    text = item.errorMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryScreen(
    repository: DownloadRepository,
    items: List<DownloadItem>,
    onDeleteItems: (Set<String>, Boolean) -> Unit,
) {
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf<MediaCategory?>(null) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingDialogItems by remember { mutableStateOf<List<DownloadItem>>(emptyList()) }
    var deleteFromStorage by remember { mutableStateOf(false) }

    val filtered = remember(items, filter) {
        if (filter == null) items else items.filter { it.category == filter }
    }
    // Drop stale selections if items disappear
    LaunchedEffect(items) {
        val valid = items.map { it.id }.toSet()
        selectedIds = selectedIds.intersect(valid)
    }
    val selectionMode = selectedIds.isNotEmpty()

    Column(modifier = Modifier.fillMaxSize()) {
        if (selectionMode) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { selectedIds = emptySet() }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Cancel selection")
                    }
                    Text(
                        text = "${selectedIds.size} selected",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    val allVisibleSelected = filtered.isNotEmpty() && filtered.all { it.id in selectedIds }
                    TextButton(onClick = {
                        selectedIds = if (allVisibleSelected) emptySet() else filtered.map { it.id }.toSet()
                    }) {
                        Text(if (allVisibleSelected) "Clear" else "Select All")
                    }
                    IconButton(onClick = {
                        deleteFromStorage = false
                        pendingDialogItems = items.filter { it.id in selectedIds }
                    }) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete selected",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        } else {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    FilterChip(
                        selected = filter == null,
                        onClick = { filter = null },
                        label = { Text("All (${items.size})") },
                    )
                }
                items(MediaCategory.entries) { cat ->
                    FilterChip(
                        selected = filter == cat,
                        onClick = { filter = if (filter == cat) null else cat },
                        label = { Text(cat.name.lowercase().replaceFirstChar { it.uppercase() }) },
                    )
                }
                if (filtered.isNotEmpty()) {
                    item {
                        AssistChip(
                            onClick = { selectedIds = setOf(filtered.first().id) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Checklist,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = { Text("Select") },
                        )
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            EmptyState(
                icon = Icons.Rounded.FolderOpen,
                title = "No saved files yet",
                subtitle = "Completed downloads appear here and are exported to Downloads/Toothpick.",
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.id }) { item ->
                    val isSelected = item.id in selectedIds
                    val isUpdate = repository.isAppUpdate(item)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    if (selectionMode) {
                                        selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                                    } else if (isUpdate) {
                                        repository.retryInstallUpdate(item.id)
                                    } else {
                                        MediaStoreExporter.openFile(context, item.savePath, item.mimeType)
                                    }
                                },
                                onLongClick = {
                                    selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                                },
                            ),
                    ) {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = {
                                if (selectionMode) {
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { checked ->
                                            selectedIds = if (checked) selectedIds + item.id else selectedIds - item.id
                                        },
                                    )
                                } else {
                                    Icon(
                                        imageVector = categoryIcon(item.category),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            },
                            headlineContent = {
                                Text(
                                    text = item.filename,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = formatBytes(item.downloadedBytes.toLong()),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                )
                            },
                            trailingContent = if (selectionMode) {
                                null
                            } else {
                                {
                                    Row {
                                        if (!isUpdate) IconButton(onClick = {
                                            MediaStoreExporter.shareFile(context, item.savePath, item.mimeType)
                                        }) {
                                            Icon(Icons.Rounded.Share, contentDescription = "Share")
                                        }
                                        IconButton(onClick = {
                                            deleteFromStorage = false
                                            pendingDialogItems = listOf(item)
                                        }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete")
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (pendingDialogItems.isNotEmpty()) {
        val single = pendingDialogItems.singleOrNull()
        AlertDialog(
            onDismissRequest = { pendingDialogItems = emptyList() },
            title = {
                Text(
                    if (single != null) "Delete from Library?"
                    else "Delete ${pendingDialogItems.size} items?",
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = single?.filename ?: "${pendingDialogItems.size} selected items will be removed from Library.",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { deleteFromStorage = !deleteFromStorage },
                    ) {
                        Checkbox(
                            checked = deleteFromStorage,
                            onCheckedChange = { deleteFromStorage = it },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (single != null) "Also delete file from storage" else "Also delete files from storage",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val ids = pendingDialogItems.map { it.id }.toSet()
                    pendingDialogItems = emptyList()
                    selectedIds = selectedIds - ids
                    onDeleteItems(ids, deleteFromStorage)
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDialogItems = emptyList() }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun SettingsScreen(repository: DownloadRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ytState by repository.ytdlpState.collectAsState()
    val savedAccounts by repository.savedAccounts.collectAsState()
    val selectedByPlatform by repository.selectedAccountByPlatform.collectAsState()
    var channel by rememberSaveable(ytState.channel) { mutableStateOf(ytState.channel) }
    var activeLoginPlatform by remember { mutableStateOf<LoginPlatform?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var releaseInfo by remember { mutableStateOf<ReleaseInfo?>(null) }
    var showManualUpdateDialog by remember { mutableStateOf(false) }
    var updateMessage by remember { mutableStateOf<String?>(null) }

    val importCookieLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()?.let { content ->
                repository.importCookiesText("custom", content)
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Hybrid Engine (yt-dlp + FFmpeg)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = ytState.lastMessage
                            ?: if (ytState.initialized) "Ready (${ytState.version ?: "bundled"})" else "Preparing engine...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Auto-update on launch: ${if (ytState.channel == YtdlpChannel.STABLE) "Stable" else "Nightly"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = channel == YtdlpChannel.STABLE,
                            enabled = !ytState.busy,
                            onClick = { channel = YtdlpChannel.STABLE },
                            label = { Text("Stable") },
                        )
                        FilterChip(
                            selected = channel == YtdlpChannel.NIGHTLY,
                            enabled = !ytState.busy,
                            onClick = { channel = YtdlpChannel.NIGHTLY },
                            label = { Text("Nightly") },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!ytState.initialized) {
                            FilledTonalButton(
                                onClick = { repository.initializeYtdlp() },
                                enabled = !ytState.busy,
                                modifier = Modifier.height(48.dp),
                            ) { Text("Initialize") }
                        }
                        Button(
                            onClick = { repository.updateYtdlp(channel) },
                            enabled = !ytState.busy,
                            modifier = Modifier.height(48.dp),
                        ) {
                            if (ytState.busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("Update yt-dlp now")
                        }
                    }
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Accounts & Encrypted Cookies",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Sign in locally for private/age-gated media. Multiple accounts per platform are tried automatically in Auto mode or pinned manually. Stored with Android Keystore AES-256-GCM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SupportedLoginPlatforms.all.forEach { platform ->
                        val platAccounts = savedAccounts.filter { it.platformKey == platform.key }
                        val selectedAccId = selectedByPlatform[platform.key]
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (platAccounts.isEmpty()) {
                                        platform.label
                                    } else {
                                        "${platform.label} (${platAccounts.size})"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                TextButton(onClick = { activeLoginPlatform = platform }) {
                                    Icon(
                                        Icons.Rounded.Add,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add")
                                }
                            }
                            if (platAccounts.isNotEmpty()) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item(key = "${platform.key}_auto") {
                                        FilterChip(
                                            selected = selectedAccId == null,
                                            onClick = { repository.selectPlatformAccount(platform.key, null) },
                                            label = { Text("Auto", maxLines = 1, softWrap = false) },
                                        )
                                    }
                                    items(platAccounts, key = { it.id }) { acc ->
                                        FilterChip(
                                            selected = selectedAccId == acc.id,
                                            onClick = { repository.selectPlatformAccount(platform.key, acc.id) },
                                            label = { Text(acc.label, maxLines = 1, softWrap = false) },
                                            trailingIcon = {
                                                Icon(
                                                    Icons.Rounded.Close,
                                                    contentDescription = "Remove ${acc.label}",
                                                    modifier = Modifier
                                                        .size(16.dp)
                                                        .clickable { repository.deleteAccount(acc.id) },
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val customAccounts = savedAccounts.filter { it.platformKey == "custom" }
                    if (customAccounts.isNotEmpty()) {
                        val selectedCustomId = selectedByPlatform["custom"]
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Custom cookies.txt (${customAccounts.size})",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                item(key = "custom_auto") {
                                    FilterChip(
                                        selected = selectedCustomId == null,
                                        onClick = { repository.selectPlatformAccount("custom", null) },
                                        label = { Text("Auto", maxLines = 1, softWrap = false) },
                                    )
                                }
                                items(customAccounts, key = { it.id }) { acc ->
                                    FilterChip(
                                        selected = selectedCustomId == acc.id,
                                        onClick = { repository.selectPlatformAccount("custom", acc.id) },
                                        label = { Text(acc.label, maxLines = 1, softWrap = false) },
                                        trailingIcon = {
                                            Icon(
                                                Icons.Rounded.Close,
                                                contentDescription = "Remove ${acc.label}",
                                                modifier = Modifier
                                                    .size(16.dp)
                                                    .clickable { repository.deleteAccount(acc.id) },
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(
                            onClick = { importCookieLauncher.launch(arrayOf("text/plain", "*/*")) },
                            modifier = Modifier.height(48.dp),
                        ) { Text("Import cookies.txt") }
                        if (savedAccounts.isNotEmpty()) {
                            TextButton(
                                onClick = { repository.clearAllCookies() },
                                modifier = Modifier.height(48.dp),
                            ) { Text("Clear All") }
                        }
                    }
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "App Updates (GitHub Releases)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = updateMessage ?: "Installed version: v${AppUpdater.currentVersionName(context)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(
                            onClick = {
                                checkingUpdate = true
                                updateMessage = "Checking GitHub Releases..."
                                scope.launch {
                                    repository.checkAppUpdate()
                                        .onSuccess { rel ->
                                            releaseInfo = rel
                                            updateMessage = if (rel.isNewer) {
                                                "Update available: ${rel.tagName}"
                                            } else {
                                                "Up to date (${rel.tagName})"
                                            }
                                        }
                                        .onFailure { err ->
                                            updateMessage = "Check failed: ${err.message}"
                                        }
                                    checkingUpdate = false
                                }
                            },
                            enabled = !checkingUpdate,
                            modifier = Modifier.height(48.dp),
                        ) {
                            if (checkingUpdate) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("Check Updates")
                        }
                        val rel = releaseInfo
                        if (rel != null && rel.isNewer && !rel.apkUrl.isNullOrBlank()) {
                            Button(
                                onClick = { showManualUpdateDialog = true },
                                modifier = Modifier.height(48.dp),
                            ) { Text("Update ${rel.tagName}") }
                        }
                    }
                }
            }
        }

        item(key = "settings_info") {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    ListItem(
                        headlineContent = { Text("Rust Engine") },
                        supportingContent = { Text("8 adaptive segments · dynamic work-stealing · BitTorrent No-Seed") },
                    )
                    ListItem(
                        headlineContent = { Text("Public Export Folder") },
                        supportingContent = { Text("Downloads/Toothpick/{Video,Audio,Photo,Files}") },
                    )
                    ListItem(
                        headlineContent = { Text("Theme") },
                        supportingContent = { Text("Material 3 Expressive · Dynamic Color (System Light/Dark)") },
                    )
                }
            }
        }

        item(key = "settings_footer") {
            val uriHandler = LocalUriHandler.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Made with ❤️ by ",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "firlyfahriza",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = TextDecoration.Underline,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable {
                            runCatching { uriHandler.openUri("https://github.com/firlyfahrizaa") }
                        }
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                )
            }
        }
    }

    activeLoginPlatform?.let { platform ->
        WebViewLoginDialog(
            platform = platform,
            hasAuthCookies = { repository.cookieJar.hasAuthCookiesInWebView(platform) },
            onSaveCookies = { detectedUsername ->
                if (repository.saveWebViewCookies(platform, detectedUsername)) {
                    activeLoginPlatform = null
                }
            },
            onDismiss = { activeLoginPlatform = null },
        )
    }

    if (showManualUpdateDialog) {
        releaseInfo?.let { rel ->
            UpdatePromptDialog(
                currentVersion = AppUpdater.currentVersionName(context),
                release = rel,
                onUpdateNow = {
                    showManualUpdateDialog = false
                    repository.downloadAppUpdate(rel)
                },
                onLater = { showManualUpdateDialog = false },
                onDontShowToday = {
                    repository.dismissUpdateForToday()
                    showManualUpdateDialog = false
                },
            )
        }
    }
}

@Composable
private fun EmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun categoryIcon(category: MediaCategory): ImageVector = when (category) {
    MediaCategory.VIDEO -> Icons.Rounded.VideoLibrary
    MediaCategory.AUDIO -> Icons.Rounded.Audiotrack
    MediaCategory.PHOTO -> Icons.Rounded.Image
    MediaCategory.FILE -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

private fun platformDisplayName(platform: Platform): String = when (platform) {
    Platform.TIK_TOK -> "TikTok"
    Platform.YOU_TUBE -> "YouTube"
    Platform.REDDIT -> "Reddit"
    Platform.TWITTER_X -> "X / Twitter"
    Platform.INSTAGRAM -> "Instagram"
    Platform.THREADS -> "Threads"
    Platform.FACEBOOK -> "Facebook"
    Platform.BIT_TORRENT -> "BitTorrent"
    Platform.DIRECT -> "Direct File"
    Platform.GENERIC_WEB -> "Web"
}

private fun contentSummaryLabel(items: List<MediaAsset>): String {
    val videos = items.count { it.category == MediaCategory.VIDEO }
    val photos = items.count { it.category == MediaCategory.PHOTO }
    val audios = items.count { it.category == MediaCategory.AUDIO }
    val isCarousel = isCarouselItems(items)
    val parts = mutableListOf<String>()
    if (videos > 0) {
        parts.add(if (videos > 1 && isCarousel) "$videos Videos" else "Video")
    }
    if (photos > 0) {
        parts.add(if (photos > 1) "$photos Photos" else "Photo")
    }
    if (audios > 0) {
        parts.add(if (audios > 1) "$audios Audio" else "Audio")
    }
    if (parts.isEmpty()) return "File"
    return when {
        isCarousel && (videos > 0 && photos > 0) -> "Carousel · ${parts.joinToString(", ")}"
        isCarousel && videos > 1 -> "Carousel · ${parts.joinToString(" + ")}"
        photos > 0 && audios > 0 -> "Photo Slideshow ($photos) + Audio"
        photos > 1 -> "Photos ($photos)"
        else -> parts.joinToString(" + ")
    }
}

private fun formatDuration(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
