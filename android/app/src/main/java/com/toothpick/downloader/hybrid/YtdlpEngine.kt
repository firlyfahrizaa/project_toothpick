package com.toothpick.downloader.hybrid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import uniffi.toothpick_core.ExtractedMedia
import uniffi.toothpick_core.HttpHeader
import uniffi.toothpick_core.MediaCategory
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

// Shared text and metadata must never be interpreted as command options.
internal fun validYtdlpUrl(value: String): Boolean =
    (value.startsWith("https://", true) || value.startsWith("http://", true)) &&
        value.none { it.isISOControl() } && value.toHttpUrlOrNull() != null

data class YtdlpPluginState(
    val initialized: Boolean = false,
    val busy: Boolean = false,
    val version: String? = null,
    val channel: YtdlpChannel = YtdlpChannel.STABLE,
    val lastMessage: String? = null,
)

data class YtdlpFormatOption(
    val id: String,
    val label: String,
    val formatSelector: String,
    val category: MediaCategory,
    val audioFormat: String? = null, // "mp3", "m4a", "opus" for audio-only
    val audioBitrate: String? = null, // e.g. "320K", "192K", "128K"
    val isAudioOnly: Boolean = false,
    val estimatedSizeBytes: Long? = null,
)

data class YtdlpProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val percent: Float,
    val exactTotalBytes: Long = 0L,
)

data class PreviewAudioTrack(
    val language: String,
    val url: String,
    val headers: List<HttpHeader>,
)

data class YtdlpPreviewStream(
    val label: String,
    val videoUrl: String,
    val audioUrl: String? = null,
    val height: Int = 0,
    val fps: Int = 0,
    val headers: List<HttpHeader> = emptyList(),
    val audioHeaders: List<HttpHeader> = emptyList(),
)

data class YtdlpMediaInfo(
    val sourceUrl: String,
    val platformLabel: String,
    val title: String,
    val uploader: String?,
    val durationSec: Long?,
    val isPlaylist: Boolean,
    val playlistCount: Int,
    val hasSubtitles: Boolean,
    val options: List<YtdlpFormatOption>,
    val playerClientArg: String? = null,
    val thumbnailUrl: String? = null,
    val previewVideoUrl: String? = null,
    val previewAudioUrl: String? = null,
    val previewQualities: List<YtdlpPreviewStream> = emptyList(),
    val previewHeaders: List<HttpHeader> = emptyList(),
    val nativeMedia: ExtractedMedia? = null,
    val previewAudioTracks: List<PreviewAudioTrack> = emptyList(),
)

data class YtdlpDownloadRequest(
    val id: String,
    val url: String,
    val title: String,
    val option: YtdlpFormatOption,
    val includeSubtitles: Boolean = false,
    val allowPlaylist: Boolean = false,
    val playlistItemIndex: Int? = null,
    val cookiesFile: File? = null,
    val playerClientArg: String? = null,
    val customHeaders: List<HttpHeader> = emptyList(),
    val stripAudio: Boolean = false,
)

class YtdlpEngine(private val appContext: Context, private val appScope: CoroutineScope) {

    private val processes = ConcurrentHashMap<String, Process>()
    private val initMutex = Mutex()
    private val updateMutex = Mutex()
    private val prefs by lazy { appContext.getSharedPreferences("ytdlp_engine", Context.MODE_PRIVATE) }
    private val updater by lazy {
        val root = File(appContext.noBackupFilesDir, YoutubeDL.baseName)
        YtdlpUpdater(File(File(root, YoutubeDL.ytdlpDirName), YoutubeDL.ytdlpBin))
    }
    private var automaticCheck: Job? = null
    private var lastCheckMs: Long? = null
    private val _state = MutableStateFlow(YtdlpPluginState())
    val state: StateFlow<YtdlpPluginState> = _state.asStateFlow()

    @Synchronized
    fun refreshBinaryIfOutdated(): Job {
        automaticCheck?.takeIf { it.isActive }?.let { return it }
        return appScope.launch(Dispatchers.IO) { checkForUpdate(null) }.also { automaticCheck = it }
    }

    suspend fun ensureInitialized(): Result<Unit> = withContext(Dispatchers.IO) {
        initMutex.withLock {
            if (_state.value.initialized) return@withContext Result.success(Unit)
            _state.value = _state.value.copy(busy = true, lastMessage = "Initializing yt-dlp & FFmpeg...")
            runCatching {
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                val ver = prefs.getString("version", null) ?: YoutubeDL.getInstance().version(appContext)
                val savedChannel = prefs.getString("channel", null)
                val channel = YtdlpChannel.restore(savedChannel, ver)
                _state.value = _state.value.copy(
                    initialized = true,
                    busy = false,
                    version = ver,
                    channel = channel,
                    lastMessage = "Ready (${ver ?: "bundled"})",
                )
            }.onFailure { err ->
                val detail = formatEngineError(err)
                _state.value = _state.value.copy(
                    busy = false,
                    lastMessage = "Init failed: $detail",
                )
            }
        }
    }

    suspend fun updateYtdlp(channel: YtdlpChannel): Result<String> = checkForUpdate(channel)

    private suspend fun checkForUpdate(requested: YtdlpChannel?): Result<String> = withContext(Dispatchers.IO) {
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        updateMutex.withLock {
            // Always check on cold start; coalesce quick foreground transitions and repeated 403s.
            val now = SystemClock.elapsedRealtime()
            if (requested == null && lastCheckMs?.let { now - it < 60_000L } == true) {
                return@withContext Result.success(_state.value.lastMessage.orEmpty())
            }
            val ready = _state.value
            val channel = requested ?: ready.channel
            _state.value = ready.copy(busy = true, lastMessage = "Checking yt-dlp updates...")
            try {
                val (ver, updated) = updater.update(channel) {
                    _state.value = _state.value.copy(lastMessage = "Update ready. Waiting for active yt-dlp jobs...")
                }
                prefs.edit().putString("version", ver).putString("channel", channel.name).apply()
                lastCheckMs = SystemClock.elapsedRealtime()
                val msg = if (updated) "Updated yt-dlp to $ver" else "Already up to date ($ver)"
                _state.value = ready.copy(version = ver, channel = channel, lastMessage = msg)
                Result.success(msg)
            } catch (err: CancellationException) {
                _state.value = ready
                throw err
            } catch (err: Exception) {
                _state.value = ready.copy(
                    lastMessage = "Ready (${ready.version ?: "bundled"}). Update failed: ${formatEngineError(err)}",
                )
                Result.failure(err)
            }
        }
    }

    private fun formatEngineError(err: Throwable): String {
        val msg = err.message?.trim().orEmpty()
        val causeMsg = err.cause?.message?.trim().orEmpty()
        return when {
            msg.isNotBlank() && causeMsg.isNotBlank() && !msg.contains(causeMsg) -> "$msg ($causeMsg)"
            msg.isNotBlank() -> msg
            causeMsg.isNotBlank() -> causeMsg
            else -> err.javaClass.simpleName
        }
    }

    suspend fun inspect(url: String, cookiesFile: File? = null, refreshPreview: Boolean = false): Result<YtdlpMediaInfo> =
        withContext(Dispatchers.IO) {
            val trimmed = url.trim()
            if (!validYtdlpUrl(trimmed)) {
                return@withContext Result.failure(IllegalArgumentException("Expected an HTTP(S) URL"))
            }
            ensureInitialized().onFailure { return@withContext Result.failure(it) }
            val validCookies = cookiesFile?.takeIf { it.exists() }
            val isYouTube = isYouTubeUrl(trimmed)
            val isExplicitPlaylist = trimmed.contains("/playlist", ignoreCase = true) ||
                (trimmed.contains("list=", ignoreCase = true) && !trimmed.contains("v=", ignoreCase = true) && !trimmed.contains("youtu.be/", ignoreCase = true))

            // Single fast no-login client first (android_vr) for minimal latency; fallback only if needed
            val clientCandidates: List<String?> = if (isYouTube && validCookies == null && !refreshPreview) {
                listOf(
                    "youtube:player_client=android_vr",
                    "youtube:player_client=android,ios",
                    null,
                )
            } else {
                listOf(null)
            }

            var bestFallback: YtdlpMediaInfo? = null
            var lastError: Throwable? = null

            for (clientArg in clientCandidates) {
                currentCoroutineContext().ensureActive()
                val attempt = runCatching {
                    val req = YoutubeDLRequest(trimmed).apply {
                        addOption("--dump-single-json")
                        addOption("--skip-download")
                        if (!refreshPreview) addOption("--no-check-formats")
                        addOption("--ignore-no-formats-error")
                        addOption("--no-warnings")
                        addOption("--no-update")
                        addOption("--socket-timeout", "8")
                        if (isExplicitPlaylist) {
                            addOption("--flat-playlist")
                        } else {
                            addOption("--no-playlist")
                        }
                        if (clientArg != null) {
                            addOption("--extractor-args", clientArg)
                        }
                        if (validCookies != null) {
                            addOption("--cookies", validCookies.absolutePath)
                        }
                    }
                    val resp = updater.runWithBinary { YoutubeDL.getInstance().execute(req) }
                    parseDumpJson(trimmed, resp.out, clientArg)
                }
                attempt.onSuccess { info ->
                    val hasSpecificResolutions = info.options.count { !it.isAudioOnly } > 1
                    if (info.nativeMedia != null || hasSpecificResolutions || info.isPlaylist) {
                        return@withContext Result.success(info)
                    }
                    if (bestFallback == null) bestFallback = info
                }.onFailure { err ->
                    lastError = err
                }
            }

            bestFallback?.let { return@withContext Result.success(it) }
            Result.failure(lastError ?: IllegalStateException("Unable to inspect media"))
        }

    private fun isYouTubeUrl(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be"
    }

    suspend fun download(
        request: YtdlpDownloadRequest,
        outputDir: File,
        onProgress: (YtdlpProgress) -> Unit,
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        val url = request.url.trim()
        if (!validYtdlpUrl(url)) {
            return@withContext Result.failure(IllegalArgumentException("Expected an HTTP(S) URL"))
        }
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        outputDir.mkdirs()

        runCatching {
            val beforeFiles = outputDir.listFiles()?.map { it.absolutePath }?.toSet().orEmpty()
            val template = File(outputDir, "%(title).120B [%(id)s].%(ext)s").absolutePath
            val estTotal = request.option.estimatedSizeBytes ?: 0L
            // Lock exact total per stream & accumulate across multi-stream (video + audio) so total never fluctuates
            var priorStreamsBytes = 0L
            var lockedStreamTotal = 0L
            var lockedIsExact = false
            var lastStreamDl = 0L

            fun emitProgress(rawPct: Float, line: String) {
                val parsed = parseProgressLine(line)
                if (parsed != null) {
                    val dl = parsed.downloadedBytes
                    // Detect transition from video stream -> audio stream (downloaded resets to near 0)
                    if (lastStreamDl > 65_536L && dl < lastStreamDl / 2L) {
                        priorStreamsBytes += if (lockedIsExact && lockedStreamTotal > 0L) {
                            maxOf(lastStreamDl, lockedStreamTotal)
                        } else {
                            lastStreamDl
                        }
                        lockedStreamTotal = 0L
                        lockedIsExact = false
                        lastStreamDl = 0L
                    }
                    if (dl > lastStreamDl) lastStreamDl = dl

                    // Prefer exact total_bytes (locked once known); never set total = dl
                    if (parsed.exactTotalBytes > 0L) {
                        if (!lockedIsExact || parsed.exactTotalBytes > lockedStreamTotal) {
                            lockedStreamTotal = parsed.exactTotalBytes
                            lockedIsExact = true
                        }
                    } else if (!lockedIsExact) {
                        if (lockedStreamTotal == 0L) {
                            lockedStreamTotal = when {
                                priorStreamsBytes == 0L && estTotal > dl -> estTotal
                                parsed.totalBytes > dl -> parsed.totalBytes
                                else -> 0L
                            }
                        } else if (dl >= lockedStreamTotal) {
                            lockedStreamTotal = maxOf(lockedStreamTotal, parsed.totalBytes)
                        }
                    }

                    val cumDl = priorStreamsBytes + dl
                    val cumTotal = if (lockedStreamTotal > 0L) priorStreamsBytes + lockedStreamTotal else 0L
                    val effectiveDl = if (cumTotal > 0L && lockedIsExact) cumDl.coerceAtMost(cumTotal) else cumDl
                    val pct = when {
                        cumTotal > 0L -> ((effectiveDl * 100f) / cumTotal).coerceIn(0f, 100f)
                        parsed.percent > 0f && parsed.percent < 100f -> parsed.percent
                        else -> 0f
                    }

                    onProgress(
                        YtdlpProgress(
                            downloadedBytes = effectiveDl,
                            totalBytes = cumTotal,
                            speedBps = parsed.speedBps,
                            percent = pct,
                        ),
                    )
                } else if (rawPct >= 0f && lockedStreamTotal == 0L && estTotal > 0L) {
                    val pct = rawPct.coerceIn(0f, 100f)
                    val dl = ((estTotal * pct) / 100f).toLong()
                    onProgress(
                        YtdlpProgress(
                            downloadedBytes = dl,
                            totalBytes = estTotal,
                            speedBps = 0L,
                            percent = pct,
                        ),
                    )
                }
            }

            fun buildRequest(useClientOverride: Boolean): YoutubeDLRequest =
                YoutubeDLRequest(url).apply {
                    addOption("-o", template)
                    addOption("--no-mtime")
                    addOption("--no-update")
                    addOption("--no-warnings")
                    addOption("--newline")
                    addOption(
                        "--progress-template",
                        "download:TPPROG|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress._percent_str)s",
                    )
                    addOption("--concurrent-fragments", "8")
                    addOption("--http-chunk-size", "10M")
                    addOption("--buffer-size", "64K")
                    addOption("--extractor-retries", "3")
                    addOption("--socket-timeout", "15")
                    val slideIdx = request.playlistItemIndex
                    if (slideIdx != null && slideIdx > 0) {
                        addOption("--playlist-items", slideIdx.toString())
                    } else if (!request.allowPlaylist) {
                        addOption("--no-playlist")
                    }
                    val validCookies = request.cookiesFile?.takeIf { it.exists() }
                    if (validCookies != null) {
                        addOption("--cookies", validCookies.absolutePath)
                    } else if (useClientOverride && !request.playerClientArg.isNullOrBlank()) {
                        addOption("--extractor-args", request.playerClientArg)
                    }
                    request.customHeaders.forEach { hdr ->
                        when {
                            hdr.name.equals("Referer", ignoreCase = true) && hdr.value.isNotBlank() ->
                                addOption("--referer", hdr.value)
                            hdr.name.equals("User-Agent", ignoreCase = true) && hdr.value.isNotBlank() ->
                                addOption("--user-agent", hdr.value)
                        }
                    }

                    if (request.option.isAudioOnly) {
                        addOption("-f", request.option.formatSelector)
                        addOption("-x")
                        addOption("--audio-format", request.option.audioFormat ?: "mp3")
                        addOption("--audio-quality", request.option.audioBitrate ?: "192K")
                        addOption("--embed-metadata")
                        addOption("--embed-thumbnail")
                    } else {
                        addOption("-f", request.option.formatSelector)
                        addOption("--merge-output-format", "mp4")
                        addOption("--embed-metadata")
                        if (request.includeSubtitles) {
                            addOption("--write-subs")
                            addOption("--write-auto-subs")
                            addOption("--sub-langs", "en.*,id.*")
                            addOption("--embed-subs")
                        }
                    }
                }

            suspend fun executeDownload(useClientOverride: Boolean) {
                currentCoroutineContext().ensureActive()
                updater.runWithBinary {
                    YoutubeDL.getInstance().execute(buildRequest(useClientOverride), request.id) { progress, _, line ->
                        emitProgress(progress, line)
                    }
                }
            }

            try {
                executeDownload(useClientOverride = false)
            } catch (firstErr: YoutubeDLException) {
                val msg = firstErr.message.orEmpty()
                val looks403OrFormat = msg.contains("403", ignoreCase = true) ||
                    msg.contains("Forbidden", ignoreCase = true) ||
                    msg.contains("Requested format is not available", ignoreCase = true)
                currentCoroutineContext().ensureActive()
                if (looks403OrFormat) {
                    // Never wait indefinitely for the network or another running download.
                    withTimeoutOrNull(5_000L) { refreshBinaryIfOutdated().join() }
                    try {
                        executeDownload(useClientOverride = false)
                    } catch (_: YoutubeDLException) {
                        // Final fallback with explicit android_vr client
                        executeDownload(useClientOverride = true)
                    }
                } else {
                    throw firstErr
                }
            }

            val afterFiles = outputDir.listFiles()
                ?.filter { it.isFile && it.absolutePath !in beforeFiles && !it.name.endsWith(".part") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            if (!request.stripAudio) return@runCatching afterFiles
            // Even `b` (muxed fallback) must actually be silent. Never export a raw fallback.
            afterFiles.filter { it.extension.lowercase() in setOf("mp4", "webm", "mkv", "mov", "m4v", "ts") }
                .map { raw ->
                    currentCoroutineContext().ensureActive()
                    val temp = File.createTempFile("mute_", ".${raw.extension}", outputDir)
                    try {
                        muteVideo(request.id, raw, temp)
                        java.nio.file.Files.move(temp.toPath(), raw.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        raw
                    } finally {
                        temp.delete()
                    }
                }
        }
    }

    private fun parseProgressLine(line: String): YtdlpProgress? {
        val idx = line.indexOf("TPPROG|")
        if (idx >= 0) {
            val parts = line.substring(idx + 7).split("|")
            if (parts.size >= 5) {
                val dl = parts[0].trim().toDoubleOrNull()?.toLong() ?: 0L
                val total = parts[1].trim().toDoubleOrNull()?.toLong() ?: 0L
                val totalEst = parts[2].trim().toDoubleOrNull()?.toLong() ?: 0L
                val speed = parts[3].trim().toDoubleOrNull()?.toLong() ?: 0L
                val pctStr = parts.getOrNull(4)?.replace("%", "")?.trim()
                val pct = pctStr?.toFloatOrNull() ?: if ((total.takeIf { it > 0 } ?: totalEst) > 0) {
                    (dl * 100f) / (total.takeIf { it > 0 } ?: totalEst)
                } else {
                    0f
                }
                return YtdlpProgress(
                    downloadedBytes = dl.coerceAtLeast(0L),
                    totalBytes = (if (total > 0L) total else totalEst).coerceAtLeast(0L),
                    speedBps = speed.coerceAtLeast(0L),
                    percent = pct.coerceIn(0f, 100f),
                    exactTotalBytes = total.coerceAtLeast(0L),
                )
            }
        }
        // Fallback standard yt-dlp progress line: "[download]  45.2% of ~12.34MiB at  4.56MiB/s"
        val stdRegex = Regex("""(\d+(?:\.\d+)?)%\s+of\s+(~?)\s*(\d+(?:\.\d+)?)([KMG]?i?B)\s+at\s+(\d+(?:\.\d+)?)([KMG]?i?B)/s""")
        val m = stdRegex.find(line) ?: return null
        val pct = m.groupValues[1].toFloatOrNull() ?: 0f
        val isApprox = m.groupValues[2] == "~"
        val totalBytes = parseUnitBytes(m.groupValues[3].toDoubleOrNull() ?: 0.0, m.groupValues[4])
        val speedBps = parseUnitBytes(m.groupValues[5].toDoubleOrNull() ?: 0.0, m.groupValues[6])
        val dl = ((totalBytes * pct) / 100f).toLong()
        return YtdlpProgress(
            downloadedBytes = dl,
            totalBytes = totalBytes,
            speedBps = speedBps,
            percent = pct,
            exactTotalBytes = if (isApprox) 0L else totalBytes,
        )
    }

    private fun parseUnitBytes(value: Double, unit: String): Long {
        val mult = when (unit.uppercase()) {
            "GIB", "GB" -> 1024.0 * 1024.0 * 1024.0
            "MIB", "MB" -> 1024.0 * 1024.0
            "KIB", "KB" -> 1024.0
            else -> 1.0
        }
        return (value * mult).toLong().coerceAtLeast(0L)
    }

    fun cancel(processId: String): Boolean {
        processes[processId]?.let { it.destroyForcibly(); return true }
        return runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }.getOrDefault(false)
    }

    private fun parseDumpJson(
        url: String,
        jsonStr: String,
        playerClientArg: String? = null,
    ): YtdlpMediaInfo {
        val jsonLine = jsonStr.lines().firstOrNull { it.trim().startsWith("{") } ?: "{}"
        val obj = JSONObject(jsonLine)
        val extractorRaw = obj.optString("extractor_key", "")
            .ifBlank { obj.optString("extractor", "") }
        val platformLabel = formatPlatformLabel(extractorRaw, url)
        val title = obj.optString("title", "Video Media").ifBlank { "Video Media" }
        val uploader = obj.optString("uploader", "").ifBlank { obj.optString("channel", "") }
            .ifBlank { null }
        val duration = if (obj.has("duration") && !obj.isNull("duration")) obj.optLong("duration") else null
        val isPlaylist = obj.optString("_type") == "playlist"
        val entries = obj.optJSONArray("entries")
        val playlistCount = entries?.length() ?: 0
        val hasSubs = (obj.optJSONObject("subtitles")?.length() ?: 0) > 0 ||
            (obj.optJSONObject("automatic_captions")?.length() ?: 0) > 0

        // Group by (resolution_bucket, fps_tier) where fps_tier is 60/50 for >35fps, 0 for <=35fps
        val bucketSizes = mutableMapOf<Pair<Int, Int>, Long>()
        var bestAudioBytes = 0L
        val formats = obj.optJSONArray("formats")
        var bestPreviewUrl: String? = null
        var bestPreviewScore = -1
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val vcodec = f.optString("vcodec", "none")
                val acodec = f.optString("acodec", "none")
                val rawSz = f.optLong("filesize", 0L)
                    .takeIf { it > 0L }
                    ?: f.optLong("filesize_approx", 0L).takeIf { it > 0L }
                    ?: run {
                        val tbr = f.optDouble("tbr", 0.0)
                        if (tbr > 0.0 && (duration ?: 0L) > 0L) {
                            ((tbr * 1000.0 * (duration ?: 0L)) / 8.0).toLong()
                        } else {
                            0L
                        }
                    }
                if (vcodec.equals("none", ignoreCase = true) && !acodec.equals("none", ignoreCase = true)) {
                    if (rawSz > bestAudioBytes) bestAudioBytes = rawSz
                    continue
                }
                if (vcodec.equals("none", ignoreCase = true)) continue
                val h = f.optInt("height", 0)
                val w = f.optInt("width", 0)
                val fps = f.optDouble("fps", 0.0).toInt()
                val fpsTier = when {
                    fps >= 55 -> 60
                    fps > 35 -> fps
                    else -> 0
                }
                val effectiveH = if (w > 0 && h > w) w else h
                val hasAudio = !acodec.equals("none", ignoreCase = true)
                if (hasAudio) {
                    val fUrl = f.optString("url")
                    if (fUrl.startsWith("http://") || fUrl.startsWith("https://")) {
                        val ext = f.optString("ext", "").lowercase()
                        val mp4Bonus = if (ext == "mp4") 10_000 else 0
                        val heightScore = if (effectiveH in 240..720) effectiveH else (effectiveH.coerceAtMost(720) / 2)
                        val score = mp4Bonus + heightScore
                        if (score > bestPreviewScore) {
                            bestPreviewScore = score
                            bestPreviewUrl = fUrl
                        }
                    }
                }
                if (effectiveH >= 144) {
                    val bucket = when {
                        effectiveH >= 2000 -> 2160
                        effectiveH >= 1350 -> 1440
                        effectiveH >= 1000 -> 1080
                        effectiveH >= 680 -> 720
                        effectiveH >= 440 -> 480
                        effectiveH >= 320 -> 360
                        effectiveH >= 220 -> 240
                        else -> 144
                    }
                    val totalEst = if (rawSz > 0L) {
                        if (hasAudio) rawSz else rawSz + bestAudioBytes
                    } else {
                        0L
                    }
                    val key = bucket to fpsTier
                    val prev = bucketSizes[key] ?: 0L
                    if (totalEst > prev || key !in bucketSizes) {
                        bucketSizes[key] = maxOf(prev, totalEst)
                    }
                }
            }
        }
        val dur = duration ?: 0L
        if (bestAudioBytes == 0L && dur > 0L) {
            bestAudioBytes = (128_000L * dur) / 8L
        }

        val sortedBuckets = bucketSizes.keys.sortedWith(
            compareByDescending<Pair<Int, Int>> { it.first }.thenByDescending { it.second },
        )
        val highFpsHeights = sortedBuckets.filter { it.second > 0 }.map { it.first }.toSet()
        val bestSize = sortedBuckets.firstOrNull()?.let { bucketSizes[it] }?.takeIf { it > 0L }

        val options = mutableListOf<YtdlpFormatOption>()
        options.add(
            YtdlpFormatOption(
                id = "yt_best",
                label = "Best Video + Audio (MP4)",
                formatSelector = "bv*+ba/b",
                category = MediaCategory.VIDEO,
                estimatedSizeBytes = bestSize,
            ),
        )
        sortedBuckets.forEach { (h, fpsTier) ->
            val fpsSuffix = if (fpsTier > 0) "${fpsTier}fps" else ""
            val tag = when (h) {
                2160 -> "2160p$fpsSuffix 4K (MP4)"
                1440 -> "1440p$fpsSuffix 2K (MP4)"
                1080 -> "1080p$fpsSuffix Full HD (MP4)"
                720 -> "720p$fpsSuffix HD (MP4)"
                480 -> "480p$fpsSuffix SD (MP4)"
                else -> "${h}p$fpsSuffix (MP4)"
            }
            val selector = videoSelector(h, fpsTier, h in highFpsHeights)
            options.add(
                YtdlpFormatOption(
                    id = if (fpsTier > 0) "yt_${h}p_${fpsTier}" else "yt_${h}p",
                    label = tag,
                    formatSelector = selector,
                    category = MediaCategory.VIDEO,
                    estimatedSizeBytes = bucketSizes[h to fpsTier]?.takeIf { it > 0L },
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

        val nativeMedia = YtdlpCarouselParser.tryParseSocialCarouselOrPhoto(url, obj)
        val (previewStreams, previewHeaders, audioTracks) = YtdlpCarouselParser.extractPreviewStreams(obj)
        val preferredStream = previewStreams.firstOrNull { it.height in 480..1080 }
            ?: previewStreams.firstOrNull()
        val effectivePreviewUrl = preferredStream?.videoUrl ?: bestPreviewUrl
        val effectivePreviewAudioUrl = if (preferredStream != null) preferredStream.audioUrl else null
        val thumbnailUrl = obj.optString("thumbnail")
            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: nativeMedia?.thumbnailUrl
            ?: YtdlpCarouselParser.fallbackPlaylistThumbnail(obj)
        return YtdlpMediaInfo(
            sourceUrl = url,
            platformLabel = platformLabel,
            title = title,
            uploader = uploader,
            durationSec = duration,
            isPlaylist = isPlaylist,
            playlistCount = playlistCount,
            hasSubtitles = hasSubs,
            options = options,
            playerClientArg = playerClientArg,
            thumbnailUrl = thumbnailUrl,
            previewVideoUrl = effectivePreviewUrl,
            previewAudioUrl = effectivePreviewAudioUrl,
            previewQualities = previewStreams,
            previewHeaders = previewHeaders,
            previewAudioTracks = audioTracks,
            nativeMedia = nativeMedia,
        )
    }

    private fun formatPlatformLabel(extractor: String, url: String): String {
        val e = extractor.lowercase()
        val u = url.lowercase()
        return when {
            "youtube" in e || "youtu.be" in u || "youtube.com" in u -> "YouTube"
            "tiktok" in e || "tiktok.com" in u -> "TikTok"
            "instagram" in e || "instagram.com" in u -> "Instagram"
            "twitter" in e || "x.com" in u || "twitter.com" in u -> "X / Twitter"
            "facebook" in e || "facebook.com" in u || "fb.watch" in u -> "Facebook"
            "reddit" in e || "reddit.com" in u || "redd.it" in u -> "Reddit"
            "threads" in e || "threads.net" in u || "threads.com" in u -> "Threads"
            extractor.isNotBlank() -> extractor
            else -> "Web Media"
        }
    }

    suspend fun renderLivePhotoVideo(
        jobId: String,
        title: String,
        photos: List<Pair<String, List<HttpHeader>>>,
        audio: Pair<String, List<HttpHeader>>?,
        durationSec: Int,
        outputDir: File,
        loopContinuous: Boolean = false,
        onStatus: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        if (photos.isEmpty()) return@withContext Result.failure(IllegalArgumentException("No photos selected"))
        outputDir.mkdirs()
        val dur = durationSec.coerceIn(3, 60)
        val workDir = File(appContext.cacheDir, "livephoto_$jobId").apply { mkdirs() }

        runCatching {
            var downloadedTotal = 0L
            val totalSteps = (photos.size * 2) + (if (audio != null) 1 else 0) + 1
            var completedSteps = 0
            fun reportPhase() {
                val base = downloadedTotal.coerceAtLeast(1024L)
                val estTotal = ((base * totalSteps) / completedSteps.coerceAtLeast(1)).coerceAtLeast(base)
                onStatus(base, estTotal)
            }
            data class SlideInput(val rawPhoto: File, val motionClip: File?)

            val slides = mutableListOf<SlideInput>()
            photos.forEachIndexed { idx, (url, headers) ->
                val clipUrl = headers.firstOrNull { it.name.equals("X-Live-Clip-Url", ignoreCase = true) }?.value
                val reqHeaders = headers.filterNot { it.name.equals("X-Live-Clip-Url", ignoreCase = true) }
                val rawPhoto = File(workDir, "raw_${idx.toString().padStart(3, '0')}.img")
                downloadedTotal += downloadTempAsset(url, reqHeaders, rawPhoto)

                val clipFile = if (!clipUrl.isNullOrBlank()) {
                    val target = File(workDir, "clip_${idx.toString().padStart(3, '0')}.mp4")
                    runCatching {
                        downloadedTotal += downloadTempAsset(clipUrl, publicHeaders(reqHeaders), target)
                        target.takeIf { isValidMediaFile(it, minBytes = 4096L) }
                    }.getOrNull()
                } else {
                    null
                }
                completedSteps++
                reportPhase()
                slides.add(SlideInput(rawPhoto = rawPhoto, motionClip = clipFile))
            }

            val audioFile = if (audio != null) {
                val reqHeaders = audio.second.filterNot { it.name.equals("X-Live-Clip-Url", ignoreCase = true) }
                val target = File(workDir, "sound.mp3")
                val resAudio = runCatching {
                    downloadedTotal += downloadTempAsset(audio.first, reqHeaders, target)
                    target.takeIf { isValidMediaFile(it, minBytes = 1024L) }
                }.getOrNull()
                completedSteps++
                reportPhase()
                resAudio
            } else {
                null
            }

            // Compute even output dimensions matching first photo's aspect ratio (capped at 1080p)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(slides.first().rawPhoto.absolutePath, bounds)
            val rawW = bounds.outWidth.takeIf { it > 0 } ?: 1080
            val rawH = bounds.outHeight.takeIf { it > 0 } ?: 1920
            val maxW = if (rawW > rawH) 1920 else 1080
            val maxH = if (rawW > rawH) 1080 else 1920
            val scale = minOf(maxW.toDouble() / rawW, maxH.toDouble() / rawH, 1.0)
            val safeW = (((rawW * scale).toInt() / 2) * 2).coerceAtLeast(320)
            val safeH = (((rawH * scale).toInt() / 2) * 2).coerceAtLeast(320)

            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            if (!ffmpegBin.exists()) {
                throw IllegalStateException("Bundled FFmpeg binary not found")
            }
            val ffBase = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val ldPaths = listOf(
                File(ffBase, "ffmpeg/usr/lib").absolutePath,
                File(ffBase, "ffmpeg/lib").absolutePath,
                File(ffBase, "python/usr/lib").absolutePath,
                nativeDir,
            ).joinToString(":")

            // Render each slide into an identical-spec MP4 segment:
            // - Live Photo: play real motion clip -> hold final frame 1.0s -> repeat cycle until segDur
            // - Static photo: clean still frame without forced zoom
            val segDur = dur.toDouble() / slides.size.toDouble()
            val segDurStr = String.format(Locale.US, "%.3f", segDur.coerceAtLeast(0.5))
            val segFiles = mutableListOf<File>()

            slides.forEachIndexed { idx, slide ->
                val segOut = File(workDir, "seg_${idx.toString().padStart(3, '0')}.mp4")
                var renderedFromClip = false

                if (slide.motionClip != null) {
                    val baseVf = "scale=$safeW:$safeH:force_original_aspect_ratio=decrease," +
                        "pad=$safeW:$safeH:(ow-iw)/2:(oh-ih)/2:black,setsar=1,fps=30"
                    if (loopContinuous) {
                        val loopCmd = listOf(
                            ffmpegBin.absolutePath, "-y",
                            "-stream_loop", "-1",
                            "-i", slide.motionClip.absolutePath,
                            "-vf", "$baseVf,format=yuv420p",
                            "-t", segDurStr,
                            "-an",
                            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22", "-g", "30", "-pix_fmt", "yuv420p",
                            segOut.absolutePath,
                        )
                        val loopRes = runFfmpeg(jobId, loopCmd, ldPaths)
                        if (loopRes.first == 0 && segOut.exists() && segOut.length() > 0L) {
                            renderedFromClip = true
                        } else {
                            segOut.delete()
                        }
                    } else {
                        val cycleFile = File(workDir, "cycle_${idx.toString().padStart(3, '0')}.mp4")
                        val cycleCmd = listOf(
                            ffmpegBin.absolutePath, "-y",
                            "-i", slide.motionClip.absolutePath,
                            "-vf", "$baseVf,tpad=stop_mode=clone:stop_duration=1.0,format=yuv420p",
                            "-an",
                            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22", "-g", "30", "-pix_fmt", "yuv420p",
                            cycleFile.absolutePath,
                        )
                        val cycleRes = runFfmpeg(jobId, cycleCmd, ldPaths)
                        if (cycleRes.first == 0 && cycleFile.exists() && cycleFile.length() > 0L) {
                            val loopCmd = listOf(
                                ffmpegBin.absolutePath, "-y",
                                "-stream_loop", "-1",
                                "-i", cycleFile.absolutePath,
                                "-t", segDurStr,
                                "-an",
                                "-c:v", "copy",
                                segOut.absolutePath,
                            )
                            val loopRes = runFfmpeg(jobId, loopCmd, ldPaths)
                            if (loopRes.first == 0 && segOut.exists() && segOut.length() > 0L) {
                                renderedFromClip = true
                            } else {
                                segOut.delete()
                            }
                        } else {
                            cycleFile.delete()
                        }
                    }
                }

                if (!renderedFromClip) {
                    val normJpg = File(workDir, "norm_${idx.toString().padStart(3, '0')}.jpg")
                    normalizePhotoToJpeg(slide.rawPhoto, normJpg, safeW, safeH)
                    val photoCmd = listOf(
                        ffmpegBin.absolutePath, "-y",
                        "-loop", "1",
                        "-framerate", "30",
                        "-i", normJpg.absolutePath,
                        "-vf", "setsar=1,format=yuv420p",
                        "-t", segDurStr,
                        "-an",
                        "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22", "-g", "30", "-pix_fmt", "yuv420p",
                        segOut.absolutePath,
                    )
                    val (code, tail) = runFfmpeg(jobId, photoCmd, ldPaths)
                    if (code != 0 || !segOut.exists() || segOut.length() == 0L) {
                        throw IllegalStateException("FFmpeg slide render failed (code $code): $tail")
                    }
                }
                segFiles.add(segOut)
                completedSteps++
                reportPhase()
            }

            val safeTitle = title.replace(Regex("""[^\w\s.-]"""), "_")
                .trim()
                .take(80)
                .ifBlank { "tiktok_live_photo" }
            val outFile = File(outputDir, "${safeTitle}_${dur}s_live.mp4")

            val muxCmd = mutableListOf(ffmpegBin.absolutePath, "-y")
            if (segFiles.size == 1) {
                muxCmd.addAll(listOf("-i", segFiles[0].absolutePath))
            } else {
                val listFile = File(workDir, "segs.txt")
                listFile.writeText(
                    segFiles.joinToString("\n") { f ->
                        "file '${f.absolutePath.replace("'", "'\\''")}'"
                    },
                )
                muxCmd.addAll(listOf("-f", "concat", "-safe", "0", "-i", listFile.absolutePath))
            }

            if (audioFile != null) {
                muxCmd.addAll(
                    listOf(
                        "-stream_loop", "-1", "-i", audioFile.absolutePath,
                        "-map", "0:v:0", "-map", "1:a:0",
                        "-c:v", "copy",
                        "-c:a", "aac", "-b:a", "192k",
                    ),
                )
            } else {
                muxCmd.addAll(listOf("-c:v", "copy"))
            }
            muxCmd.addAll(listOf("-t", dur.toString(), "-movflags", "+faststart", outFile.absolutePath))

            val (muxCode, muxTail) = runFfmpeg(jobId, muxCmd, ldPaths)
            if (muxCode != 0 || !outFile.exists() || outFile.length() == 0L) {
                outFile.delete()
                throw IllegalStateException("FFmpeg mux failed (code $muxCode): $muxTail")
            }
            outFile
        }.also {
            workDir.deleteRecursively()
        }
    }

    private suspend fun muteVideo(jobId: String, rawFile: File, outFile: File) {
        val nativeDir = appContext.applicationInfo.nativeLibraryDir
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) throw IllegalStateException("Bundled FFmpeg binary not found")
        val ffBase = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val ldPaths = listOf(
            File(ffBase, "ffmpeg/usr/lib").absolutePath,
            File(ffBase, "ffmpeg/lib").absolutePath,
            File(ffBase, "python/usr/lib").absolutePath,
            nativeDir,
        ).joinToString(":")
        val cmd = buildList {
            addAll(listOf(ffmpegBin.absolutePath, "-y", "-i", rawFile.absolutePath))
            addAll(listOf("-map", "0:v:0", "-map", "0:s?", "-c", "copy", "-an"))
            if (outFile.extension.equals("mp4", true)) addAll(listOf("-movflags", "+faststart"))
            add(outFile.absolutePath)
        }
        val (code, tail) = runFfmpeg(jobId, cmd, ldPaths)
        if (code != 0 || !outFile.exists() || outFile.length() == 0L) {
            outFile.delete()
            throw IllegalStateException("FFmpeg mute failed (code $code): $tail")
        }
    }

    suspend fun downloadVideoMuted(
        jobId: String,
        filename: String,
        url: String,
        headers: List<HttpHeader>,
        outputDir: File,
        onStatus: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        outputDir.mkdirs()
        val workDir = File(appContext.cacheDir, "mute_$jobId").apply { mkdirs() }
        runCatching {
            val rawFile = File(workDir, "raw.mp4")
            val bytes = downloadTempAsset(url, headers, rawFile)
            onStatus(bytes, bytes)
            val cleanBase = filename.removeSuffix(".mp4").replace(Regex("""[^\w\s.-]"""), "_").trim().take(80).ifBlank { "video" }
            val outFile = File(outputDir, "${cleanBase}_muted.mp4")
            muteVideo(jobId, rawFile, outFile)
            outFile
        }.also {
            workDir.deleteRecursively()
        }
    }

    suspend fun downloadAudioFromVideo(
        jobId: String,
        filename: String,
        url: String,
        headers: List<HttpHeader>,
        outputDir: File,
        bitrateKbps: Int = 192,
        onStatus: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        outputDir.mkdirs()
        val safeBitrate = "${bitrateKbps.coerceIn(64, 320)}k"
        val workDir = File(appContext.cacheDir, "audio_$jobId").apply { mkdirs() }
        runCatching {
            val rawFile = File(workDir, "raw.mp4")
            val bytes = downloadTempAsset(url, headers, rawFile)
            onStatus(bytes, bytes)
            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            if (!ffmpegBin.exists()) throw IllegalStateException("Bundled FFmpeg binary not found")
            val ffBase = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val ldPaths = listOf(
                File(ffBase, "ffmpeg/usr/lib").absolutePath,
                File(ffBase, "ffmpeg/lib").absolutePath,
                File(ffBase, "python/usr/lib").absolutePath,
                nativeDir,
            ).joinToString(":")
            val cleanBase = filename
                .substringBeforeLast('.')
                .replace(Regex("""[^\w\s.-]"""), "_")
                .trim()
                .take(80)
                .ifBlank { "audio" }
            val mp3File = File(outputDir, "${cleanBase}_audio.mp3")
            val mp3Cmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", rawFile.absolutePath,
                "-vn", "-c:a", "libmp3lame", "-b:a", safeBitrate,
                mp3File.absolutePath,
            )
            val (mp3Code, mp3Tail) = runFfmpeg(jobId, mp3Cmd, ldPaths)
            if (mp3Code == 0 && mp3File.exists() && mp3File.length() > 0L) {
                return@runCatching mp3File
            }
            mp3File.delete()
            val m4aFile = File(outputDir, "${cleanBase}_audio.m4a")
            val m4aCmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", rawFile.absolutePath,
                "-vn", "-c:a", "aac", "-b:a", safeBitrate,
                m4aFile.absolutePath,
            )
            val (m4aCode, m4aTail) = runFfmpeg(jobId, m4aCmd, ldPaths)
            if (m4aCode != 0 || !m4aFile.exists() || m4aFile.length() == 0L) {
                m4aFile.delete()
                throw IllegalStateException("FFmpeg audio extract failed (mp3=$mp3Code, m4a=$m4aCode): $m4aTail | $mp3Tail")
            }
            m4aFile
        }.also {
            workDir.deleteRecursively()
        }
    }

    suspend fun mergeSniffedVideoAudio(
        jobId: String,
        filename: String,
        videoUrl: String,
        videoHeaders: List<HttpHeader>,
        audioUrl: String,
        audioHeaders: List<HttpHeader>,
        outputDir: File,
        onStatus: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        ensureInitialized().onFailure { return@withContext Result.failure(it) }
        outputDir.mkdirs()
        val workDir = File(appContext.cacheDir, "merge_$jobId").apply { mkdirs() }
        runCatching {
            val videoFile = File(workDir, "video.bin")
            val audioFile = File(workDir, "audio.bin")
            val videoBytes = downloadTempAsset(videoUrl, videoHeaders, videoFile)
            onStatus(videoBytes, (videoBytes * 12L) / 10L)
            val audioBytes = downloadTempAsset(audioUrl, audioHeaders, audioFile)
            val totalBytes = videoBytes + audioBytes
            onStatus(totalBytes, totalBytes)

            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            if (!ffmpegBin.exists()) throw IllegalStateException("Bundled FFmpeg binary not found")
            val ffBase = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val ldPaths = listOf(
                File(ffBase, "ffmpeg/usr/lib").absolutePath,
                File(ffBase, "ffmpeg/lib").absolutePath,
                File(ffBase, "python/usr/lib").absolutePath,
                nativeDir,
            ).joinToString(":")

            val cleanBase = filename
                .substringBeforeLast('.')
                .replace(Regex("""[^\w\s.-]"""), "_")
                .trim()
                .take(80)
                .ifBlank { "video" }
            val mp4File = File(outputDir, "$cleanBase.mp4")

            // 1. Fast lossless stream copy into MP4
            val copyCmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0",
                "-c", "copy",
                "-shortest",
                "-movflags", "+faststart",
                mp4File.absolutePath,
            )
            val (copyCode, copyTail) = runFfmpeg(jobId, copyCmd, ldPaths)
            if (copyCode == 0 && mp4File.exists() && mp4File.length() > 0L) {
                return@runCatching mp4File
            }
            mp4File.delete()

            // 2. Copy video stream, transcode audio to AAC (handles Opus/WebM audio into MP4)
            val aacCmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0",
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "192k",
                "-shortest",
                "-movflags", "+faststart",
                mp4File.absolutePath,
            )
            val (aacCode, aacTail) = runFfmpeg(jobId, aacCmd, ldPaths)
            if (aacCode == 0 && mp4File.exists() && mp4File.length() > 0L) {
                return@runCatching mp4File
            }
            mp4File.delete()

            // 3. Universal lossless fallback container (MKV accepts any codec combination)
            val mkvFile = File(outputDir, "$cleanBase.mkv")
            val mkvCmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0",
                "-c", "copy",
                "-shortest",
                mkvFile.absolutePath,
            )
            val (mkvCode, mkvTail) = runFfmpeg(jobId, mkvCmd, ldPaths)
            if (mkvCode != 0 || !mkvFile.exists() || mkvFile.length() == 0L) {
                mkvFile.delete()
                throw IllegalStateException("FFmpeg merge failed (copy=$copyCode, aac=$aacCode, mkv=$mkvCode): $mkvTail | $aacTail | $copyTail")
            }
            mkvFile
        }.also {
            workDir.deleteRecursively()
        }
    }

    private suspend fun runFfmpeg(jobId: String, cmd: List<String>, ldPaths: String): Pair<Int, String> {
        val context = currentCoroutineContext()
        context.ensureActive()
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = ldPaths
        val proc = pb.start()
        processes[jobId] = proc
        return try {
            context.ensureActive()
            val tail = ArrayDeque<String>()
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    context.ensureActive()
                    if (tail.size == 6) tail.removeFirst()
                    tail.addLast(line)
                }
            }
            proc.waitFor() to tail.joinToString(" | ")
        } finally {
            processes.remove(jobId, proc)
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    private fun isValidMediaFile(file: File, minBytes: Long): Boolean {
        if (!file.exists() || file.length() < minBytes) return false
        val head = ByteArray(16)
        val n = file.inputStream().use { it.read(head) }
        if (n <= 0) return false
        val firstNonWs = head.take(n).firstOrNull { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
        return firstNonWs != '<'.code.toByte()
    }

    private fun normalizePhotoToJpeg(src: File, dst: File, targetW: Int, targetH: Int) {
        val bmp = BitmapFactory.decodeFile(src.absolutePath)
            ?: throw IllegalStateException("Unable to decode photo image")
        val canvasBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(Color.BLACK)
            val scale = minOf(targetW.toFloat() / bmp.width, targetH.toFloat() / bmp.height)
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (targetW - drawW) / 2f
            val top = (targetH - drawH) / 2f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), paint)
            dst.outputStream().use { out ->
                canvasBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
        } finally {
            bmp.recycle()
            canvasBmp.recycle()
        }
    }

    private fun publicHeaders(headers: List<HttpHeader>) = headers.filter {
        it.name.lowercase() in setOf("user-agent", "accept", "accept-language", "referer", "origin")
    }

    private suspend fun downloadTempAsset(rawUrl: String, headers: List<HttpHeader>, dest: File): Long {
        val context = currentCoroutineContext()
        var url = URL(rawUrl)
        for (hop in 0..5) {
            context.ensureActive()
            require(url.protocol == "https" || url.protocol == "http")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
                )
                val allowed = if (hop == 0 && url.protocol == "https") headers else publicHeaders(headers)
                allowed.forEach { setRequestProperty(it.name, it.value) }
            }
            try {
                val status = conn.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val next = URL(url, conn.getHeaderField("Location") ?: error("Missing redirect URL"))
                    check(url.protocol != "https" || next.protocol == "https") { "Insecure redirect" }
                    url = next
                    continue
                }
                check(status in 200..299) { "HTTP $status downloading asset" }
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                    }
                }
                return dest.length()
            } finally {
                conn.disconnect()
            }
        }
        error("Too many redirects")
    }
}
