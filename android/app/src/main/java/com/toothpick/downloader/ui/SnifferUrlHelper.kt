package com.toothpick.downloader.ui

import uniffi.toothpick_core.HttpHeader
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

enum class SniffedTrackKind {
    VIDEO_WITH_AUDIO,
    VIDEO_ONLY,
    AUDIO_ONLY,
    STREAM_PLAYLIST,
    FILE,
}

enum class SnifferDownloadMode {
    VIDEO_WITH_AUDIO,
    VIDEO_ONLY,
    AUDIO_ONLY,
}

data class SniffedManifestInfo(
    val heights: List<Int>,
    val hasAudio: Boolean,
)

data class SniffedResource(
    val url: String,
    val label: String,
    val isStreamPlaylist: Boolean,
    val isAudio: Boolean = false,
    val suggestedFilename: String? = null,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookie: String? = null,
    val pageUrl: String? = null,
    val trackKind: SniffedTrackKind = when {
        isStreamPlaylist -> SniffedTrackKind.STREAM_PLAYLIST
        isAudio -> SniffedTrackKind.AUDIO_ONLY
        else -> SniffedTrackKind.VIDEO_WITH_AUDIO
    },
    val height: Int? = null,
    val bitrateKbps: Int? = null,
    val codecLabel: String? = null,
    val probed: Boolean = false,
    val manifestHeights: List<Int> = emptyList(),
    val manifestHasAudio: Boolean? = null,
) {
    fun toHeaders(): List<HttpHeader> = buildList {
        if (!referer.isNullOrBlank()) add(HttpHeader("Referer", referer))
        if (!userAgent.isNullOrBlank()) add(HttpHeader("User-Agent", userAgent))
        if (!cookie.isNullOrBlank()) add(HttpHeader("Cookie", cookie))
    }
}

data class SniffedQualityChoice(
    val id: String,
    val label: String,
    val detail: String,
    val mode: SnifferDownloadMode,
    val primary: SniffedResource,
    val pairedAudio: SniffedResource? = null,
    val maxHeight: Int? = null,
    val audioFormat: String? = null,
    val audioBitrateKbps: Int? = null,
    val hasSound: Boolean,
    val soundSummary: String,
)

data class SniffedDownloadSelection(
    val primary: SniffedResource,
    val mode: SnifferDownloadMode,
    val qualityLabel: String? = null,
    val maxHeight: Int? = null,
    val pairedAudio: SniffedResource? = null,
    val audioFormat: String? = null,
    val audioBitrateKbps: Int? = null,
)

sealed interface SnifferNavAction {
    data object Allow : SnifferNavAction
    data class LoadFallback(val url: String) : SnifferNavAction
    data object Block : SnifferNavAction
}

object SnifferUrlHelper {

    private val MEDIA_EXT_REGEX = Regex(
        """\.(mp4|m3u8|mpd|webm|mkv|mov|mp3|m4a|aac|ogg|opus|flac|wav|pdf|zip|apk|7z|rar)(?:[?#&/]|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val STATIC_NON_MEDIA_EXT_REGEX = Regex(
        """\.(js|mjs|css|map|svg|woff2?|ttf|otf|eot|ico|png|jpe?g|webp|gif|avif|bmp|json|html?|xml|txt|wasm)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
    private val STREAM_EXTS = setOf("m3u8", "mpd")
    private val FILE_EXTS = setOf("pdf", "zip", "apk", "7z", "rar")

    private val CHUNK_QUERY_KEYS = setOf("bytestart", "byteend")
    private val GOOGLEVIDEO_CHUNK_KEYS = setOf("range", "rn", "rbuf")

    private val DIM_REGEX = Regex("""(?<!\d)(\d{3,4})x(\d{3,4})(?!\d)""", RegexOption.IGNORE_CASE)
    private val HEIGHT_TOKEN_REGEX = Regex(
        """(?:^|[^0-9])(2160|1440|1080|720|540|480|360|240|144)p?(?:[^0-9]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val BITRATE_TOKEN_REGEX = Regex(
        """(?:^|[^0-9])(320|256|192|160|128|96|64|48)k(?:bps)?(?:[^a-z0-9]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val REDDIT_DASH_VIDEO_REGEX = Regex("""dash_(\d{3,4})\.mp4""", RegexOption.IGNORE_CASE)
    private val REDDIT_DASH_AUDIO_REGEX = Regex("""dash_audio(?:_(\d{2,3}))?\.mp4""", RegexOption.IGNORE_CASE)

    // Standard YouTube/GoogleVideo itag mappings
    private val GV_MUXED_ITAGS = mapOf(
        18 to 360,
        22 to 720,
        37 to 1080,
        38 to 2160,
        43 to 360,
    )
    private val GV_VIDEO_ONLY_ITAGS = mapOf(
        160 to 144, 278 to 144, 394 to 144,
        133 to 240, 242 to 240, 395 to 240,
        134 to 360, 243 to 360, 396 to 360,
        135 to 480, 244 to 480, 397 to 480,
        136 to 720, 247 to 720, 298 to 720, 302 to 720, 398 to 720,
        137 to 1080, 248 to 1080, 299 to 1080, 303 to 1080, 399 to 1080,
        271 to 1440, 308 to 1440, 400 to 1440,
        313 to 2160, 315 to 2160, 401 to 2160,
    )
    private val GV_AUDIO_ONLY_ITAGS = mapOf(
        599 to 32,
        600 to 35,
        139 to 48,
        249 to 50,
        250 to 70,
        140 to 128,
        251 to 160,
        141 to 256,
    )

    /**
     * Prevents WebView from crashing with net::ERR_UNKNOWN_URL_SCHEME on intent:// or custom app
     * deep-link redirects (e.g. Instagram applink, Facebook fb://, TikTok snssdk://).
     */
    fun resolveNavigationOverride(rawUrl: String?): SnifferNavAction {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return SnifferNavAction.Block
        val lower = url.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return SnifferNavAction.Allow
        }
        if (lower == "about:blank" || lower.startsWith("javascript:")) {
            return SnifferNavAction.Allow
        }
        if (lower.startsWith("intent://")) {
            extractIntentFallbackUrl(url)?.let { fallback ->
                return SnifferNavAction.LoadFallback(fallback)
            }
            rewriteKnownAppLinkIntent(url)?.let { webUrl ->
                return SnifferNavAction.LoadFallback(webUrl)
            }
            return SnifferNavAction.Block
        }
        // Block external app deep-links (instagram://, fb://, tiktok://, market://, etc.)
        return SnifferNavAction.Block
    }

    private fun extractIntentFallbackUrl(intentUrl: String): String? {
        val marker = "S.browser_fallback_url="
        val idx = intentUrl.indexOf(marker)
        if (idx < 0) return null
        val start = idx + marker.length
        val end = intentUrl.indexOf(';', start).takeIf { it >= 0 } ?: intentUrl.length
        val encoded = intentUrl.substring(start, end)
        val decoded = runCatching {
            URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
        }.getOrDefault(encoded).trim()
        val lower = decoded.lowercase(Locale.ROOT)
        return decoded.takeIf { lower.startsWith("http://") || lower.startsWith("https://") }
    }

    private fun rewriteKnownAppLinkIntent(intentUrl: String): String? {
        val body = intentUrl.removePrefix("intent://").substringBefore("#Intent;")
        if (body.isBlank()) return null
        val lower = body.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("applink.instagram.com/") ->
                "https://www.instagram.com/" + body.substring("applink.instagram.com/".length)
            lower.startsWith("www.instagram.com/") || lower.startsWith("instagram.com/") ->
                "https://$body"
            lower.startsWith("m.facebook.com/") || lower.startsWith("www.facebook.com/") ->
                "https://$body"
            lower.startsWith("www.tiktok.com/") || lower.startsWith("m.tiktok.com/") ->
                "https://$body"
            else -> null
        }
    }

    /**
     * Strips MSE/DASH byte-range chunk parameters (such as Meta CDN's bytestart/byteend) so the
     * downloader fetches the full media file and multiple chunks deduplicate into one entry.
     */
    fun normalizeMediaUrl(rawUrl: String): String {
        val qIdx = rawUrl.indexOf('?')
        if (qIdx < 0) return rawUrl
        val base = rawUrl.substring(0, qIdx)
        val queryAndFrag = rawUrl.substring(qIdx + 1)
        val fragIdx = queryAndFrag.indexOf('#')
        val query = if (fragIdx >= 0) queryAndFrag.substring(0, fragIdx) else queryAndFrag
        if (query.isBlank()) return base

        val host = runCatching { URI(rawUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val stripKeys = if ("googlevideo.com" in host) {
            CHUNK_QUERY_KEYS + GOOGLEVIDEO_CHUNK_KEYS
        } else {
            CHUNK_QUERY_KEYS
        }

        val kept = query.split('&').filter { pair ->
            val key = pair.substringBefore('=').lowercase(Locale.ROOT)
            key.isNotEmpty() && key !in stripKeys
        }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    fun inspectSniffedRequest(
        rawUrl: String?,
        acceptHeader: String?,
        pageTitle: String?,
        pageUrl: String?,
        refererHeader: String?,
        userAgent: String?,
        cookie: String?,
    ): SniffedResource? {
        val url = rawUrl?.trim().orEmpty()
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null

        val pathOnly = url.substringBefore('?').substringBefore('#')
        if (STATIC_NON_MEDIA_EXT_REGEX.containsMatchIn(pathOnly)) return null
        if ("/generate_204" in lower || "/analytics" in lower || "/logging" in lower || "/beacon" in lower) {
            return null
        }

        val hadByteRangeChunk = "bytestart=" in lower || "byteend=" in lower
        val normalizedUrl = normalizeMediaUrl(url)
        val normLower = normalizedUrl.lowercase(Locale.ROOT)
        val extMatch = MEDIA_EXT_REGEX.find(normalizedUrl)
        val matchedExt = extMatch?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
        val accept = acceptHeader.orEmpty().lowercase(Locale.ROOT)

        val isKnownMediaCdn = ("googlevideo.com/videoplayback" in normLower) ||
            (("fbcdn.net" in normLower || "cdninstagram.com" in normLower) &&
                (".mp4" in normLower || "efg=" in normLower || "mime_type=video" in normLower || "mime_type=audio" in normLower))

        val looksMedia = matchedExt != null ||
            accept.contains("video/") ||
            accept.contains("audio/") ||
            ".m3u8" in normLower ||
            ".mpd" in normLower ||
            isKnownMediaCdn

        if (!looksMedia) return null

        val track = classifyTrack(
            originalUrl = normalizedUrl,
            normLower = normLower,
            ext = matchedExt,
            accept = accept,
            hadByteRangeChunk = hadByteRangeChunk,
        )
        val isAudio = track.kind == SniffedTrackKind.AUDIO_ONLY
        val isStream = track.kind == SniffedTrackKind.STREAM_PLAYLIST

        val effectiveExt = when {
            matchedExt != null -> if (matchedExt == "mp4" && isAudio) "m4a" else matchedExt
            ".m3u8" in normLower -> "m3u8"
            ".mpd" in normLower -> "mpd"
            isAudio -> if ("mime=audio%2fwebm" in normLower || "mime=audio/webm" in normLower) "webm" else "m4a"
            else -> "mp4"
        }
        val codecLabel = when (effectiveExt) {
            "m3u8" -> "HLS"
            "mpd" -> "DASH"
            else -> effectiveExt.uppercase(Locale.ROOT)
        }
        val label = formatResourceLabel(
            trackKind = track.kind,
            codecLabel = codecLabel,
            height = track.height,
            bitrateKbps = track.bitrateKbps,
        )

        val suggestedFilename = buildSuggestedFilename(pageTitle, normalizedUrl, effectiveExt, isAudio)
        val effectiveReferer = refererHeader?.takeIf { it.isNotBlank() } ?: pageUrl?.takeIf { it.isNotBlank() }

        return SniffedResource(
            url = normalizedUrl,
            label = label,
            isStreamPlaylist = isStream,
            isAudio = isAudio,
            suggestedFilename = suggestedFilename,
            referer = effectiveReferer,
            userAgent = userAgent,
            cookie = cookie,
            pageUrl = pageUrl?.takeIf { it.isNotBlank() },
            trackKind = track.kind,
            height = track.height,
            bitrateKbps = track.bitrateKbps,
            codecLabel = codecLabel,
        )
    }

    fun formatResourceLabel(
        trackKind: SniffedTrackKind,
        codecLabel: String?,
        height: Int?,
        bitrateKbps: Int?,
    ): String {
        val fmt = codecLabel?.ifBlank { null } ?: "MP4"
        return when (trackKind) {
            SniffedTrackKind.STREAM_PLAYLIST -> {
                val res = height?.let { " · ${it}p" }.orEmpty()
                if (fmt == "DASH") "DASH Stream (MPD)$res" else "HLS Stream (M3U8)$res"
            }
            SniffedTrackKind.AUDIO_ONLY -> {
                val br = bitrateKbps?.let { " · $it kbps" }.orEmpty()
                "$fmt Audio$br"
            }
            SniffedTrackKind.VIDEO_ONLY -> {
                val res = height?.let { "${it}p " }.orEmpty()
                "${res}$fmt Video Only"
            }
            SniffedTrackKind.VIDEO_WITH_AUDIO -> {
                val res = height?.let { "${it}p " }.orEmpty()
                "${res}$fmt Video"
            }
            SniffedTrackKind.FILE -> "$fmt File"
        }
    }

    fun formatHeightLabel(height: Int?): String = when (height) {
        null -> "Original Quality"
        in 2000..Int.MAX_VALUE -> "${height}p 4K"
        in 1350..1999 -> "${height}p 2K"
        in 1000..1349 -> "${height}p Full HD"
        in 680..999 -> "${height}p HD"
        in 440..679 -> "${height}p SD"
        else -> "${height}p"
    }

    fun bucketStandardHeight(rawHeight: Int): Int = when {
        rawHeight >= 2000 -> 2160
        rawHeight >= 1350 -> 1440
        rawHeight >= 1000 -> 1080
        rawHeight >= 680 -> 720
        rawHeight >= 500 -> 540
        rawHeight >= 440 -> 480
        rawHeight >= 320 -> 360
        rawHeight >= 220 -> 240
        else -> 144
    }

    fun parseHlsMasterPlaylist(content: String): SniffedManifestInfo {
        val heights = mutableSetOf<Int>()
        var hasExplicitAudioMedia = false
        var sawStreamInf = false
        var sawStreamWithAudioOrUnknownCodec = false

        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) {
                if (line.contains("TYPE=AUDIO", ignoreCase = true)) {
                    hasExplicitAudioMedia = true
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                sawStreamInf = true
                val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(line)
                if (resMatch != null) {
                    val w = resMatch.groupValues[1].toIntOrNull() ?: 0
                    val h = resMatch.groupValues[2].toIntOrNull() ?: 0
                    val shortSide = if (w > 0 && h > w) w else h
                    if (shortSide >= 144) {
                        heights.add(bucketStandardHeight(shortSide))
                    }
                }
                val codecsMatch = Regex("""CODECS="([^"]+)"""", RegexOption.IGNORE_CASE).find(line)
                val codecs = codecsMatch?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
                if (codecs == null ||
                    "mp4a" in codecs || "aac" in codecs || "opus" in codecs ||
                    "ac-3" in codecs || "ec-3" in codecs || "mp3" in codecs ||
                    line.contains("AUDIO=", ignoreCase = true)
                ) {
                    sawStreamWithAudioOrUnknownCodec = true
                }
            }
        }
        val hasAudio = hasExplicitAudioMedia || !sawStreamInf || sawStreamWithAudioOrUnknownCodec
        return SniffedManifestInfo(
            heights = heights.sortedDescending(),
            hasAudio = hasAudio,
        )
    }

    fun parseDashMpdManifest(content: String): SniffedManifestInfo {
        val heights = mutableSetOf<Int>()
        val repRegex = Regex("""<Representation\b[^>]*>""", RegexOption.IGNORE_CASE)
        val heightAttr = Regex("""\bheight="(\d+)"""", RegexOption.IGNORE_CASE)
        val widthAttr = Regex("""\bwidth="(\d+)"""", RegexOption.IGNORE_CASE)

        repRegex.findAll(content).forEach { m ->
            val tag = m.value
            val h = heightAttr.find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val w = widthAttr.find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val shortSide = if (w > 0 && h > w) w else h
            if (shortSide >= 144) {
                heights.add(bucketStandardHeight(shortSide))
            }
        }

        val lower = content.lowercase(Locale.ROOT)
        val hasAudio = "mimetype=\"audio/" in lower ||
            "contenttype=\"audio\"" in lower ||
            "mp4a." in lower ||
            "opus" in lower

        return SniffedManifestInfo(
            heights = heights.sortedDescending(),
            hasAudio = hasAudio,
        )
    }

    fun findBestPairedAudio(
        video: SniffedResource,
        allSniffed: List<SniffedResource>,
    ): SniffedResource? {
        val audioItems = allSniffed.filter { it.trackKind == SniffedTrackKind.AUDIO_ONLY }
        if (audioItems.isEmpty()) return null
        val samePage = if (!video.pageUrl.isNullOrBlank()) {
            audioItems.filter { it.pageUrl == video.pageUrl }
        } else {
            emptyList()
        }
        val videoHost = hostOf(video.url)
        val sameHost = if (videoHost.isNotBlank()) {
            audioItems.filter { hostOf(it.url) == videoHost }
        } else {
            emptyList()
        }
        val pool = when {
            samePage.isNotEmpty() -> samePage
            sameHost.isNotEmpty() -> sameHost
            else -> audioItems
        }
        return pool.maxByOrNull { it.bitrateKbps ?: 0 }
    }

    fun relatedVideoVariants(
        selected: SniffedResource,
        allSniffed: List<SniffedResource>,
    ): List<SniffedResource> {
        if (selected.trackKind == SniffedTrackKind.STREAM_PLAYLIST ||
            selected.trackKind == SniffedTrackKind.AUDIO_ONLY ||
            selected.trackKind == SniffedTrackKind.FILE
        ) {
            return listOf(selected)
        }
        val videos = allSniffed.filter {
            it.trackKind == SniffedTrackKind.VIDEO_WITH_AUDIO || it.trackKind == SniffedTrackKind.VIDEO_ONLY
        }
        val samePage = if (!selected.pageUrl.isNullOrBlank()) {
            videos.filter { it.pageUrl == selected.pageUrl }
        } else {
            emptyList()
        }
        val pool = (if (samePage.isNotEmpty()) samePage else listOf(selected))
            .let { list -> if (list.any { it.url == selected.url }) list else listOf(selected) + list }
            .distinctBy { it.url }

        return pool.sortedWith(
            compareByDescending<SniffedResource> { it.height ?: 0 }
                .thenByDescending { it.trackKind == SniffedTrackKind.VIDEO_WITH_AUDIO },
        )
    }

    fun relatedAudioTracks(
        selected: SniffedResource,
        allSniffed: List<SniffedResource>,
    ): List<SniffedResource> {
        val audioItems = allSniffed.filter { it.trackKind == SniffedTrackKind.AUDIO_ONLY }
        if (audioItems.isEmpty()) return emptyList()
        val samePage = if (!selected.pageUrl.isNullOrBlank()) {
            audioItems.filter { it.pageUrl == selected.pageUrl }
        } else {
            emptyList()
        }
        val pool = when {
            selected.trackKind == SniffedTrackKind.AUDIO_ONLY && samePage.isEmpty() -> listOf(selected)
            samePage.isNotEmpty() -> samePage
            else -> audioItems
        }
        return pool.distinctBy { it.url }.sortedByDescending { it.bitrateKbps ?: 0 }
    }

    fun availableModesFor(
        selected: SniffedResource,
        allSniffed: List<SniffedResource>,
    ): Set<SnifferDownloadMode> = when (selected.trackKind) {
        SniffedTrackKind.FILE -> emptySet()
        SniffedTrackKind.AUDIO_ONLY -> setOf(SnifferDownloadMode.AUDIO_ONLY)
        SniffedTrackKind.STREAM_PLAYLIST -> {
            if (selected.manifestHasAudio == false) {
                setOf(SnifferDownloadMode.VIDEO_ONLY)
            } else {
                setOf(
                    SnifferDownloadMode.VIDEO_WITH_AUDIO,
                    SnifferDownloadMode.VIDEO_ONLY,
                    SnifferDownloadMode.AUDIO_ONLY,
                )
            }
        }
        SniffedTrackKind.VIDEO_WITH_AUDIO -> setOf(
            SnifferDownloadMode.VIDEO_WITH_AUDIO,
            SnifferDownloadMode.VIDEO_ONLY,
            SnifferDownloadMode.AUDIO_ONLY,
        )
        SniffedTrackKind.VIDEO_ONLY -> {
            val hasPairedAudio = findBestPairedAudio(selected, allSniffed) != null
            if (hasPairedAudio) {
                setOf(
                    SnifferDownloadMode.VIDEO_WITH_AUDIO,
                    SnifferDownloadMode.VIDEO_ONLY,
                    SnifferDownloadMode.AUDIO_ONLY,
                )
            } else {
                setOf(SnifferDownloadMode.VIDEO_ONLY)
            }
        }
    }

    fun defaultModeFor(
        selected: SniffedResource,
        allSniffed: List<SniffedResource>,
    ): SnifferDownloadMode {
        val modes = availableModesFor(selected, allSniffed)
        return when {
            SnifferDownloadMode.VIDEO_WITH_AUDIO in modes -> SnifferDownloadMode.VIDEO_WITH_AUDIO
            SnifferDownloadMode.VIDEO_ONLY in modes -> SnifferDownloadMode.VIDEO_ONLY
            else -> SnifferDownloadMode.AUDIO_ONLY
        }
    }

    fun buildQualityChoices(
        selected: SniffedResource,
        allSniffed: List<SniffedResource>,
        mode: SnifferDownloadMode,
    ): List<SniffedQualityChoice> {
        val bestAudio = findBestPairedAudio(selected, allSniffed)
        val audioTracks = relatedAudioTracks(selected, allSniffed)

        if (selected.trackKind == SniffedTrackKind.STREAM_PLAYLIST) {
            val heights = selected.manifestHeights
            val hasAudio = selected.manifestHasAudio != false
            return when (mode) {
                SnifferDownloadMode.VIDEO_WITH_AUDIO -> buildList {
                    add(
                        SniffedQualityChoice(
                            id = "stream_va_best",
                            label = "Best Quality (Auto)",
                            detail = "${selected.codecLabel ?: "HLS"} · Video + Sound",
                            mode = mode,
                            primary = selected,
                            maxHeight = null,
                            hasSound = hasAudio,
                            soundSummary = if (hasAudio) "Video + Sound (Adaptive stream)" else "Video Only (No audio in manifest)",
                        ),
                    )
                    heights.forEach { h ->
                        add(
                            SniffedQualityChoice(
                                id = "stream_va_$h",
                                label = formatHeightLabel(h),
                                detail = "${selected.codecLabel ?: "HLS"} · Video + Sound",
                                mode = mode,
                                primary = selected,
                                maxHeight = h,
                                hasSound = hasAudio,
                                soundSummary = if (hasAudio) "Video + Sound (Adaptive stream)" else "Video Only (No audio in manifest)",
                            ),
                        )
                    }
                }
                SnifferDownloadMode.VIDEO_ONLY -> buildList {
                    add(
                        SniffedQualityChoice(
                            id = "stream_vo_best",
                            label = "Best Video Only",
                            detail = "${selected.codecLabel ?: "HLS"} · No Sound",
                            mode = mode,
                            primary = selected,
                            maxHeight = null,
                            hasSound = false,
                            soundSummary = "Video Only (No Sound)",
                        ),
                    )
                    heights.forEach { h ->
                        add(
                            SniffedQualityChoice(
                                id = "stream_vo_$h",
                                label = formatHeightLabel(h),
                                detail = "${selected.codecLabel ?: "HLS"} · No Sound",
                                mode = mode,
                                primary = selected,
                                maxHeight = h,
                                hasSound = false,
                                soundSummary = "Video Only (No Sound)",
                            ),
                        )
                    }
                }
                SnifferDownloadMode.AUDIO_ONLY -> listOf(
                    320 to "High",
                    192 to "Standard",
                    128 to "Compact",
                ).map { (br, tier) ->
                    SniffedQualityChoice(
                        id = "stream_ao_$br",
                        label = "MP3 · $tier ($br kbps)",
                        detail = "Extracted from ${selected.codecLabel ?: "Stream"}",
                        mode = mode,
                        primary = selected,
                        audioFormat = "mp3",
                        audioBitrateKbps = br,
                        hasSound = true,
                        soundSummary = "Sound Only (MP3 $br kbps)",
                    )
                }
            }
        }

        val variants = relatedVideoVariants(selected, allSniffed)

        return when (mode) {
            SnifferDownloadMode.VIDEO_WITH_AUDIO -> variants.mapIndexed { idx, v ->
                val isMuxed = v.trackKind == SniffedTrackKind.VIDEO_WITH_AUDIO
                val paired = if (isMuxed) null else findBestPairedAudio(v, allSniffed) ?: bestAudio
                val canHaveSound = isMuxed || paired != null
                val resTitle = formatHeightLabel(v.height)
                val detail = when {
                    isMuxed -> "${v.codecLabel ?: "MP4"} · Direct Video + Sound"
                    paired != null -> {
                        val audioNote = paired.bitrateKbps?.let { "${it} kbps audio" } ?: "detected audio"
                        "${v.codecLabel ?: "MP4"} · Auto-merge with $audioNote"
                    }
                    else -> "${v.codecLabel ?: "MP4"} · Video Only (no audio track detected)"
                }
                val summary = when {
                    isMuxed -> "Detected: Video + Sound (Direct)"
                    paired != null -> "Detected: Video + Sound (Auto-merge video + audio)"
                    else -> "Detected: Video Only (No sound track found yet)"
                }
                SniffedQualityChoice(
                    id = "va_${idx}_${v.url.hashCode()}",
                    label = resTitle,
                    detail = detail,
                    mode = if (canHaveSound) SnifferDownloadMode.VIDEO_WITH_AUDIO else SnifferDownloadMode.VIDEO_ONLY,
                    primary = v,
                    pairedAudio = paired,
                    maxHeight = v.height,
                    hasSound = canHaveSound,
                    soundSummary = summary,
                )
            }
            SnifferDownloadMode.VIDEO_ONLY -> variants.mapIndexed { idx, v ->
                val alreadySilent = v.trackKind == SniffedTrackKind.VIDEO_ONLY
                SniffedQualityChoice(
                    id = "vo_${idx}_${v.url.hashCode()}",
                    label = formatHeightLabel(v.height),
                    detail = if (alreadySilent) {
                        "${v.codecLabel ?: "MP4"} · Native Video Only"
                    } else {
                        "${v.codecLabel ?: "MP4"} · Audio stripped (Muted)"
                    },
                    mode = SnifferDownloadMode.VIDEO_ONLY,
                    primary = v,
                    maxHeight = v.height,
                    hasSound = false,
                    soundSummary = "Video Only (No Sound)",
                )
            }
            SnifferDownloadMode.AUDIO_ONLY -> buildList {
                if (audioTracks.isNotEmpty()) {
                    audioTracks.forEachIndexed { idx, a ->
                        val brLabel = a.bitrateKbps?.let { "$it kbps" } ?: "Original"
                        val fmt = a.codecLabel ?: "M4A"
                        add(
                            SniffedQualityChoice(
                                id = "ao_orig_${idx}_${a.url.hashCode()}",
                                label = "Original Audio · $brLabel ($fmt)",
                                detail = "Direct audio stream (lossless)",
                                mode = SnifferDownloadMode.AUDIO_ONLY,
                                primary = a,
                                pairedAudio = a,
                                audioFormat = "original",
                                audioBitrateKbps = a.bitrateKbps,
                                hasSound = true,
                                soundSummary = "Detected: Sound Only ($fmt $brLabel)",
                            ),
                        )
                    }
                    val best = audioTracks.first()
                    listOf(320 to "High", 192 to "Standard", 128 to "Compact").forEach { (br, tier) ->
                        add(
                            SniffedQualityChoice(
                                id = "ao_mp3_$br",
                                label = "MP3 · $tier ($br kbps)",
                                detail = "Converted from detected audio track",
                                mode = SnifferDownloadMode.AUDIO_ONLY,
                                primary = best,
                                pairedAudio = best,
                                audioFormat = "mp3",
                                audioBitrateKbps = br,
                                hasSound = true,
                                soundSummary = "Sound Only (MP3 $br kbps)",
                            ),
                        )
                    }
                } else if (selected.trackKind == SniffedTrackKind.VIDEO_WITH_AUDIO) {
                    listOf(320 to "High", 192 to "Standard", 128 to "Compact").forEach { (br, tier) ->
                        add(
                            SniffedQualityChoice(
                                id = "ao_vid_mp3_$br",
                                label = "MP3 · $tier ($br kbps)",
                                detail = "Extracted from video sound track",
                                mode = SnifferDownloadMode.AUDIO_ONLY,
                                primary = selected,
                                audioFormat = "mp3",
                                audioBitrateKbps = br,
                                hasSound = true,
                                soundSummary = "Sound Only (Extracted MP3 $br kbps)",
                            ),
                        )
                    }
                }
            }
        }
    }

    private data class TrackClassification(
        val kind: SniffedTrackKind,
        val height: Int?,
        val bitrateKbps: Int?,
    )

    private fun classifyTrack(
        originalUrl: String,
        normLower: String,
        ext: String?,
        accept: String,
        hadByteRangeChunk: Boolean,
    ): TrackClassification {
        if (ext in FILE_EXTS) {
            return TrackClassification(SniffedTrackKind.FILE, null, null)
        }
        if (ext in STREAM_EXTS || ".m3u8" in normLower || ".mpd" in normLower) {
            return TrackClassification(SniffedTrackKind.STREAM_PLAYLIST, parseHeightHint(normLower), null)
        }

        // GoogleVideo (YouTube) itag + mime classification
        if ("googlevideo.com/videoplayback" in normLower) {
            val itag = extractQueryParam(originalUrl, "itag")?.toIntOrNull()
            val mime = extractQueryParam(originalUrl, "mime")?.lowercase(Locale.ROOT).orEmpty()
            if (itag != null) {
                GV_MUXED_ITAGS[itag]?.let { h ->
                    return TrackClassification(SniffedTrackKind.VIDEO_WITH_AUDIO, h, null)
                }
                GV_VIDEO_ONLY_ITAGS[itag]?.let { h ->
                    return TrackClassification(SniffedTrackKind.VIDEO_ONLY, h, null)
                }
                GV_AUDIO_ONLY_ITAGS[itag]?.let { br ->
                    return TrackClassification(SniffedTrackKind.AUDIO_ONLY, null, br)
                }
            }
            if (mime.startsWith("audio/")) {
                return TrackClassification(SniffedTrackKind.AUDIO_ONLY, null, parseBitrateHint(normLower))
            }
            if (mime.startsWith("video/")) {
                return TrackClassification(SniffedTrackKind.VIDEO_ONLY, parseHeightHint(normLower), null)
            }
        }

        // Reddit v.redd.it DASH tracks
        if ("v.redd.it" in normLower) {
            REDDIT_DASH_AUDIO_REGEX.find(normLower)?.let { m ->
                val br = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 128
                return TrackClassification(SniffedTrackKind.AUDIO_ONLY, null, br)
            }
            REDDIT_DASH_VIDEO_REGEX.find(normLower)?.let { m ->
                val h = m.groupValues.getOrNull(1)?.toIntOrNull()
                return TrackClassification(SniffedTrackKind.VIDEO_ONLY, h, null)
            }
        }

        // Explicit audio extensions / headers / query params
        if (ext in AUDIO_EXTS ||
            (accept.contains("audio/") && !accept.contains("video/")) ||
            "mime=audio" in normLower ||
            "mime_type=audio" in normLower
        ) {
            return TrackClassification(SniffedTrackKind.AUDIO_ONLY, null, parseBitrateHint(normLower))
        }

        // Meta CDN (Instagram / Facebook / Threads) case-sensitive base64 ?efg=... metadata
        val efg = decodeMetaEfg(originalUrl)
        if (efg != null) {
            val efgLower = efg.lowercase(Locale.ROOT)
            val isMetaAudio = ("audio" in efgLower || "dash_ln_heaac" in efgLower || "heaac" in efgLower || "opus" in efgLower) &&
                "video" !in efgLower
            if (isMetaAudio) {
                val br = when {
                    "vbr3" in efgLower -> 128
                    "vbr2" in efgLower -> 96
                    "vbr1" in efgLower -> 64
                    else -> parseBitrateHint(efgLower)
                }
                return TrackClassification(SniffedTrackKind.AUDIO_ONLY, null, br)
            }
            val height = parseHeightHint(efgLower) ?: parseHeightHint(normLower)
            val isProgressive = "progressive" in efgLower
            val isDashVideo = !isProgressive && (
                "dash" in efgLower ||
                    "vts_vod_urlgen" in efgLower ||
                    "_video" in efgLower ||
                    "frag_" in efgLower ||
                    hadByteRangeChunk
                )
            return TrackClassification(
                kind = if (isDashVideo) SniffedTrackKind.VIDEO_ONLY else SniffedTrackKind.VIDEO_WITH_AUDIO,
                height = height,
                bitrateKbps = null,
            )
        }

        val height = parseHeightHint(normLower)
        val looksVideoOnly = "video_only" in normLower ||
            "videoonly" in normLower ||
            "vonly" in normLower ||
            "dash_video" in normLower ||
            "noaudio" in normLower ||
            hadByteRangeChunk
        return TrackClassification(
            kind = if (looksVideoOnly) SniffedTrackKind.VIDEO_ONLY else SniffedTrackKind.VIDEO_WITH_AUDIO,
            height = height,
            bitrateKbps = null,
        )
    }

    internal fun decodeMetaEfg(originalUrl: String): String? {
        val rawEfg = extractQueryParamRaw(originalUrl, "efg") ?: return null
        return runCatching {
            val urlDec = URLDecoder.decode(rawEfg, StandardCharsets.UTF_8.name()).trim()
            val decodedBytes = runCatching {
                Base64.getUrlDecoder().decode(urlDec)
            }.getOrElse {
                val padded = when (urlDec.length % 4) {
                    2 -> "$urlDec=="
                    3 -> "$urlDec="
                    else -> urlDec
                }
                Base64.getDecoder().decode(padded)
            }
            String(decodedBytes, StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun extractQueryParamRaw(url: String, key: String): String? {
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return null
        val query = url.substring(qIdx + 1).substringBefore('#')
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            if (pair.substring(0, eqIdx).equals(key, ignoreCase = true)) {
                return pair.substring(eqIdx + 1)
            }
        }
        return null
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val raw = extractQueryParamRaw(url, key) ?: return null
        return runCatching {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }

    private fun parseHeightHint(text: String): Int? {
        DIM_REGEX.find(text)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: 0
            val b = m.groupValues[2].toIntOrNull() ?: 0
            val shortSide = minOf(a, b)
            if (shortSide in 144..2160) {
                return bucketStandardHeight(shortSide)
            }
        }
        HEIGHT_TOKEN_REGEX.find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            if (h != null && h in 144..2160) return h
        }
        return when {
            "sve_hd" in text || "_hd_" in text -> 720
            "sve_sd" in text || "_sd_" in text -> 480
            else -> null
        }
    }

    private fun parseBitrateHint(text: String): Int? {
        return BITRATE_TOKEN_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")

    private fun buildSuggestedFilename(
        pageTitle: String?,
        normalizedUrl: String,
        ext: String,
        isAudio: Boolean,
    ): String {
        val cleanTitle = pageTitle
            .orEmpty()
            .replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(64)
            .trim()
            .trimEnd('.')

        val base = if (cleanTitle.length >= 3) {
            if (isAudio && !cleanTitle.contains("audio", ignoreCase = true)) {
                "${cleanTitle}_audio"
            } else {
                cleanTitle
            }
        } else {
            val host = runCatching {
                URI(normalizedUrl).host.orEmpty().removePrefix("www.").substringBefore('.')
            }.getOrDefault("media").ifBlank { "media" }
            if (isAudio) "${host}_audio" else "${host}_media"
        }

        val finalExt = if (ext in STREAM_EXTS) "mp4" else ext
        return "$base.$finalExt"
    }
}
