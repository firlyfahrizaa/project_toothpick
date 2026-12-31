package com.toothpick.downloader.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.ViewGroup
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.toothpick.downloader.hybrid.PreviewAudioTrack
import com.toothpick.downloader.hybrid.YtdlpMediaInfo
import com.toothpick.downloader.hybrid.assetPreviewAudioUrl
import com.toothpick.downloader.hybrid.assetPreviewUrl
import com.toothpick.downloader.hybrid.assetThumbnailUrl
import com.toothpick.downloader.hybrid.isCarouselItems
import com.toothpick.downloader.hybrid.isInternalAssetHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import uniffi.toothpick_core.HttpHeader
import uniffi.toothpick_core.MediaAsset
import uniffi.toothpick_core.MediaCategory
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class PreviewMediaType { PHOTO, VIDEO, AUDIO }

data class PreviewQualityOption(
    val label: String,
    val videoUrl: String,
    val audioUrl: String? = null,
    val headers: List<HttpHeader> = emptyList(),
    val audioHeaders: List<HttpHeader> = emptyList(),
)

data class PreviewSlide(
    val title: String,
    val type: PreviewMediaType,
    val mediaUrl: String,
    val audioUrl: String? = null,
    val thumbnailUrl: String? = null,
    val headers: List<HttpHeader> = emptyList(),
    val qualities: List<PreviewQualityOption> = emptyList(),
    val initialQualityIndex: Int = 0,
    val audioTracks: List<PreviewAudioTrack> = emptyList(),
)

data class PreviewPayload(
    val title: String,
    val slides: List<PreviewSlide>,
    val initialIndex: Int = 0,
)

private fun shortQualityLabel(raw: String): String {
    val trimmed = raw
        .replace(" (MP4)", "", ignoreCase = true)
        .replace(" MP4", "", ignoreCase = true)
        .replace("Video ", "", ignoreCase = true)
        .trim()
    return trimmed.ifBlank { raw }.take(24)
}

fun buildPreviewPayloadForAssets(
    title: String,
    assets: List<MediaAsset>,
    fallbackThumb: String? = null,
    targetAssetId: String? = null,
): PreviewPayload? {
    val videos = assets.filter { it.category == MediaCategory.VIDEO }
    val photos = assets.filter { it.category == MediaCategory.PHOTO }
    val audios = assets.filter { it.category == MediaCategory.AUDIO }
    val isCarousel = isCarouselItems(assets)

    // Non-carousel post with multiple quality variants of the SAME video (IG Reel, FB Video, X, TikTok, Threads, Reddit):
    // Combine all video qualities into ONE playable video slide with live quality switching!
    if (!isCarousel && videos.isNotEmpty() && photos.isEmpty()) {
        val redditDashAudio = audios.firstOrNull()?.url?.takeIf {
            videos.any { v -> "v.redd.it" in v.url.lowercase() }
        }
        val qualityOptions = videos.map { v ->
            val vUrl = assetPreviewUrl(v) ?: v.url
            val aUrl = assetPreviewAudioUrl(v) ?: redditDashAudio
            PreviewQualityOption(
                label = shortQualityLabel(v.qualityLabel),
                videoUrl = vUrl,
                audioUrl = aUrl,
                headers = sanitizePreviewHeaders(v.headers),
                audioHeaders = sanitizePreviewHeaders(audios.firstOrNull { it.url == aUrl }?.headers ?: v.headers),
            )
        }.distinctBy { it.videoUrl }

        val targetVideo = videos.firstOrNull { it.id == targetAssetId }
        val targetVideoIdx = targetVideo?.let { asset ->
            qualityOptions.indexOfFirst { it.videoUrl == (assetPreviewUrl(asset) ?: asset.url) }.takeIf { it >= 0 }
        }
        val initialQIdx = (targetVideoIdx ?: 0).coerceIn(0, (qualityOptions.size - 1).coerceAtLeast(0))
        val firstVid = targetVideo ?: videos.first()
        val videoSlide = PreviewSlide(
            title = title,
            type = PreviewMediaType.VIDEO,
            mediaUrl = qualityOptions[initialQIdx].videoUrl,
            audioUrl = qualityOptions[initialQIdx].audioUrl,
            thumbnailUrl = assetThumbnailUrl(firstVid) ?: fallbackThumb,
            headers = emptyList(), // Each variant owns its own request headers.
            qualities = qualityOptions,
            initialQualityIndex = initialQIdx,
        )

        val slides = mutableListOf(videoSlide)
        audios.forEach { a ->
            slides.add(
                PreviewSlide(
                    title = a.qualityLabel,
                    type = PreviewMediaType.AUDIO,
                    mediaUrl = a.url,
                    thumbnailUrl = assetThumbnailUrl(a) ?: fallbackThumb,
                    headers = sanitizePreviewHeaders(a.headers),
                ),
            )
        }
        val initialSlideIdx = if (targetAssetId != null && targetVideoIdx == null) {
            val audioPos = audios.indexOfFirst { it.id == targetAssetId }
            if (audioPos >= 0) 1 + audioPos else 0
        } else {
            0
        }
        return PreviewPayload(
            title = title,
            slides = slides,
            initialIndex = initialSlideIdx.coerceIn(0, slides.lastIndex),
        )
    }

    val slides = buildPreviewSlides(assets, fallbackThumb)
    if (slides.isEmpty()) return null
    val initialIdx = if (targetAssetId != null) {
        val playableAssets = assets.filter { it.category != MediaCategory.FILE }
        playableAssets.indexOfFirst { it.id == targetAssetId }.coerceAtLeast(0)
    } else {
        0
    }
    return PreviewPayload(
        title = title,
        slides = slides,
        initialIndex = initialIdx.coerceIn(0, slides.lastIndex),
    )
}

fun buildYtdlpPreviewPayload(info: YtdlpMediaInfo): PreviewPayload? {
    val streamHeaders = info.previewHeaders.filterNot { isInternalAssetHeader(it.name) }
    if (info.previewQualities.isNotEmpty()) {
        val qualityOptions = info.previewQualities.map { q ->
            PreviewQualityOption(
                label = q.label,
                videoUrl = q.videoUrl,
                audioUrl = q.audioUrl,
                headers = q.headers.filterNot { isInternalAssetHeader(it.name) },
                audioHeaders = q.audioHeaders.filterNot { isInternalAssetHeader(it.name) },
            )
        }
        val defaultIdx = info.previewQualities
            .indexOfFirst { it.videoUrl == info.previewVideoUrl }
            .takeIf { it >= 0 }
            ?: info.previewQualities.indexOfFirst { it.height in 480..1080 }.takeIf { it >= 0 }
            ?: 0
        val initial = qualityOptions[defaultIdx]
        return PreviewPayload(
            title = info.title,
            slides = listOf(
                PreviewSlide(
                    title = info.title,
                    type = PreviewMediaType.VIDEO,
                    mediaUrl = initial.videoUrl,
                    audioUrl = initial.audioUrl,
                    thumbnailUrl = info.thumbnailUrl,
                    headers = sanitizePreviewHeaders(streamHeaders),
                    qualities = qualityOptions,
                    initialQualityIndex = defaultIdx,
                    audioTracks = info.previewAudioTracks,
                ),
            ),
        )
    }
    val slide = when {
        !info.previewVideoUrl.isNullOrBlank() -> PreviewSlide(
            title = info.title,
            type = PreviewMediaType.VIDEO,
            mediaUrl = info.previewVideoUrl,
            audioUrl = info.previewAudioUrl,
            thumbnailUrl = info.thumbnailUrl,
            headers = streamHeaders,
            audioTracks = info.previewAudioTracks,
        )
        !info.thumbnailUrl.isNullOrBlank() -> PreviewSlide(
            title = info.title,
            type = PreviewMediaType.PHOTO,
            mediaUrl = info.thumbnailUrl,
            thumbnailUrl = info.thumbnailUrl,
            headers = sanitizePreviewHeaders(info.previewHeaders),
        )
        else -> null
    } ?: return null
    return PreviewPayload(title = info.title, slides = listOf(slide))
}

fun buildPreviewSlides(
    assets: List<MediaAsset>,
    fallbackThumb: String? = null,
): List<PreviewSlide> = assets.mapNotNull { asset ->
    val cleanHeaders = sanitizePreviewHeaders(asset.headers)
    val thumb = assetThumbnailUrl(asset) ?: fallbackThumb
    when (asset.category) {
        MediaCategory.PHOTO -> PreviewSlide(
            title = asset.qualityLabel,
            type = PreviewMediaType.PHOTO,
            mediaUrl = asset.url,
            thumbnailUrl = asset.url,
            headers = cleanHeaders,
        )
        MediaCategory.VIDEO -> {
            val vUrl = assetPreviewUrl(asset) ?: asset.url
            val aUrl = assetPreviewAudioUrl(asset)
            PreviewSlide(
                title = asset.qualityLabel,
                type = PreviewMediaType.VIDEO,
                mediaUrl = vUrl,
                audioUrl = aUrl,
                thumbnailUrl = thumb,
                headers = cleanHeaders,
                qualities = listOf(
                    PreviewQualityOption(
                        label = shortQualityLabel(asset.qualityLabel),
                        videoUrl = vUrl,
                        audioUrl = aUrl,
                    ),
                ),
            )
        }
        MediaCategory.AUDIO -> PreviewSlide(
            title = asset.qualityLabel,
            type = PreviewMediaType.AUDIO,
            mediaUrl = asset.url,
            thumbnailUrl = thumb,
            headers = cleanHeaders,
        )
        MediaCategory.FILE -> null
    }
}

fun sanitizePreviewHeaders(headers: List<HttpHeader>): List<HttpHeader> =
    headers.filterNot {
        isInternalAssetHeader(it.name) ||
            it.name.equals("Cookie", ignoreCase = true) ||
            it.name.equals("Authorization", ignoreCase = true)
    }

private val TRUSTED_MEDIA_COOKIE_DOMAINS = listOf(
    "tiktok.com",
    "tiktokcdn.com",
    "tiktokcdn-us.com",
    "tiktokcdn-eu.com",
    "tiktokv.com",
    "ibytedtos.com",
    "byteoversea.com",
    "cdninstagram.com",
    "instagram.com",
    "fbcdn.net",
    "facebook.com",
    "threads.net",
    "threads.com",
    "googlevideo.com",
    "youtube.com",
    "twimg.com",
    "x.com",
    "twitter.com",
    "redd.it",
    "reddit.com",
    "redditmedia.com",
)

private fun isTrustedMediaCookieUrl(mediaUrl: String): Boolean {
    if (!mediaUrl.startsWith("https://", ignoreCase = true)) return false
    val host = runCatching { URL(mediaUrl).host.orEmpty().lowercase() }.getOrDefault("")
    if (host.isEmpty()) return false
    return TRUSTED_MEDIA_COOKIE_DOMAINS.any { domain ->
        host == domain || host.endsWith(".$domain")
    }
}

private fun defaultPlatformReferer(mediaUrl: String): String? {
    val host = runCatching { URL(mediaUrl).host.orEmpty().lowercase() }.getOrDefault("")
    return when {
        "tiktok" in host || "byteoversea" in host || "ibytedtos" in host -> "https://www.tiktok.com/"
        "cdninstagram" in host || "instagram.com" in host -> "https://www.instagram.com/"
        "fbcdn.net" in host || "facebook.com" in host -> "https://www.facebook.com/"
        "threads.net" in host || "threads.com" in host -> "https://www.threads.net/"
        "twimg.com" in host || host == "x.com" || host.endsWith(".x.com") || "twitter.com" in host -> "https://x.com/"
        "redd.it" in host || "reddit" in host -> "https://www.reddit.com/"
        "googlevideo.com" in host || "youtube.com" in host -> "https://www.youtube.com/"
        else -> null
    }
}

/**
 * Builds ExoPlayer HTTP headers for a stream URL:
 * - Preserves per-stream CDN cookies (e.g. TikTok tt_chain_token) ONLY for HTTPS trusted media CDNs.
 * - Attaches canonical platform Referer when omitted so hotlink-protected CDNs never return HTTP 403.
 */
internal fun buildPlaybackHeaders(
    mediaUrl: String,
    slideHeaders: List<HttpHeader>,
    qualityHeaders: List<HttpHeader> = emptyList(),
): Pair<String, Map<String, String>> {
    val allowCookie = isTrustedMediaCookieUrl(mediaUrl)
    val merged = linkedMapOf<String, Pair<String, String>>()
    (slideHeaders + qualityHeaders).forEach { h ->
        if (isInternalAssetHeader(h.name)) return@forEach
        val lower = h.name.lowercase()
        if (lower !in setOf("user-agent", "referer", "origin", "accept", "accept-language", "cookie")) return@forEach
        if (h.value.any { it.code !in 32..126 }) return@forEach
        if (lower == "cookie" && !allowCookie) return@forEach
        if (h.value.isNotBlank()) {
            merged[lower] = h.name to h.value
        }
    }
    val ua = merged.remove("user-agent")?.second ?: PREVIEW_USER_AGENT
    if ("referer" !in merged) {
        defaultPlatformReferer(mediaUrl)?.let { ref ->
            merged["referer"] = "Referer" to ref
        }
    }
    val extra = merged.values.associate { it.first to it.second }
    return ua to extra
}

private const val PREVIEW_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

private val previewBitmapCache by lazy { LruCache<String, ImageBitmap>(32) }

@Composable
private fun rememberRemoteBitmap(url: String?, headers: List<HttpHeader>): Pair<ImageBitmap?, Boolean> {
    if (url.isNullOrBlank()) return null to false
    val cached = previewBitmapCache.get(url)
    if (cached != null) return cached to false

    val cleanHeaders = remember(headers) { sanitizePreviewHeaders(headers) }
    val state by produceState<Pair<ImageBitmap?, Boolean>>(initialValue = null to true, key1 = url) {
        val loaded = withContext(Dispatchers.IO) { fetchBitmap(url, cleanHeaders) }
        if (loaded != null) previewBitmapCache.put(url, loaded)
        value = loaded to false
    }
    return state
}

private fun fetchBitmap(rawUrl: String, headers: List<HttpHeader>): ImageBitmap? {
    return runCatching {
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", PREVIEW_USER_AGENT)
            headers.forEach { setRequestProperty(it.name, it.value) }
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return@runCatching null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim / sample > 1280) sample *= 2

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

@Composable
fun AssetThumbnailBox(
    asset: MediaAsset,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val thumbUrl = assetThumbnailUrl(asset)
    val (bitmap, _) = rememberRemoteBitmap(thumbUrl, asset.headers)
    val boxModifier = modifier
        .size(44.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }

    Box(
        modifier = boxModifier,
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = asset.qualityLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (asset.category == MediaCategory.VIDEO || asset.category == MediaCategory.AUDIO) {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.6f),
                    modifier = Modifier.size(22.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (asset.category == MediaCategory.AUDIO) {
                                Icons.Rounded.Audiotrack
                            } else {
                                Icons.Rounded.PlayArrow
                            },
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        } else {
            Icon(
                imageVector = when (asset.category) {
                    MediaCategory.VIDEO -> Icons.Rounded.VideoLibrary
                    MediaCategory.AUDIO -> Icons.Rounded.Audiotrack
                    MediaCategory.PHOTO -> Icons.Rounded.Image
                    MediaCategory.FILE -> Icons.Rounded.Visibility
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
fun MediaPreviewBanner(
    thumbnailUrl: String?,
    hasPlayableVideo: Boolean,
    photoCount: Int,
    videoCount: Int = if (hasPlayableVideo) 1 else 0,
    audioCount: Int = 0,
    headers: List<HttpHeader> = emptyList(),
    onOpenPreview: () -> Unit,
) {
    val (bitmap, loading) = rememberRemoteBitmap(thumbnailUrl, headers)
    if (thumbnailUrl.isNullOrBlank() && !hasPlayableVideo && audioCount == 0) return

    val totalVisual = photoCount + videoCount
    val label = when {
        photoCount > 0 && videoCount > 0 -> "Preview Carousel ($totalVisual)"
        videoCount > 1 -> "Preview ($videoCount Videos)"
        hasPlayableVideo -> "Preview Video"
        photoCount > 1 -> "Preview ($photoCount Photos)"
        photoCount == 1 -> "Preview Photo"
        audioCount > 0 -> "Preview Audio"
        else -> "Preview"
    }
    val icon = when {
        hasPlayableVideo && photoCount == 0 -> Icons.Rounded.PlayArrow
        audioCount > 0 && totalVisual == 0 -> Icons.Rounded.Audiotrack
        else -> Icons.Rounded.Visibility
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onOpenPreview),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "Content preview",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
        }

        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.62f),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = "Preview",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }
        }
    }
}

internal fun audioLanguageName(tag: String, locale: Locale): String {
    val language = tag.removeSuffix("-desc")
    val name = Locale.forLanguageTag(language).getDisplayName(locale).ifBlank { language }
    return if (tag.endsWith("-desc")) "$name (Audio description)" else name
}

// Signed URLs and track ordering change on refresh. Resolve the language against the new slide.
internal fun PreviewSlide.resolveAudioTrack(language: String?): PreviewAudioTrack? {
    if (audioTracks.size < 2 || language == null) return null
    return audioTracks.firstOrNull { it.language == language } ?: audioTracks.first()
}

@Composable
private fun PreviewAudioMenu(
    tracks: List<PreviewAudioTrack>,
    selected: PreviewAudioTrack?,
    onSelect: (String) -> Unit,
) {
    var expanded by remember(tracks) { mutableStateOf(false) }
    val locale = Locale.getDefault()
    val options = remember(tracks, locale) {
        tracks.map { it.language to audioLanguageName(it.language, locale) }.sortedBy { it.second }
    }
    val current = selected?.let { audioLanguageName(it.language, locale) } ?: "Default"
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Rounded.Language, contentDescription = "Switch audio track: $current", tint = Color.White)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 360.dp),
        ) {
            Text(
                "Audio track",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge,
            )
            options.forEach { (language, name) ->
                val checked = language == selected?.language
                DropdownMenuItem(
                    text = { Text(name, fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal) },
                    trailingIcon = {
                        if (checked) Icon(Icons.Rounded.Check, contentDescription = "Selected")
                    },
                    onClick = {
                        expanded = false
                        onSelect(language)
                    },
                )
            }
        }
    }
}

@Composable
fun MediaPreviewDialog(
    payload: PreviewPayload,
    onDismiss: () -> Unit,
    refreshVideo: (suspend () -> YtdlpMediaInfo?)? = null,
) {
    val maxIdx = (payload.slides.size - 1).coerceAtLeast(0)
    var index by remember(payload) { mutableIntStateOf(payload.initialIndex.coerceIn(0, maxIdx)) }
    val safeIndex = index.coerceIn(0, maxIdx)
    var refreshedSlide by remember(payload, safeIndex) { mutableStateOf<PreviewSlide?>(null) }
    var refreshAttempted by remember(payload) { mutableStateOf(false) }
    val currentSlide = refreshedSlide ?: payload.slides.getOrNull(safeIndex)
    val hasFooter = payload.slides.size > 1

    // Track active quality per slide so switching quality seamlessly updates playback in-place
    var selectedQualityIdx by remember(payload, safeIndex) {
        mutableIntStateOf(
            currentSlide?.initialQualityIndex?.coerceIn(
                0,
                ((currentSlide.qualities.size) - 1).coerceAtLeast(0),
            ) ?: 0,
        )
    }
    var failedQualityIndices by remember(payload, safeIndex) { mutableStateOf(emptySet<Int>()) }
    var qualityMenuExpanded by remember { mutableStateOf(false) }

    val activeQualities = currentSlide?.qualities.orEmpty()
    val safeQualityIdx = selectedQualityIdx.coerceIn(0, (activeQualities.size - 1).coerceAtLeast(0))
    val activeQuality = activeQualities.getOrNull(safeQualityIdx)
    val tracks = currentSlide?.audioTracks.orEmpty()
    var selectedLanguage by remember(payload, safeIndex) { mutableStateOf(tracks.firstOrNull()?.language) }
    val activeAudio = currentSlide?.resolveAudioTrack(selectedLanguage)
    val context = LocalContext.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            color = Color.Black,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = payload.title,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (currentSlide != null && hasFooter) {
                            Text(
                                text = currentSlide.title,
                                color = Color.White.copy(alpha = 0.72f),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (currentSlide?.type == PreviewMediaType.VIDEO && tracks.size > 1) {
                        PreviewAudioMenu(tracks, activeAudio) { language ->
                            selectedLanguage = language
                            failedQualityIndices = emptySet()
                        }
                    }

                    // Live quality switcher pill while playing video
                    if (currentSlide?.type == PreviewMediaType.VIDEO && activeQualities.size > 1 && activeQuality != null) {
                        Box {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Color.White.copy(alpha = 0.16f),
                                onClick = { qualityMenuExpanded = true },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.HighQuality,
                                        contentDescription = "Switch quality",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = activeQuality.label,
                                        modifier = Modifier.widthIn(max = 96.dp),
                                        overflow = TextOverflow.Ellipsis,
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                    Icon(
                                        imageVector = Icons.Rounded.ArrowDropDown,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = qualityMenuExpanded,
                                onDismissRequest = { qualityMenuExpanded = false },
                            ) {
                                activeQualities.forEachIndexed { qIdx, qOpt ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = qOpt.label,
                                                fontWeight = if (qIdx == safeQualityIdx) FontWeight.SemiBold else FontWeight.Normal,
                                            )
                                        },
                                        trailingIcon = if (qIdx == safeQualityIdx) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = "Selected",
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        onClick = {
                                            failedQualityIndices = emptySet()
                                            selectedQualityIdx = qIdx
                                            qualityMenuExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                    }

                    if (hasFooter) {
                        Text(
                            text = "${safeIndex + 1} / ${payload.slides.size}",
                            color = Color.White.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close preview", tint = Color.White)
                    }
                }

                PreviewBody(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    slide = currentSlide,
                    index = safeIndex,
                    count = payload.slides.size,
                    onNavigate = { index = it },
                ) {
                    if (currentSlide == null) {
                        Text("Preview unavailable", color = Color.White.copy(alpha = 0.7f))
                    } else {
                        key(safeIndex, currentSlide.type) {
                            when (currentSlide.type) {
                                PreviewMediaType.VIDEO -> {
                                    val playVideoUrl = activeQuality?.videoUrl ?: currentSlide.mediaUrl
                                    val defaultAudio = if (activeQuality == null) currentSlide.audioUrl else activeQuality.audioUrl
                                    SmoothMediaPlayer(
                                        mediaUrl = playVideoUrl,
                                        audioUrl = activeAudio?.url ?: defaultAudio,
                                        replaceEmbeddedAudio = activeAudio != null && defaultAudio == null,
                                        headers = currentSlide.headers,
                                        qualityHeaders = activeQuality?.headers.orEmpty(),
                                        audioHeaders = activeAudio?.headers ?: activeQuality?.audioHeaders.orEmpty(),
                                        onAudioFailure = if (activeAudio == null) null else ({
                                            val canFallBack = activeAudio.url != defaultAudio
                                            if (canFallBack) {
                                                selectedLanguage = tracks.firstOrNull { it.url == defaultAudio }?.language
                                                Toast.makeText(context, "Audio unavailable. Using default audio.", Toast.LENGTH_SHORT).show()
                                            }
                                            canFallBack
                                        }),
                                        onRefresh = {
                                            // A post-level refresh cannot reliably identify an individual carousel entry.
                                            if (refreshAttempted || refreshVideo == null ||
                                                payload.slides.count { it.type != PreviewMediaType.AUDIO } != 1
                                            ) {
                                                false
                                            } else {
                                                refreshAttempted = true
                                                val fresh = refreshVideo()?.let(::buildYtdlpPreviewPayload)
                                                    ?.slides?.singleOrNull()?.takeIf { it.type == PreviewMediaType.VIDEO }
                                                if (fresh == null || fresh == currentSlide) {
                                                    false
                                                } else {
                                                    refreshedSlide = fresh
                                                    selectedQualityIdx = fresh.qualities.indexOfFirst { it.label == activeQuality?.label }
                                                        .takeIf { it >= 0 } ?: fresh.initialQualityIndex
                                                    if (activeAudio != null && fresh.audioTracks.none { it.language == activeAudio.language }) {
                                                        Toast.makeText(context, "Audio track no longer available. Using default audio.", Toast.LENGTH_SHORT).show()
                                                    }
                                                    selectedLanguage = fresh.resolveAudioTrack(selectedLanguage)?.language
                                                        ?: fresh.audioTracks.firstOrNull()?.language
                                                    failedQualityIndices = emptySet()
                                                    true
                                                }
                                            }
                                        },
                                        isAudioOnly = false,
                                        artworkUrl = currentSlide.thumbnailUrl,
                                        onStreamErrorFallback = if (activeQualities.size > 1) {
                                            {
                                                val updatedFailed = failedQualityIndices + safeQualityIdx
                                                failedQualityIndices = updatedFailed
                                                val nextIdx = activeQualities.indices.firstOrNull { it !in updatedFailed }
                                                if (nextIdx != null) {
                                                    selectedQualityIdx = nextIdx
                                                    true
                                                } else {
                                                    false
                                                }
                                            }
                                        } else {
                                            null
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                PreviewMediaType.AUDIO -> {
                                    SmoothMediaPlayer(
                                        mediaUrl = currentSlide.mediaUrl,
                                        audioUrl = null,
                                        headers = currentSlide.headers,
                                        qualityHeaders = emptyList(),
                                        isAudioOnly = true,
                                        artworkUrl = currentSlide.thumbnailUrl,
                                        onStreamErrorFallback = null,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                PreviewMediaType.PHOTO -> {
                                    val (bitmap, loading) = rememberRemoteBitmap(
                                        currentSlide.mediaUrl,
                                        currentSlide.headers,
                                    )
                                    when {
                                        bitmap != null -> Image(
                                            bitmap = bitmap,
                                            contentDescription = currentSlide.title,
                                            contentScale = ContentScale.Fit,
                                            modifier = if (hasFooter) {
                                                Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height)
                                            } else Modifier.fillMaxSize(),
                                        )
                                        loading -> Box(Modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(color = Color.White)
                                        }
                                        else -> Text("Preview unavailable", color = Color.White.copy(alpha = 0.7f))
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

@Composable
private fun PreviewBody(
    modifier: Modifier,
    slide: PreviewSlide?,
    index: Int,
    count: Int,
    onNavigate: (Int) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    if (count <= 1) {
        Box(modifier.padding(bottom = 28.dp), contentAlignment = Alignment.Center, content = content)
        return
    }
    // Measure navigation first. A fitted photo and its arrows stay together in the safe viewport;
    // tall photos shrink to leave room for controls, while players still fill the available space.
    BoxWithConstraints(modifier) {
        val bottomGap = (maxHeight * 0.05f).coerceAtMost(40.dp)
        Column(
            modifier = Modifier.fillMaxSize().padding(bottom = bottomGap),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier.weight(1f, fill = slide?.type != PreviewMediaType.PHOTO).fillMaxWidth(),
                contentAlignment = Alignment.Center,
                content = content,
            )
            val kind = when (slide?.type) {
                PreviewMediaType.VIDEO -> "Video"
                PreviewMediaType.AUDIO -> "Audio"
                PreviewMediaType.PHOTO -> "Photo"
                null -> "Item"
            }
            Row(
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { onNavigate(index - 1) }, enabled = index > 0) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Previous", tint = if (index > 0) Color.White else Color.Gray)
                }
                Text(
                    text = "$kind ${index + 1} of $count",
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                )
                IconButton(onClick = { onNavigate(index + 1) }, enabled = index + 1 < count) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Next", tint = if (index + 1 < count) Color.White else Color.Gray)
                }
            }
        }
    }
}

internal fun shouldRefreshPreview(status: Int?): Boolean =
    status == 401 || status == 403 || status == 404 || status == 410

private val previewClient by lazy {
    OkHttpClient.Builder().followSslRedirects(false).readTimeout(15, TimeUnit.SECONDS).build()
}

@OptIn(UnstableApi::class)
private fun previewSourceFactory(url: String, shared: List<HttpHeader>, specific: List<HttpHeader>): DefaultMediaSourceFactory {
    val (agent, headers) = buildPlaybackHeaders(url, shared, specific)
    val cookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
    val target = url.toHttpUrlOrNull()
    // Evaluate credentials per network hop, not as defaults for redirects, HLS segments or DASH audio.
    val client = if (cookie != null && target?.isHttps == true) {
        previewClient.newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder().removeHeader("Cookie")
            if (request.url == target) builder.header("Cookie", cookie)
            chain.proceed(builder.build())
        }.build()
    } else previewClient
    val http = OkHttpDataSource.Factory(client).setUserAgent(agent)
    http.setDefaultRequestProperties(headers.filterKeys { !it.equals("Cookie", true) })
    return DefaultMediaSourceFactory(http)
}

@OptIn(UnstableApi::class)
@Composable
private fun SmoothMediaPlayer(
    mediaUrl: String,
    audioUrl: String?,
    headers: List<HttpHeader>,
    qualityHeaders: List<HttpHeader>,
    isAudioOnly: Boolean,
    artworkUrl: String?,
    onStreamErrorFallback: (() -> Boolean)?,
    audioHeaders: List<HttpHeader> = emptyList(),
    replaceEmbeddedAudio: Boolean = false,
    onAudioFailure: (() -> Boolean)? = null,
    onRefresh: (suspend () -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var isBuffering by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var dropPairedAudio by remember(mediaUrl, audioUrl) { mutableStateOf(false) }
    var retryToken by remember { mutableIntStateOf(0) }

    val cleanThumbHeaders = remember(headers) { sanitizePreviewHeaders(headers) }
    var failure by remember(mediaUrl, audioUrl, retryToken) { mutableStateOf<PlaybackException?>(null) }
    val mediaSourceFactory = remember(mediaUrl, headers, qualityHeaders) {
        previewSourceFactory(mediaUrl, headers, qualityHeaders)
    }
    val audioFactory = remember(audioUrl, headers, audioHeaders) {
        audioUrl?.takeIf { it.isNotBlank() }?.let { previewSourceFactory(it, sanitizePreviewHeaders(headers), audioHeaders) }
    }

    val exoPlayer = remember {
        ExoPlayer.Builder(context)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                playWhenReady = true
            }
    }

    val effectiveAudioUrl = if (dropPairedAudio) null else audioUrl

    // Seamlessly switch stream (and quality!) while preserving exact playback position & play/pause state
    LaunchedEffect(exoPlayer, mediaSourceFactory, audioFactory, mediaUrl, effectiveAudioUrl, replaceEmbeddedAudio, retryToken) {
        errorText = null
        isBuffering = true
        val hadMedia = exoPlayer.mediaItemCount > 0
        val resumePos = if (hadMedia) exoPlayer.currentPosition.coerceAtLeast(0L) else 0L
        val shouldPlay = if (hadMedia) exoPlayer.playWhenReady else true

        val source: MediaSource = if (!effectiveAudioUrl.isNullOrBlank() && audioFactory != null) {
            val videoSource = mediaSourceFactory.createMediaSource(MediaItem.fromUri(mediaUrl))
            val audioSource = audioFactory.createMediaSource(MediaItem.fromUri(effectiveAudioUrl))
            if (replaceEmbeddedAudio) {
                // Muxed qualities already contain sound. Never let it override the selected dub.
                MergingMediaSource(
                    FilteringMediaSource(videoSource, C.TRACK_TYPE_VIDEO),
                    FilteringMediaSource(audioSource, C.TRACK_TYPE_AUDIO),
                )
            } else {
                MergingMediaSource(videoSource, audioSource)
            }
        } else {
            mediaSourceFactory.createMediaSource(MediaItem.fromUri(mediaUrl))
        }
        exoPlayer.setMediaSource(source, resumePos)
        exoPlayer.playWhenReady = shouldPlay
        exoPlayer.prepare()
    }

    DisposableEffect(exoPlayer) {
        onDispose {
            exoPlayer.release()
        }
    }

    LaunchedEffect(failure, mediaUrl, audioUrl, retryToken) {
        val error = failure ?: return@LaunchedEffect
        val http = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        val status = http?.responseCode
        if (shouldRefreshPreview(status) && onRefresh != null) {
            isBuffering = true
            val refreshed = try {
                onRefresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (refreshed) {
                failure = null
                retryToken++
                return@LaunchedEffect
            }
        }
        failure = null
        if (status != 429 && !effectiveAudioUrl.isNullOrBlank() && (http == null || http.dataSpec.uri.toString() == effectiveAudioUrl)) {
            if (onAudioFailure == null) {
                dropPairedAudio = true
            } else if (!onAudioFailure()) {
                isBuffering = false
                errorText = "Audio unavailable. Try another audio track or quality."
            }
        } else if (status == 429 || onStreamErrorFallback?.invoke() != true) {
            isBuffering = false
            errorText = when (status) {
                401, 403 -> "Preview access denied (HTTP $status). Check sign-in or reopen the link."
                404, 410 -> "Preview unavailable (HTTP $status). Check the original link again."
                429 -> "Too many requests (HTTP 429). Try again later."
                null -> "Playback failed (${error.errorCodeName})"
                else -> "Preview failed (HTTP $status)"
            }
        }
    }

    DisposableEffect(exoPlayer, mediaUrl, effectiveAudioUrl, retryToken) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onPlayerError(error: PlaybackException) {
                failure = error
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (isAudioOnly) {
            val (artBitmap, _) = rememberRemoteBitmap(artworkUrl, cleanThumbHeaders)
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(200.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.White.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (artBitmap != null) {
                        Image(
                            bitmap = artBitmap,
                            contentDescription = "Audio cover",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Audiotrack,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(64.dp),
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = true
                            controllerShowTimeoutMs = 0
                            controllerHideOnTouch = false
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                        }
                    },
                    update = { view ->
                        if (view.player !== exoPlayer) {
                            view.player = exoPlayer
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(104.dp),
                )
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = true
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        controllerAutoShow = true
                        controllerShowTimeoutMs = 3000
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                update = { view ->
                    if (view.player !== exoPlayer) {
                        view.player = exoPlayer
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 12.dp),
            )
        }
        if (isBuffering && errorText == null) {
            CircularProgressIndicator(color = Color.White)
        }
        errorText?.let { msg ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = msg,
                        color = Color.White.copy(alpha = 0.92f),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color.White.copy(alpha = 0.18f),
                        onClick = { dropPairedAudio = false; retryToken++ },
                    ) {
                        Text(
                            text = "Retry",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}
