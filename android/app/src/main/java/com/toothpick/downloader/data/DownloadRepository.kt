package com.toothpick.downloader.data

import android.content.Context
import com.toothpick.downloader.auth.CookieJarManager
import com.toothpick.downloader.auth.LoginPlatform
import com.toothpick.downloader.auth.StoredAccount
import com.toothpick.downloader.hybrid.YtdlpChannel
import com.toothpick.downloader.hybrid.YtdlpDownloadRequest
import com.toothpick.downloader.hybrid.YtdlpEngine
import com.toothpick.downloader.hybrid.YtdlpFormatOption
import com.toothpick.downloader.hybrid.YtdlpMediaInfo
import com.toothpick.downloader.hybrid.YtdlpPluginState
import com.toothpick.downloader.service.DownloadForegroundService
import com.toothpick.downloader.storage.MediaStoreExporter
import com.toothpick.downloader.ui.SniffedResource
import com.toothpick.downloader.update.AppUpdater
import com.toothpick.downloader.update.ReleaseInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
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
    val activeAccountId: String? = null,
)

data class PendingDelete(
    val ids: Set<String>,
    val deleteFile: Boolean,
)

class DownloadRepository(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stagingDir = File(appContext.filesDir, "downloads").apply { mkdirs() }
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

    val ytdlpEngine = YtdlpEngine(appContext)
    val ytdlpState: StateFlow<YtdlpPluginState> = ytdlpEngine.state
    val cookieJar = CookieJarManager(appContext)
    val savedCookiePlatforms: StateFlow<Set<String>> = cookieJar.savedPlatforms
    val savedAccounts: StateFlow<List<StoredAccount>> = cookieJar.accounts
    val selectedAccountByPlatform: StateFlow<Map<String, String?>> = cookieJar.selectedAccountByPlatform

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

    private val _grabState = MutableStateFlow(GrabUiState())
    val grabState: StateFlow<GrabUiState> = _grabState

    fun updateGrabUrl(url: String) {
        _grabState.update { cur ->
            if (cur.urlInput == url) cur
            else cur.copy(urlInput = url, inspection = null, extractError = null, activeAccountId = null)
        }
    }

    fun clearGrab() {
        _grabState.value = GrabUiState()
    }

    fun checkGrabLink(urlOverride: String? = null) {
        val target = (urlOverride ?: _grabState.value.urlInput).trim()
        if (target.isBlank()) return
        _grabState.update {
            it.copy(
                urlInput = target,
                inspecting = true,
                extractError = null,
                inspection = null,
                activeAccountId = null,
            )
        }
        scope.launch {
            inspectHybridWithAccount(target)
                .onSuccess { (res, winningAccountId) ->
                    _grabState.update { cur ->
                        when (res) {
                            is HybridInspection.Native -> {
                                val items = res.media.items
                                val hasVideo = items.any { it.category == MediaCategory.VIDEO }
                                val hasPhotos = items.any { it.category == MediaCategory.PHOTO }
                                val hasAudio = items.any { it.category == MediaCategory.AUDIO }
                                val filter = when {
                                    hasPhotos && !hasVideo -> MediaCategory.PHOTO
                                    hasVideo -> MediaCategory.VIDEO
                                    hasAudio -> MediaCategory.AUDIO
                                    else -> null
                                }
                                val initial = if (filter != null) items.filter { it.category == filter } else items
                                val selected = if (filter == MediaCategory.PHOTO) {
                                    initial.map { it.id }.toSet()
                                } else {
                                    pickHighestQualityAsset(initial)?.id?.let { setOf(it) }.orEmpty()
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
                        it.copy(inspecting = false, extractError = err.message ?: "Check failed")
                    }
                }
        }
    }

    fun selectGrabNativeFilter(category: MediaCategory, selectedIds: Set<String>) {
        _grabState.update { it.copy(nativeFilter = category, selectedIds = selectedIds, livePhotoMode = false) }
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
        _grabState.update { it.copy(videoWithAudio = withAudio) }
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
                val completed = runCatching { engine.getDownload(event.id) }.getOrNull()
                if (completed != null) {
                    val uri = MediaStoreExporter.exportToPublicDownloads(
                        context = appContext,
                        sourceFile = File(completed.savePath),
                        filename = completed.filename,
                        mimeType = completed.mimeType,
                        category = completed.category,
                    )
                    if (uri != null) {
                        _messages.tryEmit("Saved ${completed.filename} to Downloads/Toothpick")
                    }
                }
            }
        } else if (event.status == DownloadStatus.FAILED && event.errorMessage != null) {
            _messages.tryEmit("Download failed: ${event.errorMessage}")
        }
    }

    fun refreshList() {
        scope.launch {
            runCatching { engine.listDownloads() }
                .onSuccess { _rustDownloads.value = it }
        }
    }

    suspend fun probe(url: String): Result<ProbeResult> = withContext(Dispatchers.IO) {
        runCatching { engine.probe(url.trim()) }
    }

    suspend fun extract(url: String): Result<ExtractedMedia> = withContext(Dispatchers.IO) {
        runCatching { engine.extract(url.trim()) }
    }

    suspend fun inspectHybrid(url: String): Result<HybridInspection> =
        inspectHybridWithAccount(url).map { it.first }

    private suspend fun inspectHybridWithAccount(url: String): Result<Pair<HybridInspection, String?>> =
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
                val cookieHeader = accountId?.let { cookieJar.getCookieHeaderForAccount(it, trimmed) }
                val extractHeaders = if (!cookieHeader.isNullOrBlank()) {
                    listOf(HttpHeader("Cookie", cookieHeader))
                } else {
                    emptyList()
                }
                val nativeAttempt = runCatching { engine.extractWithHeaders(trimmed, extractHeaders) }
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
                if (info != null && info.options.isNotEmpty()) {
                    return@withContext Result.success(HybridInspection.Ytdlp(info) to accountId)
                }
                lastError = ytRes.exceptionOrNull() ?: nativeAttempt.exceptionOrNull() ?: lastError
            }
            Result.failure(lastError ?: IllegalStateException("No downloadable media found"))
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
            val h = asset.height?.toInt() ?: return@forEach
            val fpsTier = asset.id.substringAfter("p_", "").toIntOrNull() ?: 0
            val minH = (h * 85) / 100
            val selector = when {
                fpsTier > 0 -> "bv*[height<=$h][fps>35]+ba/bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b"
                h in highFpsHeights -> "bv*[height<=$h][height>=$minH][fps<=35]+ba/bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b"
                else -> "bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b"
            }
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
        if (res.isStreamPlaylist) {
            val opt = YtdlpFormatOption(
                id = "sniff_best",
                label = res.label,
                formatSelector = "bestvideo*+bestaudio/best",
                category = MediaCategory.VIDEO,
            )
            val info = YtdlpMediaInfo(
                sourceUrl = res.url,
                platformLabel = "Web Stream",
                title = "Sniffed Stream",
                uploader = null,
                durationSec = null,
                isPlaylist = false,
                playlistCount = 0,
                hasSubtitles = false,
                options = listOf(opt),
            )
            enqueueYtdlp(info, opt)
        } else {
            enqueue(res.url, null, res.toHeaders())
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
        cookieJar.selectAccount(platformKey, accountId)
    }

    fun deleteAccount(accountId: String) {
        cookieJar.deleteAccount(accountId)
        _messages.tryEmit("Removed saved account")
    }

    fun clearCookies(platformKey: String) {
        cookieJar.clearPlatform(platformKey)
        _messages.tryEmit("Cleared $platformKey session")
    }

    fun clearAllCookies() {
        cookieJar.clearAll()
        _messages.tryEmit("Cleared all saved sessions & WebView cookies")
    }

    suspend fun checkAppUpdate(): Result<ReleaseInfo> = AppUpdater.checkLatestRelease(appContext)

    fun downloadAppUpdate(release: ReleaseInfo) {
        val apkUrl = release.apkUrl
        if (apkUrl.isNullOrBlank()) {
            _messages.tryEmit("No APK asset attached to ${release.tagName}")
            return
        }
        enqueue(apkUrl, release.apkName ?: "Toothpick-${release.tagName}.apk")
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

    private fun mutedFormatSelector(selector: String): String {
        val parts = selector.split("/").mapNotNull { raw ->
            val stripped = raw
                .replace("+ba", "")
                .replace("+bestaudio", "")
                .trim()
            if (stripped.isEmpty()) return@mapNotNull null
            if (stripped == "b" || stripped.startsWith("b[")) return@mapNotNull null
            stripped
        }
        return if (parts.isEmpty()) "bv*/bestvideo" else (parts + "bv*").distinct().joinToString("/")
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
            savePath = ytdlpDir.absolutePath,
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

        scope.launch {
            val selected = accountId ?: cookieJar.candidateAccountsForUrl(info.sourceUrl).firstOrNull()?.id
            val result = cookieJar.withTemporaryCookies(selected) { file ->
                val req = YtdlpDownloadRequest(
                    id = jobId,
                    url = info.sourceUrl,
                    title = if (!option.isAudioOnly && !includeAudio) "${info.title} (Muted)" else info.title,
                    option = effectiveOption,
                    includeSubtitles = includeSubtitles,
                    allowPlaylist = allowPlaylist,
                    cookiesFile = file,
                    playerClientArg = info.playerClientArg,
                )
                ytdlpEngine.download(req, ytdlpDir) { prog ->
                    _ytdlpDownloads.update { list ->
                        list.map { item ->
                            if (item.id == jobId) {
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

            result.onSuccess { files ->
                val primary = files.firstOrNull()
                if (primary != null) {
                    files.forEach { f ->
                        MediaStoreExporter.exportToPublicDownloads(
                            context = appContext,
                            sourceFile = f,
                            filename = f.name,
                            mimeType = if (option.isAudioOnly) "audio/*" else "video/mp4",
                            category = option.category,
                        )
                    }
                    _ytdlpDownloads.update { list ->
                        list.map { item ->
                            if (item.id == jobId) {
                                item.copy(
                                    filename = primary.name,
                                    savePath = primary.absolutePath,
                                    status = DownloadStatus.COMPLETED,
                                    downloadedBytes = primary.length().toULong(),
                                    totalBytes = primary.length().toULong(),
                                    activeSegments = 0u,
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            } else {
                                item
                            }
                        }
                    }
                    _messages.tryEmit("Saved ${files.size} file(s) to Downloads/Toothpick")
                } else {
                    _ytdlpDownloads.update { list ->
                        list.map { item ->
                            if (item.id == jobId) {
                                item.copy(
                                    status = DownloadStatus.FAILED,
                                    errorMessage = "No output file produced",
                                    activeSegments = 0u,
                                )
                            } else {
                                item
                            }
                        }
                    }
                }
            }.onFailure { err ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
                            item.copy(
                                status = DownloadStatus.FAILED,
                                errorMessage = err.message ?: "yt-dlp failed",
                                activeSegments = 0u,
                            )
                        } else {
                            item
                        }
                    }
                }
                _messages.tryEmit("yt-dlp failed: ${err.message}")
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
            savePath = ytdlpDir.absolutePath,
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

        scope.launch {
            val res = ytdlpEngine.renderLivePhotoVideo(
                jobId = jobId,
                title = title,
                photos = photos.map { it.url to assetHeaders(it) },
                audio = audio?.let { it.url to assetHeaders(it) },
                durationSec = dur,
                outputDir = ytdlpDir,
                loopContinuous = loopContinuous,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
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
            }
            res.onSuccess { outFile ->
                MediaStoreExporter.exportToPublicDownloads(
                    context = appContext,
                    sourceFile = outFile,
                    filename = outFile.name,
                    mimeType = "video/mp4",
                    category = MediaCategory.VIDEO,
                )
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
                            item.copy(
                                filename = outFile.name,
                                savePath = outFile.absolutePath,
                                status = DownloadStatus.COMPLETED,
                                downloadedBytes = outFile.length().toULong(),
                                totalBytes = outFile.length().toULong(),
                                activeSegments = 0u,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
                _messages.tryEmit("Saved ${outFile.name} to Downloads/Toothpick")
            }.onFailure { err ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
                            item.copy(
                                status = DownloadStatus.FAILED,
                                errorMessage = err.message ?: "Live Photo render failed",
                                activeSegments = 0u,
                            )
                        } else {
                            item
                        }
                    }
                }
                _messages.tryEmit("Live Photo failed: ${err.message}")
            }
        }
    }

    private fun assetHeaders(asset: MediaAsset, accountId: String? = null): List<HttpHeader> {
        // Extractors may copy the page headers to a different CDN. Re-scope cookies to the actual file.
        val headers = asset.headers.filterNot { it.name.equals("Cookie", true) }
        val cookie = if (accountId != null) cookieJar.getCookieHeaderForAccount(accountId, asset.url)
            else cookieJar.getCookieHeaderForUrl(asset.url)
        return if (cookie == null) headers else headers + HttpHeader("Cookie", cookie)
    }

    fun enqueueAsset(asset: MediaAsset) = enqueueAssets(listOf(asset))

    fun enqueueAssets(
        assets: List<MediaAsset>,
        accountId: String? = null,
        stripAudio: Boolean = false,
    ) {
        if (assets.isEmpty()) return
        scope.launch {
            var count = 0
            for (asset in assets) {
                val mergedHeaders = assetHeaders(asset, accountId)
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
            savePath = ytdlpDir.absolutePath,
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
        scope.launch {
            val res = ytdlpEngine.downloadVideoMuted(
                jobId = jobId,
                filename = asset.filename,
                url = asset.url,
                headers = headers,
                outputDir = ytdlpDir,
            ) { dl, total ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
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
            }
            res.onSuccess { outFile ->
                MediaStoreExporter.exportToPublicDownloads(
                    context = appContext,
                    sourceFile = outFile,
                    filename = outFile.name,
                    mimeType = "video/mp4",
                    category = MediaCategory.VIDEO,
                )
                val sz = outFile.length().toULong()
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
                            item.copy(
                                filename = outFile.name,
                                savePath = outFile.absolutePath,
                                status = DownloadStatus.COMPLETED,
                                downloadedBytes = sz,
                                totalBytes = sz,
                                speedBps = 0uL,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
                _messages.tryEmit("Saved muted video: ${outFile.name}")
            }.onFailure { err ->
                _ytdlpDownloads.update { list ->
                    list.map { item ->
                        if (item.id == jobId) {
                            item.copy(
                                status = DownloadStatus.FAILED,
                                errorMessage = err.message ?: "Mute failed",
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            item
                        }
                    }
                }
                _messages.tryEmit("Muted video failed: ${err.message}")
            }
        }
    }

    fun enqueueBatchUrls(urls: List<String>) {
        val clean = urls.map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }
        if (clean.isEmpty()) return
        scope.launch {
            var queued = 0
            for (u in clean) {
                val extracted = runCatching { engine.extract(u) }.getOrNull()
                if (extracted != null && extracted.items.isNotEmpty()) {
                    val best = extracted.items.first()
                    runCatching {
                        engine.enqueueWithHeaders(
                            url = best.url,
                            filenameOverride = best.filename,
                            saveDir = stagingDir.absolutePath,
                            headers = assetHeaders(best),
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

    private fun isLocalManagedId(id: String): Boolean =
        id.startsWith("ytdlp_") || id.startsWith("livephoto_")

    fun pause(id: String) {
        if (isLocalManagedId(id)) {
            ytdlpEngine.cancel(id)
            _ytdlpDownloads.update { list ->
                list.map { if (it.id == id) it.copy(status = DownloadStatus.CANCELLED, activeSegments = 0u) else it }
            }
            return
        }
        scope.launch { runCatching { engine.pause(id) } }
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
            pause(id)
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
        var toCommit: PendingDelete? = null
        _pendingDelete.update { cur ->
            if (cur != null && (expected == null || cur == expected)) {
                toCommit = cur
                null
            } else {
                cur
            }
        }
        val batch = toCommit ?: return
        // Remove synchronously from in-memory lists first so items never flash back when _pendingDelete clears
        val localTargets = _ytdlpDownloads.value.filter { it.id in batch.ids }
        val rustTargets = _rustDownloads.value.filter { it.id in batch.ids }
        _ytdlpDownloads.update { list -> list.filterNot { it.id in batch.ids } }
        _rustDownloads.update { list -> list.filterNot { it.id in batch.ids } }

        localTargets.forEach { target ->
            ytdlpEngine.cancel(target.id)
            if (batch.deleteFile) {
                val f = File(target.savePath)
                if (f.isFile) runCatching { f.delete() }
                MediaStoreExporter.deleteExportedFile(appContext, target.filename, target.category)
            }
        }
        val rustIds = batch.ids.filterNot { isLocalManagedId(it) }
        if (rustIds.isNotEmpty()) {
            scope.launch {
                rustIds.forEach { id ->
                    runCatching { engine.remove(id, batch.deleteFile) }
                    if (batch.deleteFile) {
                        rustTargets.find { it.id == id }?.let { target ->
                            MediaStoreExporter.deleteExportedFile(appContext, target.filename, target.category)
                        }
                    }
                }
                refreshList()
            }
        }
    }

    fun remove(id: String, deleteFile: Boolean, silent: Boolean = false) {
        if (isLocalManagedId(id)) {
            ytdlpEngine.cancel(id)
            val target = _ytdlpDownloads.value.find { it.id == id }
            _ytdlpDownloads.update { list -> list.filterNot { it.id == id } }
            if (deleteFile && target != null) {
                val f = File(target.savePath)
                if (f.isFile) runCatching { f.delete() }
                MediaStoreExporter.deleteExportedFile(appContext, target.filename, target.category)
            }
            if (!silent) {
                _messages.tryEmit(if (deleteFile) "Deleted from library & storage" else "Removed from library")
            }
            return
        }
        val target = _rustDownloads.value.find { it.id == id }
        _rustDownloads.update { list -> list.filterNot { it.id == id } }
        scope.launch {
            runCatching { engine.remove(id, deleteFile) }
            if (deleteFile && target != null) {
                MediaStoreExporter.deleteExportedFile(appContext, target.filename, target.category)
            }
            refreshList()
            if (!silent) {
                _messages.tryEmit(if (deleteFile) "Deleted from library & storage" else "Removed from library")
            }
        }
    }
}
