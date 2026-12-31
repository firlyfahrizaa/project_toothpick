package com.toothpick.downloader.data

import android.content.Context
import com.toothpick.downloader.auth.CookieJarManager
import com.toothpick.downloader.auth.LoginPlatform
import com.toothpick.downloader.auth.StoredAccount
import com.toothpick.downloader.hybrid.INTERNAL_HEADER_LIVE_CLIP
import com.toothpick.downloader.hybrid.YtdlpChannel
import com.toothpick.downloader.hybrid.YtdlpDownloadRequest
import com.toothpick.downloader.hybrid.videoSelector
import com.toothpick.downloader.hybrid.mutedFormatSelector
import com.toothpick.downloader.hybrid.YtdlpEngine
import com.toothpick.downloader.hybrid.YtdlpFormatOption
import com.toothpick.downloader.hybrid.YtdlpMediaInfo
import com.toothpick.downloader.hybrid.YtdlpPluginState
import com.toothpick.downloader.hybrid.YtdlpPreviewStream
import com.toothpick.downloader.hybrid.assetPreviewAudioUrl
import com.toothpick.downloader.hybrid.assetPreviewUrl
import com.toothpick.downloader.hybrid.assetYtdlpSlideTarget
import com.toothpick.downloader.hybrid.isCarouselItems
import com.toothpick.downloader.hybrid.isInternalAssetHeader
import com.toothpick.downloader.hybrid.nativePreviewAudioTracks
import com.toothpick.downloader.service.DownloadForegroundService
import com.toothpick.downloader.storage.MediaStoreExporter
import com.toothpick.downloader.ui.SniffedDownloadSelection
import com.toothpick.downloader.ui.SniffedResource
import com.toothpick.downloader.ui.SniffedTrackKind
import com.toothpick.downloader.ui.SnifferDownloadMode
import com.toothpick.downloader.update.ApkInstallOutcome
import com.toothpick.downloader.update.ApkSignatureMismatch
import com.toothpick.downloader.update.AppUpdater
import com.toothpick.downloader.update.ReleaseInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.toothpick_core.DownloadItem
import uniffi.toothpick_core.DownloadStatus
import uniffi.toothpick_core.EngineConfig
import uniffi.toothpick_core.ExtractedMedia
import uniffi.toothpick_core.HttpHeader
import uniffi.toothpick_core.MediaAsset
import uniffi.toothpick_core.MediaCategory
import uniffi.toothpick_core.Platform
import uniffi.toothpick_core.ProbeResult
import uniffi.toothpick_core.ProgressEvent
import uniffi.toothpick_core.ProgressListener
import uniffi.toothpick_core.ToothpickEngine
import uniffi.toothpick_core.TorrentInspection
import java.io.File
import java.util.UUID

sealed interface HybridInspection {
    data class Native(val media: ExtractedMedia) : HybridInspection
    data class Ytdlp(val info: YtdlpMediaInfo) : HybridInspection
    data class Torrent(val info: TorrentInspection) : HybridInspection
}

data class GrabUiState(
    val urlInput: String = "",
    val inspecting: Boolean = false,
    val inspection: HybridInspection? = null,
    val extractError: String? = null,
    val selectedIds: Set<String> = emptySet(),
    val nativeFilter: MediaCategory? = null,
    val ytdlpAudioMode: Boolean = false,
    val selectedYtdlpOption: YtdlpFormatOption? = null,
    val includeSubtitles: Boolean = false,
    val allowPlaylist: Boolean = false,
    val livePhotoMode: Boolean = false,
    val livePhotoDurationSec: Int = 15,
    val livePhotoLoop: Boolean = false,
    val videoWithAudio: Boolean = true,
    val extractAudioFromVideo: Boolean = false,
    val activeAccountId: String? = null,
)

data class PendingDelete(
    val ids: Set<String>,
    val deleteFile: Boolean,
)

class DownloadRepository(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stagingDir = File(appContext.filesDir, "downloads").apply { mkdirs() }
    private val updateDir = File(stagingDir, "updates").apply { mkdirs() }
    private val ytdlpDir = File(appContext.filesDir, "downloads/ytdlp").apply { mkdirs() }
    private val torrentDir = File(appContext.filesDir, "downloads/torrents").apply { mkdirs() }
    private val dbFile = File(appContext.filesDir, "toothpick_queue.db")

    private val engine: ToothpickEngine = ToothpickEngine(
        EngineConfig(
            dbPath = dbFile.absolutePath,
            maxConcurrentDownloads = 3u,
            segmentsPerDownload = 8u,
        ),
    )

    val ytdlpEngine = YtdlpEngine(appContext, scope)
    val ytdlpState: StateFlow<YtdlpPluginState> = ytdlpEngine.state
    val cookieJar = CookieJarManager(appContext)
    val savedCookiePlatforms: StateFlow<Set<String>> = cookieJar.savedPlatforms
    val savedAccounts: StateFlow<List<StoredAccount>> = cookieJar.accounts
    val selectedAccountByPlatform: StateFlow<Map<String, String?>> = cookieJar.selectedAccountByPlatform

    private val hybridJobs = ConcurrentHashMap<String, Job>()
    // Serialize each native export with removal, without blocking unrelated downloads or the UI.
    private val fileLocks = Array(32) { Mutex() }
    private fun fileLock(id: String) = fileLocks[id.hashCode() and 31]
    private val refreshLock = Mutex()

    private val _rustDownloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    private val _ytdlpDownloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    private val _pendingDelete = MutableStateFlow<PendingDelete?>(null)

    val downloads: StateFlow<List<DownloadItem>> = combine(
        _ytdlpDownloads,
        _rustDownloads,
        _pendingDelete,
    ) { yt, rust, pending ->
        val hidden = pending?.ids.orEmpty()
        (yt + rust)
            .filterNot { it.id in hidden }
            .sortedByDescending { it.createdAtMs }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _updateSignatureMismatch = MutableStateFlow<ApkSignatureMismatch?>(null)
    val updateSignatureMismatch: StateFlow<ApkSignatureMismatch?> = _updateSignatureMismatch

    fun dismissUpdateSignatureMismatch() {
        _updateSignatureMismatch.value = null
    }

    private val _grabState = MutableStateFlow(GrabUiState())
    val grabState: StateFlow<GrabUiState> = _grabState
    private var inspectionJob: Job? = null

    private fun invalidateInspection(platformKey: String? = null) {
        val url = _grabState.value.urlInput
        if (platformKey != null && cookieJar.platformKeyForUrl(url) != platformKey) return
        inspectionJob?.cancel()
        _grabState.value = GrabUiState(urlInput = url)
    }

    fun updateGrabUrl(url: String) {
        if (_grabState.value.urlInput == url) return
        inspectionJob?.cancel()
        _grabState.value = GrabUiState(urlInput = url)
    }

    fun clearGrab() {
        inspectionJob?.cancel()
        _grabState.value = GrabUiState()
    }

    fun checkGrabLink(urlOverride: String? = null) {
        val target = (urlOverride ?: _grabState.value.urlInput).trim()
        if (target.isBlank()) return
        inspectionJob?.cancel()
        _grabState.update {
            it.copy(
                urlInput = target,
                inspecting = true,
                extractError = null,
                inspection = null,
                activeAccountId = null,
            )
        }
        inspectionJob = scope.launch {
            inspectHybridWithAccount(target)
                .onSuccess { (res, winningAccountId) ->
                    _grabState.update { cur ->
                        if (!isActive || cur.urlInput != target) return@update cur
                        when (res) {
                            is HybridInspection.Native -> {
                                val items = res.media.items
                                val hasVideo = items.any { it.category == MediaCategory.VIDEO }
                                val hasPhotos = items.any { it.category == MediaCategory.PHOTO }
                                val hasAudio = items.any { it.category == MediaCategory.AUDIO }
                                val isCarousel = isCarouselItems(items)
                                val categoryCount = listOf(hasVideo, hasPhotos, hasAudio).count { it }
                                val filter = when {
                                    isCarousel && categoryCount > 1 -> null
                                    hasPhotos && !hasVideo -> MediaCategory.PHOTO
                                    hasVideo -> MediaCategory.VIDEO
                                    hasAudio -> MediaCategory.AUDIO
                                    else -> null
                                }
                                val initial = if (filter != null) items.filter { it.category == filter } else items
                                val selected = when {
                                    isCarousel -> {
                                        val visualSlides = initial.filter { it.category != MediaCategory.AUDIO }
                                        (if (visualSlides.isNotEmpty()) visualSlides else initial).map { it.id }.toSet()
                                    }
                                    filter == MediaCategory.PHOTO -> initial.map { it.id }.toSet()
                                    else -> pickHighestQualityAsset(initial)?.id?.let { setOf(it) }.orEmpty()
                                }
                                val photoCount = items.count { it.category == MediaCategory.PHOTO }
                                cur.copy(
                                    inspecting = false,
                                    inspection = res,
                                    nativeFilter = filter,
                                    selectedIds = selected,
                                    livePhotoMode = false,
                                    livePhotoDurationSec = if (photoCount > 1) (photoCount * 3).coerceIn(5, 30) else 15,
                                    livePhotoLoop = false,
                                    videoWithAudio = true,
                                    extractAudioFromVideo = false,
                                    activeAccountId = winningAccountId,
                                )
                            }
                            is HybridInspection.Ytdlp -> {
                                val firstVid = res.info.options.firstOrNull { !it.isAudioOnly }
                                    ?: res.info.options.firstOrNull()
                                cur.copy(
                                    inspecting = false,
                                    inspection = res,
                                    ytdlpAudioMode = false,
                                    selectedYtdlpOption = firstVid,
                                    includeSubtitles = false,
                                    allowPlaylist = false,
                                    videoWithAudio = true,
                                    extractAudioFromVideo = false,
                                    activeAccountId = winningAccountId,
                                )
                            }
                            is HybridInspection.Torrent -> {
                                cur.copy(
                                    inspecting = false,
                                    inspection = res,
                                    selectedIds = res.info.files.map { it.index.toString() }.toSet(),
                                    activeAccountId = null,
                                )
                            }
                        }
                    }
                }
                .onFailure { err ->
                    _grabState.update {
                        if (!isActive || it.urlInput != target) return@update it
                        it.copy(inspecting = false, extractError = err.message ?: "Check failed")
                    }
                }
        }
    }

    fun selectGrabNativeFilter(category: MediaCategory?, selectedIds: Set<String>? = null) {
        _grabState.update { cur ->
            cur.copy(
                nativeFilter = category,
                selectedIds = selectedIds ?: cur.selectedIds,
                livePhotoMode = false,
                extractAudioFromVideo = if (category == MediaCategory.PHOTO || category == MediaCategory.AUDIO) false else cur.extractAudioFromVideo,
            )
        }
    }

    fun setGrabLivePhotoMode(enabled: Boolean, photoIds: Set<String>? = null) {
        _grabState.update { cur ->
            cur.copy(
                livePhotoMode = enabled,
                nativeFilter = if (enabled) MediaCategory.PHOTO else cur.nativeFilter,
                selectedIds = if (enabled && photoIds != null && cur.selectedIds.none { it in photoIds }) {
                    photoIds
                } else {
                    cur.selectedIds
                },
            )
        }
    }

    fun setGrabLivePhotoDuration(seconds: Int) {
        _grabState.update { it.copy(livePhotoDurationSec = seconds.coerceIn(3, 60)) }
    }

    fun setGrabLivePhotoLoop(loop: Boolean) {
        _grabState.update { it.copy(livePhotoLoop = loop) }
    }

    fun setGrabVideoWithAudio(withAudio: Boolean) {
        _grabState.update { it.copy(videoWithAudio = withAudio, extractAudioFromVideo = false) }
    }

    fun setGrabVideoAudioMode(withAudio: Boolean, extractAudioOnly: Boolean) {
        _grabState.update { it.copy(videoWithAudio = withAudio, extractAudioFromVideo = extractAudioOnly) }
    }

    fun toggleGrabSelection(id: String) {
        _grabState.update { cur ->
            val next = if (id in cur.selectedIds) cur.selectedIds - id else cur.selectedIds + id
            cur.copy(selectedIds = next)
        }
    }

    fun setGrabSelection(ids: Set<String>) {
        _grabState.update { it.copy(selectedIds = ids) }
    }

    fun setGrabYtdlpMode(audioMode: Boolean, defaultOption: YtdlpFormatOption?) {
        _grabState.update { it.copy(ytdlpAudioMode = audioMode, selectedYtdlpOption = defaultOption) }
    }

    fun selectGrabYtdlpOption(option: YtdlpFormatOption) {
        _grabState.update { it.copy(selectedYtdlpOption = option) }
    }

    fun setGrabSubtitles(enabled: Boolean) {
        _grabState.update { it.copy(includeSubtitles = enabled) }
    }

    fun setGrabPlaylist(enabled: Boolean) {
        _grabState.update { it.copy(allowPlaylist = enabled) }
    }

    init {
        scope.launch {
            val history = HybridHistory(ytdlpDir)
            val restored = runCatching { history.load() }.getOrElse {
                _messages.tryEmit("Could not read media history")
                return@launch
            }
            _ytdlpDownloads.update { current -> (current + restored).distinctBy { it.id } }
            _ytdlpDownloads.distinctUntilChangedBy { items -> items.map { it.id to it.status } }
                .collect { items ->
                    runCatching { history.save(items) }
                        .onFailure { _messages.tryEmit("Could not save media history") }
                }
        }
        engine.setListener(object : ProgressListener {
            override fun onEvent(event: ProgressEvent) {
                handleEvent(event)
            }
        })
        refreshList()
    }

    private fun handleEvent(event: ProgressEvent) {
        val currentList = _rustDownloads.value
        val existing = currentList.find { it.id == event.id }
        if (existing == null ||
            event.status == DownloadStatus.COMPLETED ||
            (event.status == DownloadStatus.DOWNLOADING && existing.filename == "pending_download")
        ) {
            refreshList()
        } else {
            _rustDownloads.update { list ->
                list.map { item ->
                    if (item.id == event.id) {
                        item.copy(
                            status = event.status,
                            downloadedBytes = event.downloadedBytes,
                            totalBytes = event.totalBytes ?: item.totalBytes,
                            speedBps = event.speedBps,
                            activeSegments = event.activeSegments,
                            errorMessage = event.errorMessage,
                        )
                    } else {
                        item
                    }
                }
            }
        }

        if (event.status == DownloadStatus.COMPLETED) {
            scope.launch {
                fileLock(event.id).withLock {
                    val completed = runCatching { engine.getDownload(event.id) }.getOrNull() ?: return@withLock
                    if (completed.status != DownloadStatus.COMPLETED) return@withLock
                    val file = File(completed.savePath)
                    // The private directory also identifies resumed updates after a process restart.
                    if (AppUpdater.isStagedUpdate(updateDir, event.id, file)) {
                        installStagedUpdate(completed)
                    } else {
                        val uri = MediaStoreExporter.exportToPublicDownloads(
                            appContext, event.id, file, completed.filename, completed.mimeType, completed.category,
                        )
                        _messages.tryEmit(
                            if (uri != null) "Saved ${completed.filename} to Downloads/Toothpick"
                            else "Saved in Library only. Could not export ${completed.filename} to Downloads.",
                        )
                    }
                }
            }
        } else if (event.status == DownloadStatus.FAILED && event.errorMessage != null) {
            _messages.tryEmit("Download failed: ${event.errorMessage}")
        }
    }

    fun isAppUpdate(item: DownloadItem): Boolean =
        AppUpdater.isStagedUpdate(updateDir, item.id, File(item.savePath))

    fun retryInstallUpdate(id: String) {
        scope.launch {
            fileLock(id).withLock {
                val item = runCatching { engine.getDownload(id) }.getOrNull() ?: return@withLock
                if (item.status == DownloadStatus.COMPLETED && isAppUpdate(item)) {
                    installStagedUpdate(item)
                }
            }
        }
    }

    private fun installStagedUpdate(completed: DownloadItem) {
        val file = File(completed.savePath)
        when (val outcome = AppUpdater.installApkWithCheck(appContext, file)) {
            ApkInstallOutcome.LAUNCHED -> _messages.tryEmit("Opening installer for ${completed.filename}")
            ApkInstallOutcome.FAILED -> _messages.tryEmit("Verified update, but could not open the installer.")
            ApkInstallOutcome.SIGNATURE_MISMATCH, ApkInstallOutcome.REJECTED -> {
                if (outcome == ApkInstallOutcome.SIGNATURE_MISMATCH) {
                    _updateSignatureMismatch.value = ApkSignatureMismatch(completed.filename)
                }
                // A rejected update must not be openable later from Library.
                runCatching { engine.remove(completed.id, true) }.onFailure { file.delete() }
                refreshList()
                _messages.tryEmit("Update blocked: could not verify a newer Toothpick APK.")
            }
        }
    }

    fun refreshList() {
        scope.launch {
            refreshLock.withLock {
                runCatching { engine.listDownloads() }
                    .onSuccess { _rustDownloads.value = it }
            }
        }
    }

    suspend fun probe(url: String): Result<ProbeResult> = withContext(Dispatchers.IO) {
        runCatching { engine.probe(url.trim()) }
    }

    private fun extractNative(url: String, accountId: String?, allowMirrors: Boolean): ExtractedMedia {
        val media = if (allowMirrors && accountId == null) {
            engine.extract(url)
        } else {
            val cookie = accountId?.let { cookieJar.getCookieHeaderForAccount(it, url) }
            val headers = cookie?.let { listOf(HttpHeader("Cookie", it)) }.orEmpty()
            engine.extractWithHeaders(url, headers)
        }
        // A carousel can preview several CDN hosts with the same headers. Never share page credentials.
        return media.copy(items = media.items.map { asset ->
            asset.copy(headers = asset.headers.filterNot {
                it.name.equals("Cookie", true) || it.name.equals("Authorization", true)
            })
        })
    }

    suspend fun extract(url: String): Result<ExtractedMedia> = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        val account = cookieJar.candidateAccountsForUrl(trimmed).firstOrNull()
        runCatching { extractNative(trimmed, account?.id, allowMirrors = account == null) }
    }

    internal suspend fun inspectHybridWithAccount(url: String): Result<Pair<HybridInspection, String?>> =
        withContext(Dispatchers.IO) {
            val trimmed = url.trim()
            if (isTorrentInput(trimmed)) {
                return@withContext runCatching {
                    HybridInspection.Torrent(engine.inspectTorrent(trimmed, torrentDir.absolutePath)) to null
                }
            }
            val lowerUrl = trimmed.lowercase()
            val isYouTubePost = ("youtube.com/post/" in lowerUrl) ||
                ("youtube.com/" in lowerUrl && "/community" in lowerUrl && "lb=" in lowerUrl)

            val platformKey = cookieJar.platformKeyForUrl(trimmed)
            val candidates = cookieJar.candidateAccountsForUrl(trimmed)
            val attempts: List<String?> = when {
                candidates.isEmpty() -> listOf(null)
                platformKey != null && cookieJar.isAutoModeForPlatform(platformKey) ->
                    candidates.map { it.id } + null
                else -> candidates.map { it.id }
            }

            var lastError: Throwable? = null
            for (accountId in attempts) {
                ensureActive()
                val nativeAttempt = runCatching {
                    extractNative(trimmed, accountId, allowMirrors = candidates.isEmpty())
                }
                ensureActive()
                val nativeRes = nativeAttempt.getOrNull()
                if (nativeRes != null && nativeRes.items.isNotEmpty() && !nativeRes.requiresYtdlpFallback) {
                    // Fast-path: native Rust YouTube InnerTube (~250ms) -> present full Video MP4 + 3 MP3 UI.
                    // YouTube Community Posts with photos stay on HybridInspection.Native for preview + photo download.
                    if (nativeRes.platform == Platform.YOU_TUBE && nativeRes.items.any { it.category == MediaCategory.VIDEO }) {
                        return@withContext Result.success(
                            HybridInspection.Ytdlp(mapNativeYouTubeToYtdlpInfo(nativeRes)) to accountId,
                        )
                    }
                    return@withContext Result.success(HybridInspection.Native(nativeRes) to accountId)
                }
                // Never send YouTube Community Posts to yt-dlp (triggers ERROR: [youtube:tab] post:)
                if (isYouTubePost) {
                    lastError = nativeAttempt.exceptionOrNull()
                        ?: IllegalStateException("YouTube post contains no downloadable media")
                    continue
                }
                // Fallback to yt-dlp for playlists, authenticated private posts (via cookies), & 1000+ sites
                val ytRes = cookieJar.withTemporaryCookies(accountId) { file ->
                    ytdlpEngine.inspect(trimmed, file)
                }
                val info = ytRes.getOrNull()
                if (info?.nativeMedia != null && info.nativeMedia.items.isNotEmpty()) {
                    return@withContext Result.success(HybridInspection.Native(info.nativeMedia) to accountId)
                }
                if (info != null && info.options.isNotEmpty()) {
                    return@withContext Result.success(HybridInspection.Ytdlp(info) to accountId)
                }
                lastError = ytRes.exceptionOrNull() ?: nativeAttempt.exceptionOrNull() ?: lastError
            }
            Result.failure(lastError ?: IllegalStateException("No downloadable media found"))
        }

    // Re-extract only the requested post with its original account. Never cycle accounts on playback errors.
    internal suspend fun refreshVideoPreview(url: String, accountId: String?): YtdlpMediaInfo? =
        withContext(Dispatchers.IO) {
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return@withContext null
            cookieJar.withTemporaryCookies(accountId) { file ->
                ytdlpEngine.inspect(url, file, refreshPreview = true)
            }.getOrNull()?.takeUnless { it.isPlaylist }
        }

    private fun mapNativeYouTubeToYtdlpInfo(media: ExtractedMedia): YtdlpMediaInfo {
        val dur = media.items.firstOrNull()?.width?.toLong() ?: 0L
        val bestSize = media.items.firstOrNull()?.sizeBytes?.toLong()?.takeIf { it > 0L }
        val options = mutableListOf(
            YtdlpFormatOption(
                id = "yt_best",
                label = "Best Video + Audio (MP4)",
                formatSelector = "bv*+ba/b",
                category = MediaCategory.VIDEO,
                estimatedSizeBytes = bestSize,
            ),
        )
        val highFpsHeights = media.items
            .filter { it.id.contains("p_") }
            .mapNotNull { it.height?.toInt() }
            .toSet()
        media.items.forEach { asset ->
            val h = asset.height?.toInt()?.takeIf { it > 0 } ?: return@forEach
            val fpsTier = asset.id.substringAfter("p_", "").toIntOrNull() ?: 0
            val selector = videoSelector(h, fpsTier, h in highFpsHeights)
            options.add(
                YtdlpFormatOption(
                    id = asset.id,
                    label = asset.qualityLabel,
                    formatSelector = selector,
                    category = MediaCategory.VIDEO,
                    estimatedSizeBytes = asset.sizeBytes?.toLong()?.takeIf { it > 0L },
                ),
            )
        }
        options.add(
            YtdlpFormatOption(
                id = "yt_mp3_320",
                label = "MP3 · High (320 kbps)",
                formatSelector = "ba/b",
                category = MediaCategory.AUDIO,
                audioFormat = "mp3",
                audioBitrate = "320K",
                isAudioOnly = true,
                estimatedSizeBytes = if (dur > 0L) (320_000L * dur) / 8L else null,
            ),
        )
        options.add(
            YtdlpFormatOption(
                id = "yt_mp3_192",
                label = "MP3 · Standard (192 kbps)",
                formatSelector = "ba/b",
                category = MediaCategory.AUDIO,
                audioFormat = "mp3",
                audioBitrate = "192K",
                isAudioOnly = true,
                estimatedSizeBytes = if (dur > 0L) (192_000L * dur) / 8L else null,
            ),
        )
        options.add(
            YtdlpFormatOption(
                id = "yt_mp3_128",
                label = "MP3 · Compact (128 kbps)",
                formatSelector = "ba/b",
                category = MediaCategory.AUDIO,
                audioFormat = "mp3",
                audioBitrate = "128K",
                isAudioOnly = true,
                estimatedSizeBytes = if (dur > 0L) (128_000L * dur) / 8L else null,
            ),
        )
        val previewStreams = media.items.mapNotNull { asset ->
            val purl = assetPreviewUrl(asset) ?: return@mapNotNull null
            val h = asset.height?.toInt() ?: 0
            val fpsTier = asset.id.substringAfter("p_", "").toIntOrNull() ?: 0
            val shortLabel = asset.qualityLabel
                .removeSuffix(" (MP4)")
                .replace(" Full HD", " HD")
            YtdlpPreviewStream(
                label = shortLabel,
                videoUrl = purl,
                audioUrl = assetPreviewAudioUrl(asset),
                height = h,
                fps = fpsTier,
                headers = asset.headers.filter { it.name.equals("User-Agent", true) },
                audioHeaders = asset.headers.filter { it.name.equals("User-Agent", true) },
            )
        }
        val defaultPreview = previewStreams.firstOrNull { it.height in 480..1080 }
            ?: previewStreams.firstOrNull()
        return YtdlpMediaInfo(
            sourceUrl = media.sourceUrl,
            platformLabel = "YouTube",
            title = media.title,
            uploader = media.author,
            durationSec = dur.takeIf { it > 0L },
            isPlaylist = false,
            playlistCount = 0,
            hasSubtitles = true,
            options = options,
            playerClientArg = "youtube:player_client=android_vr",
            thumbnailUrl = media.thumbnailUrl,
            previewVideoUrl = defaultPreview?.videoUrl,
            previewAudioUrl = defaultPreview?.audioUrl,
            previewQualities = previewStreams,
            previewAudioTracks = nativePreviewAudioTracks(media.items.firstOrNull()?.headers.orEmpty()),
        )
    }

    private fun isTorrentInput(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("magnet:?") || lower.endsWith(".torrent")
    }

    fun enqueueTorrent(
        source: String,
        onlyFiles: List<UInt> = emptyList(),
        displayName: String? = null,
    ) {
        scope.launch {
            runCatching {
                engine.enqueueTorrent(
                    source = source.trim(),
                    saveDir = torrentDir.absolutePath,
                    onlyFiles = onlyFiles,
                    displayName = displayName,
                )
            }.onSuccess {
                refreshList()
                DownloadForegroundService.start(appContext)
                _messages.tryEmit("BitTorrent started (No-Seed mode)")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Could not start torrent")
            }
        }
    }

    fun enqueueSniffed(res: SniffedResource) {
        val defaultMode = when (res.trackKind) {
            SniffedTrackKind.AUDIO_ONLY -> SnifferDownloadMode.AUDIO_ONLY
            SniffedTrackKind.VIDEO_ONLY -> SnifferDownloadMode.VIDEO_ONLY
            else -> SnifferDownloadMode.VIDEO_WITH_AUDIO
        }
        enqueueSniffedSelection(SniffedDownloadSelection(primary = res, mode = defaultMode))
    }

    fun enqueueSniffedSelection(selection: SniffedDownloadSelection) {
        val res = selection.primary
        val baseTitle = res.suggestedFilename
            ?.substringBeforeLast('.')
            ?.takeIf { it.isNotBlank() }
            ?: "Sniffed Media"

        if (res.trackKind == SniffedTrackKind.FILE) {
            enqueue(res.url, res.suggestedFilename, res.toHeaders())
            return
        }

        if (res.isStreamPlaylist) {
            val h = selection.maxHeight
            val opt = when (selection.mode) {
                SnifferDownloadMode.AUDIO_ONLY -> {
                    val br = selection.audioBitrateKbps ?: 192
                    YtdlpFormatOption(
                        id = "sniff_audio_$br",
                        label = selection.qualityLabel ?: "MP3 ($br kbps)",
                        formatSelector = "bestaudio/best",
                        category = MediaCategory.AUDIO,
                        audioFormat = "mp3",
                        audioBitrate = "${br}K",
                        isAudioOnly = true,
                    )
                }
                SnifferDownloadMode.VIDEO_ONLY -> {
                    val selector = videoSelector(h)
                    YtdlpFormatOption(
                        id = "sniff_vo_${h ?: "best"}",
                        label = selection.qualityLabel ?: res.label,
                        formatSelector = selector,
                        category = MediaCategory.VIDEO,
                    )
                }
                SnifferDownloadMode.VIDEO_WITH_AUDIO -> {
                    val selector = videoSelector(h)
                    YtdlpFormatOption(
                        id = "sniff_va_${h ?: "best"}",
                        label = selection.qualityLabel ?: res.label,
                        formatSelector = selector,
                        category = MediaCategory.VIDEO,
                    )
                }
            }
            val info = YtdlpMediaInfo(
                sourceUrl = res.url,
                platformLabel = "Web Stream",
                title = baseTitle,
                uploader = null,
                durationSec = null,
                isPlaylist = false,
                playlistCount = 0,
                hasSubtitles = false,
                options = listOf(opt),
                previewHeaders = res.toHeaders(),
            )
            enqueueYtdlp(
                info = info,
                option = opt,
                includeAudio = selection.mode != SnifferDownloadMode.VIDEO_ONLY,
                accountId = cookieJar.candidateAccountsForUrl(res.url).firstOrNull()?.id,
            )
            return
        }

        when (selection.mode) {
            SnifferDownloadMode.VIDEO_WITH_AUDIO -> {
                val pairedAudio = selection.pairedAudio
                if (pairedAudio != null) {
                    val heightSuffix = selection.maxHeight?.let { "_${it}p" }.orEmpty()
                    val targetName = "${baseTitle}${heightSuffix}.mp4"
                    enqueueMergedSniffedVideoAudio(
                        video = res,
                        audio = pairedAudio,
                        displayFilename = targetName,
                    )
                } else {
                    enqueue(res.url, res.suggestedFilename, res.toHeaders())
                }
            }
            SnifferDownloadMode.VIDEO_ONLY -> {
                enqueueMutedSniffedVideo(res, baseTitle)
            }
            SnifferDownloadMode.AUDIO_ONLY -> {
                val audioSrc = selection.pairedAudio ?: res
                val fmt = selection.audioFormat
                if ((fmt == null || fmt == "original") && audioSrc.trackKind == SniffedTrackKind.AUDIO_ONLY) {
                    enqueue(audioSrc.url, audioSrc.suggestedFilename, audioSrc.toHeaders())
                } else {
                    enqueueSniffedAudioConvert(
                        source = audioSrc,
                        baseTitle = baseTitle,
                        bitrateKbps = selection.audioBitrateKbps ?: 192,
                    )
                }
            }
        }
    }

    private fun enqueueMergedSniffedVideoAudio(
        video: SniffedResource,
        audio: SniffedResource,
        displayFilename: String,
    ) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val initialItem = DownloadItem(
            id = jobId,
            url = video.url,
            filename = displayFilename,
            mimeType = "video/mp4",
            category = MediaCategory.VIDEO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 2u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        _messages.tryEmit("Merging video + audio: $displayFilename")
        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.mergeSniffedVideoAudio(
                jobId = jobId,
                filename = displayFilename,
                videoUrl = video.url,
                videoHeaders = video.toHeaders(),
                audioUrl = audio.url,
                audioHeaders = audio.toHeaders(),
                outputDir = outputDir,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    private fun enqueueMutedSniffedVideo(video: SniffedResource, baseTitle: String) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val displayName = "${baseTitle}_muted.mp4"
        val initialItem = DownloadItem(
            id = jobId,
            url = video.url,
            filename = displayName,
            mimeType = "video/mp4",
            category = MediaCategory.VIDEO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 1u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        _messages.tryEmit("Downloading Video Only (Muted): $displayName")
        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.downloadVideoMuted(
                jobId = jobId,
                filename = "${baseTitle}.mp4",
                url = video.url,
                headers = video.toHeaders(),
                outputDir = outputDir,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    private fun enqueueSniffedAudioConvert(
        source: SniffedResource,
        baseTitle: String,
        bitrateKbps: Int,
    ) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val displayName = "${baseTitle}_${bitrateKbps}k.mp3"
        val initialItem = DownloadItem(
            id = jobId,
            url = source.url,
            filename = displayName,
            mimeType = "audio/mpeg",
            category = MediaCategory.AUDIO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 1u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        _messages.tryEmit("Extracting Sound Only ($bitrateKbps kbps): $displayName")
        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.downloadAudioFromVideo(
                jobId = jobId,
                filename = "${baseTitle}_${bitrateKbps}k.mp4",
                url = source.url,
                headers = source.toHeaders(),
                outputDir = outputDir,
                bitrateKbps = bitrateKbps,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    fun saveWebViewCookies(platform: LoginPlatform, detectedUsername: String? = null): Boolean {
        val saved = cookieJar.saveFromWebView(platform, detectedUsername)
        _messages.tryEmit(
            if (saved != null) "Saved ${saved.label}" else "No cookies found — sign in first",
        )
        return saved != null
    }

    fun importCookiesText(platformKey: String, content: String, label: String? = null): Boolean {
        val saved = cookieJar.importNetscapeContent(platformKey, content, label)
        _messages.tryEmit(if (saved != null) "Imported cookies.txt (${saved.label})" else "Empty cookies file")
        return saved != null
    }

    fun selectPlatformAccount(platformKey: String, accountId: String?) {
        if (selectedAccountByPlatform.value[platformKey] == accountId) return
        invalidateInspection(platformKey)
        cookieJar.selectAccount(platformKey, accountId)
    }

    fun deleteAccount(accountId: String) {
        savedAccounts.value.find { it.id == accountId }?.let { invalidateInspection(it.platformKey) }
        cookieJar.deleteAccount(accountId)
        _messages.tryEmit("Removed saved account")
    }

    fun clearCookies(platformKey: String) {
        invalidateInspection(platformKey)
        cookieJar.clearPlatform(platformKey)
        _messages.tryEmit("Cleared $platformKey session")
    }

    fun clearAllCookies() {
        invalidateInspection()
        cookieJar.clearAll()
        _messages.tryEmit("Cleared all saved sessions & WebView cookies")
    }

    suspend fun checkAppUpdate(): Result<ReleaseInfo> = AppUpdater.checkLatestRelease(appContext)

    suspend fun checkAutoUpdateIfAllowed(): ReleaseInfo? {
        val today = AppUpdater.todayDateKey()
        if (AppUpdater.isDismissedToday(appContext, today)) return null
        val rel = AppUpdater.checkLatestRelease(appContext).getOrNull() ?: return null
        return rel.takeIf { AppUpdater.shouldShowAutoUpdatePrompt(null, today, it) }
    }

    fun dismissUpdateForToday() {
        AppUpdater.dismissForToday(appContext)
    }

    fun downloadAppUpdate(release: ReleaseInfo) {
        val apkUrl = release.apkUrl
        if (apkUrl.isNullOrBlank()) {
            _messages.tryEmit("No APK asset attached to ${release.tagName}")
            return
        }
        val filename = release.apkName ?: "Toothpick-${release.tagName}.apk"
        scope.launch {
            runCatching {
                engine.enqueueWithHeaders(
                    url = apkUrl,
                    filenameOverride = filename,
                    saveDir = updateDir.absolutePath,
                    headers = emptyList(),
                )
            }.onSuccess {
                refreshList()
                DownloadForegroundService.start(appContext)
                _messages.tryEmit("Downloading update ${release.tagName}...")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Could not start update download")
            }
        }
    }

    fun initializeYtdlp() {
        scope.launch {
            ytdlpEngine.ensureInitialized()
                .onSuccess { _messages.tryEmit("yt-dlp & FFmpeg ready") }
                .onFailure { _messages.tryEmit("Init failed: ${it.message}") }
        }
    }

    fun updateYtdlp(channel: YtdlpChannel) {
        scope.launch {
            ytdlpEngine.updateYtdlp(channel)
                .onSuccess { msg -> _messages.tryEmit(msg) }
                .onFailure { err -> _messages.tryEmit("Update failed: ${err.message}") }
        }
    }

    fun enqueueYtdlp(
        info: YtdlpMediaInfo,
        option: YtdlpFormatOption,
        includeSubtitles: Boolean = false,
        allowPlaylist: Boolean = false,
        includeAudio: Boolean = true,
        accountId: String? = null,
    ) {
        val effectiveOption = if (!option.isAudioOnly && !includeAudio) {
            option.copy(
                formatSelector = mutedFormatSelector(option.formatSelector),
                label = "${option.label} (Muted)",
            )
        } else {
            option
        }
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val initialItem = DownloadItem(
            id = jobId,
            url = info.sourceUrl,
            filename = if (!option.isAudioOnly && !includeAudio) "${info.title} (Muted)" else info.title,
            mimeType = if (effectiveOption.isAudioOnly) "audio/mpeg" else "video/mp4",
            category = effectiveOption.category,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = effectiveOption.estimatedSizeBytes?.takeIf { it > 0L }?.toULong(),
            speedBps = 0uL,
            activeSegments = 8u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        _messages.tryEmit("Started: ${effectiveOption.label}")

        launchHybrid(initialItem) { outputDir ->
            cookieJar.withTemporaryCookies(accountId) { file ->
                val req = YtdlpDownloadRequest(
                    id = jobId,
                    url = info.sourceUrl,
                    title = if (!option.isAudioOnly && !includeAudio) "${info.title} (Muted)" else info.title,
                    option = effectiveOption,
                    stripAudio = !includeAudio && !option.isAudioOnly,
                    includeSubtitles = includeSubtitles,
                    allowPlaylist = allowPlaylist,
                    cookiesFile = file,
                    playerClientArg = info.playerClientArg,
                    customHeaders = info.previewHeaders.filter {
                        it.name.equals("Referer", ignoreCase = true) ||
                            it.name.equals("User-Agent", ignoreCase = true)
                    },
                )
                ytdlpEngine.download(req, outputDir) { prog ->
                    _ytdlpDownloads.update { list ->
                        list.map { item ->
                            if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                                val newDl = prog.downloadedBytes.takeIf { it > 0L }?.toULong() ?: item.downloadedBytes
                                val newTotal = if (prog.totalBytes > 0L) {
                                    maxOf(item.totalBytes ?: 0uL, prog.totalBytes.toULong())
                                } else {
                                    item.totalBytes
                                }
                                item.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    downloadedBytes = newDl,
                                    totalBytes = newTotal,
                                    speedBps = prog.speedBps.toULong(),
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            } else {
                                item
                            }
                        }
                    }
                }
            }
        }
    }

    fun enqueueTikTokLivePhoto(
        title: String,
        sourceUrl: String,
        photos: List<MediaAsset>,
        audio: MediaAsset?,
        durationSec: Int,
        loopContinuous: Boolean = false,
        accountId: String? = null,
    ) {
        if (photos.isEmpty()) return
        val dur = durationSec.coerceIn(3, 60)
        val jobId = "livephoto_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val displayName = "${title.take(60)} (${dur}s Live Photo).mp4"
        val initialItem = DownloadItem(
            id = jobId,
            url = sourceUrl,
            filename = displayName,
            mimeType = "video/mp4",
            category = MediaCategory.VIDEO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 1u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        _messages.tryEmit("Rendering Live Photo (${dur}s)...")

        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.renderLivePhotoVideo(
                jobId = jobId,
                title = title,
                photos = photos.map { it.url to assetHeaders(it, accountId, includeClip = true) },
                audio = audio?.let { it.url to assetHeaders(it, accountId, includeClip = true) },
                durationSec = dur,
                outputDir = outputDir,
                loopContinuous = loopContinuous,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    private fun assetHeaders(asset: MediaAsset, accountId: String?, includeClip: Boolean = false): List<HttpHeader> {
        val headers = asset.headers.filterNot {
            it.name.equals("Cookie", true) ||
                it.name.equals("Authorization", true) ||
                (isInternalAssetHeader(it.name) && !(includeClip && it.name.equals(INTERNAL_HEADER_LIVE_CLIP, true)))
        }
        val cookie = accountId?.let { cookieJar.getCookieHeaderForAccount(it, asset.url) }
        return if (cookie == null) headers else headers + HttpHeader("Cookie", cookie)
    }

    fun enqueueAssets(
        assets: List<MediaAsset>,
        accountId: String? = null,
        stripAudio: Boolean = false,
        extractAudioOnly: Boolean = false,
    ) {
        if (assets.isEmpty()) return
        scope.launch {
            var count = 0
            for (asset in assets) {
                val slideTarget = assetYtdlpSlideTarget(asset)
                if (slideTarget != null && asset.category == MediaCategory.VIDEO) {
                    enqueueYtdlpSlide(
                        asset = asset,
                        sourceUrl = slideTarget.first,
                        slideIndex = slideTarget.second,
                        stripAudio = stripAudio,
                        extractAudioOnly = extractAudioOnly,
                        accountId = accountId,
                    )
                    count++
                    continue
                }
                val mergedHeaders = assetHeaders(asset, accountId)
                if (extractAudioOnly && asset.category == MediaCategory.VIDEO) {
                    enqueueAudioFromNativeVideo(asset, mergedHeaders)
                    count++
                    continue
                }
                if (stripAudio && asset.category == MediaCategory.VIDEO) {
                    enqueueMutedNativeVideo(asset, mergedHeaders)
                    count++
                    continue
                }
                runCatching {
                    engine.enqueueWithHeaders(
                        url = asset.url,
                        filenameOverride = asset.filename,
                        saveDir = stagingDir.absolutePath,
                        headers = mergedHeaders,
                    )
                }.onSuccess { count++ }
            }
            if (count > 0) {
                refreshList()
                DownloadForegroundService.start(appContext)
                _messages.tryEmit("Queued $count item${if (count > 1) "s" else ""}")
            }
        }
    }

    private fun enqueueYtdlpSlide(
        asset: MediaAsset,
        sourceUrl: String,
        slideIndex: Int,
        stripAudio: Boolean,
        extractAudioOnly: Boolean,
        accountId: String?,
    ) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val option = when {
            extractAudioOnly -> YtdlpFormatOption(
                id = "${asset.id}_mp3",
                label = "${asset.qualityLabel} (MP3)",
                formatSelector = "ba/b",
                category = MediaCategory.AUDIO,
                audioFormat = "mp3",
                audioBitrate = "192K",
                isAudioOnly = true,
            )
            stripAudio -> YtdlpFormatOption(
                id = "${asset.id}_muted",
                label = "${asset.qualityLabel} (Muted)",
                formatSelector = "bv/b",
                category = MediaCategory.VIDEO,
            )
            else -> YtdlpFormatOption(
                id = asset.id,
                label = asset.qualityLabel,
                formatSelector = "bv*+ba/b",
                category = MediaCategory.VIDEO,
                estimatedSizeBytes = asset.sizeBytes?.toLong()?.takeIf { it > 0L },
            )
        }
        val baseTitle = asset.filename.substringBeforeLast('.')
        val displayName = when {
            extractAudioOnly -> "${baseTitle}_audio.mp3"
            stripAudio -> "${baseTitle}_muted.mp4"
            else -> asset.filename
        }
        val initialItem = DownloadItem(
            id = jobId,
            url = sourceUrl,
            filename = displayName,
            mimeType = if (extractAudioOnly) "audio/mpeg" else "video/mp4",
            category = if (extractAudioOnly) MediaCategory.AUDIO else MediaCategory.VIDEO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = asset.sizeBytes?.takeIf { it > 0uL },
            speedBps = 0uL,
            activeSegments = 4u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        launchHybrid(initialItem) { outputDir ->
            cookieJar.withTemporaryCookies(accountId) { file ->
                val req = YtdlpDownloadRequest(
                    id = jobId,
                    url = sourceUrl,
                    title = displayName,
                    option = option,
                    allowPlaylist = true,
                    playlistItemIndex = slideIndex,
                    stripAudio = stripAudio && !extractAudioOnly,
                    cookiesFile = file,
                )
                ytdlpEngine.download(req, outputDir) { prog ->
                    _ytdlpDownloads.update { list ->
                        list.map { item ->
                            if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                                val newDl = prog.downloadedBytes.takeIf { it > 0L }?.toULong() ?: item.downloadedBytes
                                val newTotal = if (prog.totalBytes > 0L) {
                                    maxOf(item.totalBytes ?: 0uL, prog.totalBytes.toULong())
                                } else {
                                    item.totalBytes
                                }
                                item.copy(
                                    downloadedBytes = newDl,
                                    totalBytes = newTotal,
                                    speedBps = prog.speedBps.toULong(),
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            } else {
                                item
                            }
                        }
                    }
                }
            }
        }
    }

    private fun enqueueAudioFromNativeVideo(asset: MediaAsset, headers: List<HttpHeader>) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val displayName = "${asset.filename.substringBeforeLast('.')}_audio.mp3"
        val initialItem = DownloadItem(
            id = jobId,
            url = asset.url,
            filename = displayName,
            mimeType = "audio/mpeg",
            category = MediaCategory.AUDIO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 1u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.downloadAudioFromVideo(
                jobId = jobId,
                filename = asset.filename,
                url = asset.url,
                headers = headers,
                outputDir = outputDir,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    private fun enqueueMutedNativeVideo(asset: MediaAsset, headers: List<HttpHeader>) {
        val jobId = "ytdlp_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val displayName = "${asset.filename.removeSuffix(".mp4")}_muted.mp4"
        val initialItem = DownloadItem(
            id = jobId,
            url = asset.url,
            filename = displayName,
            mimeType = "video/mp4",
            category = MediaCategory.VIDEO,
            savePath = File(ytdlpDir, jobId).absolutePath,
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = 0uL,
            totalBytes = null,
            speedBps = 0uL,
            activeSegments = 1u,
            errorMessage = null,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _ytdlpDownloads.update { listOf(initialItem) + it }
        DownloadForegroundService.start(appContext)
        launchHybrid(initialItem) { outputDir ->
            ytdlpEngine.downloadVideoMuted(
                jobId = jobId,
                filename = asset.filename,
                url = asset.url,
                headers = headers,
                outputDir = outputDir,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId && item.status == DownloadStatus.DOWNLOADING) {
                            item.copy(
                                downloadedBytes = dl.toULong(),
                                totalBytes = total.takeIf { it > 0L }?.toULong(),
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
            }.map { listOf(it) }
        }
    }

    fun enqueueBatchUrls(urls: List<String>) {
        val clean = urls.map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }
        if (clean.isEmpty()) return
        scope.launch {
            var queued = 0
            for (u in clean) {
                val account = cookieJar.candidateAccountsForUrl(u).firstOrNull()
                val extracted = runCatching {
                    extractNative(u, account?.id, allowMirrors = account == null)
                }.getOrNull()
                if (extracted != null && extracted.items.isNotEmpty()) {
                    val best = extracted.items.first()
                    runCatching {
                        engine.enqueueWithHeaders(
                            url = best.url,
                            filenameOverride = best.filename,
                            saveDir = stagingDir.absolutePath,
                            headers = assetHeaders(best, account?.id),
                        )
                    }.onSuccess { queued++ }
                } else {
                    runCatching {
                        engine.enqueue(u, null, stagingDir.absolutePath)
                    }.onSuccess { queued++ }
                }
            }
            if (queued > 0) {
                refreshList()
                DownloadForegroundService.start(appContext)
                _messages.tryEmit("Batch queued $queued URL${if (queued > 1) "s" else ""}")
            }
        }
    }

    fun enqueue(url: String, filenameOverride: String? = null, headers: List<HttpHeader> = emptyList()) {
        val trimmed = url.trim()
        if (isTorrentInput(trimmed)) {
            enqueueTorrent(trimmed, emptyList(), filenameOverride)
            return
        }
        scope.launch {
            val mergedHeaders = if (!trimmed.startsWith("https://", ignoreCase = true)) {
                headers.filterNot { it.name.equals("Cookie", true) || it.name.equals("Authorization", true) }
            } else if (headers.none { it.name.equals("Cookie", ignoreCase = true) }) {
                val cookie = cookieJar.getCookieHeaderForUrl(trimmed)
                if (!cookie.isNullOrBlank()) headers + HttpHeader("Cookie", cookie) else headers
            } else {
                headers
            }
            runCatching {
                engine.enqueueWithHeaders(
                    url = trimmed,
                    filenameOverride = filenameOverride?.takeIf { it.isNotBlank() },
                    saveDir = stagingDir.absolutePath,
                    headers = mergedHeaders,
                )
            }.onSuccess {
                refreshList()
                DownloadForegroundService.start(appContext)
                _messages.tryEmit("Added to queue")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Could not start download")
            }
        }
    }

    private fun pickHighestQualityAsset(items: List<MediaAsset>): MediaAsset? {
        if (items.size <= 1) return items.firstOrNull()
        return items.maxByOrNull { asset ->
            val h = asset.height?.toInt() ?: 0
            if (h > 0) {
                h
            } else {
                val lbl = asset.qualityLabel.lowercase()
                when {
                    "4k" in lbl || "2160" in lbl -> 2160
                    "2k" in lbl || "1440" in lbl -> 1440
                    "full hd" in lbl || "1080" in lbl -> 1080
                    "hd" in lbl || "720" in lbl || "orig" in lbl -> 720
                    "sd" in lbl || "480" in lbl -> 480
                    else -> 0
                }
            }
        } ?: items.firstOrNull()
    }

    fun isLocalManagedId(id: String): Boolean =
        id.startsWith("ytdlp_") || id.startsWith("livephoto_")

    private fun launchHybrid(initial: DownloadItem, work: suspend (File) -> Result<List<File>>) {
        val id = initial.id
        val dir = File(ytdlpDir, id)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val files = work(dir).getOrThrow().filter { it.isFile && it.length() > 0 }
                ensureActive()
                val primary = files.firstOrNull() ?: error("No output file produced")
                val exported = files.count { file ->
                    ensureActive()
                    MediaStoreExporter.exportToPublicDownloads(
                        appContext, id, file, file.name, initial.mimeType, initial.category,
                    ) != null
                }
                ensureActive()
                val bytes = primary.length().toULong()
                finishHybrid(id, DownloadStatus.COMPLETED) {
                    it.copy(filename = primary.name, savePath = primary.absolutePath,
                        downloadedBytes = bytes, totalBytes = bytes)
                }
                _messages.tryEmit(if (exported == files.size) "Saved $exported file(s) to Downloads/Toothpick"
                    else "Saved in Library. Exported $exported of ${files.size} file(s) to Downloads.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                finishHybrid(id, DownloadStatus.FAILED) { it.copy(errorMessage = e.message ?: "Download failed") }
                _messages.tryEmit("Download failed: ${e.message}")
            }
        }
        hybridJobs[id] = job
        job.invokeOnCompletion { hybridJobs.remove(id, job) }
        job.start()
    }

    private fun finishHybrid(id: String, status: DownloadStatus, transform: (DownloadItem) -> DownloadItem) {
        _ytdlpDownloads.update { list ->
            list.map { item ->
                if (item.id == id && item.status == DownloadStatus.DOWNLOADING) {
                    transform(item).copy(status = status, speedBps = 0uL, activeSegments = 0u,
                        updatedAtMs = System.currentTimeMillis())
                } else item
            }
        }
    }

    private fun stopHybrid(id: String): Job? {
        val job = hybridJobs[id] ?: return null
        job.cancel()
        scope.launch { ytdlpEngine.cancel(id) }
        return job
    }

    fun pause(id: String) {
        if (isLocalManagedId(id)) return
        scope.launch { runCatching { engine.pause(id) }.onFailure { _messages.tryEmit("Could not pause download") } }
    }

    fun resume(id: String) {
        if (isLocalManagedId(id)) return
        scope.launch {
            runCatching { engine.resume(id) }
                .onSuccess { DownloadForegroundService.start(appContext) }
                .onFailure { _messages.tryEmit(it.message ?: "Could not resume. Check the link again.") }
        }
    }

    fun cancel(id: String) {
        if (isLocalManagedId(id)) {
            finishHybrid(id, DownloadStatus.CANCELLED) { it }
            stopHybrid(id)
            return
        }
        scope.launch {
            runCatching { engine.cancel(id) }
            refreshList()
        }
    }

    // shortcut: pending delete commits on snackbar dismiss; force-killing app during Undo window leaves item intact
    fun stageDelete(ids: Set<String>, deleteFile: Boolean): PendingDelete {
        commitPendingDelete()
        val next = PendingDelete(ids = ids, deleteFile = deleteFile)
        _pendingDelete.value = next
        return next
    }

    fun undoPendingDelete(expected: PendingDelete? = null) {
        _pendingDelete.update { cur ->
            if (cur != null && (expected == null || cur == expected)) null else cur
        }
    }

    fun commitPendingDelete(expected: PendingDelete? = null) {
        val batch = _pendingDelete.value ?: return
        if (expected != null && batch != expected) return
        if (_pendingDelete.compareAndSet(batch, null)) removeBatch(batch, silent = true)
    }

    fun remove(id: String, deleteFile: Boolean, silent: Boolean = false) {
        removeBatch(PendingDelete(setOf(id), deleteFile), silent)
    }

    private fun removeBatch(batch: PendingDelete, silent: Boolean) {
        val localIds = _ytdlpDownloads.value.filter { it.id in batch.ids }.map { it.id }
        val stopping = localIds.associateWith { stopHybrid(it) }
        _ytdlpDownloads.update { list -> list.filterNot { it.id in batch.ids } }
        _rustDownloads.update { list -> list.filterNot { it.id in batch.ids } }
        scope.launch {
            var failed = false
            for (id in batch.ids) {
                runCatching {
                    fileLock(id).withLock {
                        if (isLocalManagedId(id)) {
                            if (id !in localIds) return@withLock
                            stopping[id]?.join()
                            if (batch.deleteFile) {
                                val dir = File(ytdlpDir, id)
                                check(dir.canonicalFile.parentFile == ytdlpDir.canonicalFile)
                                check(!dir.exists() || dir.deleteRecursively())
                            }
                        } else {
                            engine.remove(id, batch.deleteFile)
                        }
                        check(MediaStoreExporter.forgetExports(appContext, id, batch.deleteFile))
                    }
                }.onFailure { failed = true }
            }
            refreshList()
            if (failed) _messages.tryEmit("Could not remove all selected items or files. Check Downloads.")
            else if (!silent) _messages.tryEmit(if (batch.deleteFile) "Deleted download" else "Removed from library")
        }
    }
}
