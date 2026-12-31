package com.toothpick.downloader.hybrid

import org.json.JSONArray
import org.json.JSONObject
import uniffi.toothpick_core.ExtractedMedia
import uniffi.toothpick_core.HttpHeader
import uniffi.toothpick_core.MediaAsset
import uniffi.toothpick_core.MediaCategory
import uniffi.toothpick_core.Platform

const val INTERNAL_HEADER_THUMB_URL = "X-Thumb-Url"
const val INTERNAL_HEADER_LIVE_CLIP = "X-Live-Clip-Url"
const val INTERNAL_HEADER_YTDLP_ITEM = "X-Ytdlp-Playlist-Item"
const val INTERNAL_HEADER_YTDLP_SOURCE = "X-Ytdlp-Source-Url"
const val INTERNAL_HEADER_PREVIEW_URL = "X-Preview-Url"
const val INTERNAL_HEADER_PREVIEW_AUDIO_URL = "X-Preview-Audio-Url"
private const val PREVIEW_AUDIO_TRACKS = "X-Preview-Audio-Tracks"

private val INTERNAL_HEADER_NAMES = setOf(
    INTERNAL_HEADER_THUMB_URL.lowercase(),
    INTERNAL_HEADER_LIVE_CLIP.lowercase(),
    INTERNAL_HEADER_YTDLP_ITEM.lowercase(),
    INTERNAL_HEADER_YTDLP_SOURCE.lowercase(),
    INTERNAL_HEADER_PREVIEW_URL.lowercase(),
    INTERNAL_HEADER_PREVIEW_AUDIO_URL.lowercase(),
    PREVIEW_AUDIO_TRACKS.lowercase(),
)

data class PreviewStreams(
    val qualities: List<YtdlpPreviewStream>,
    val headers: List<HttpHeader>,
    val audioTracks: List<PreviewAudioTrack>,
)

private fun JSONObject.audioLanguage(): String =
    optString("language").trim().lowercase().replace('_', '-')
        .takeUnless { it == "null" || it == "und" }.orEmpty()

internal fun nativePreviewAudioTracks(headers: List<HttpHeader>): List<PreviewAudioTrack> {
    val raw = headers.firstOrNull { it.name.equals(PREVIEW_AUDIO_TRACKS, true) }?.value ?: return emptyList()
    val entries = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    val agent = headers.filter { it.name.equals("User-Agent", true) }
    return (0 until entries.length()).mapNotNull { i ->
        val entry = entries.optJSONObject(i) ?: return@mapNotNull null
        val language = entry.audioLanguage()
        val url = entry.optString("url")
        if (language.isBlank() || !(url.startsWith("https://") || url.startsWith("http://"))) return@mapNotNull null
        PreviewAudioTrack(language, url, agent)
    }.distinctBy { it.language }.distinctBy { it.url }
}

private val SAFE_PUBLIC_HEADER_NAMES = setOf(
    "user-agent",
    "accept",
    "accept-language",
    "referer",
    "origin",
)

private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "heic")
private val VIDEO_EXTS = setOf("mp4", "webm", "mov", "m4v", "mkv")
private val AUDIO_EXTS = setOf("m4a", "mp3", "opus", "ogg", "aac", "wav", "flac")

private val SOCIAL_CAROUSEL_PLATFORMS = setOf(
    Platform.INSTAGRAM,
    Platform.THREADS,
    Platform.FACEBOOK,
    Platform.TWITTER_X,
    Platform.REDDIT,
    Platform.TIK_TOK,
)

fun isInternalAssetHeader(name: String): Boolean = name.lowercase() in INTERNAL_HEADER_NAMES

fun assetThumbnailUrl(asset: MediaAsset): String? {
    if (asset.category == MediaCategory.PHOTO) return asset.url
    return asset.headers
        .firstOrNull { it.name.equals(INTERNAL_HEADER_THUMB_URL, ignoreCase = true) }
        ?.value
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

fun assetPreviewUrl(asset: MediaAsset): String? =
    asset.headers
        .firstOrNull { it.name.equals(INTERNAL_HEADER_PREVIEW_URL, ignoreCase = true) }
        ?.value
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

fun assetPreviewAudioUrl(asset: MediaAsset): String? =
    asset.headers
        .firstOrNull { it.name.equals(INTERNAL_HEADER_PREVIEW_AUDIO_URL, ignoreCase = true) }
        ?.value
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

fun assetYtdlpSlideTarget(asset: MediaAsset): Pair<String, Int>? {
    val idx = asset.headers
        .firstOrNull { it.name.equals(INTERNAL_HEADER_YTDLP_ITEM, ignoreCase = true) }
        ?.value
        ?.toIntOrNull()
        ?.takeIf { it > 0 }
        ?: return null
    val src = asset.headers
        .firstOrNull { it.name.equals(INTERNAL_HEADER_YTDLP_SOURCE, ignoreCase = true) }
        ?.value
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        ?: return null
    return src to idx
}

fun isCarouselItems(items: List<MediaAsset>): Boolean {
    val photoCount = items.count { it.category == MediaCategory.PHOTO }
    val videoCount = items.count { it.category == MediaCategory.VIDEO }
    if (photoCount > 1) return true
    if (photoCount > 0 && videoCount > 0) return true
    return items.any { it.qualityLabel.startsWith("Slide ", ignoreCase = true) }
}

private fun isVideoOnlySocialUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "/reel/" in lower ||
        "/reels/" in lower ||
        "/tv/" in lower ||
        "fb.watch/" in lower ||
        "/watch" in lower ||
        "/videos/" in lower ||
        "/share/r/" in lower ||
        "/share/v/" in lower
}

internal object YtdlpCarouselParser {

    private data class FormatCandidate(
        val url: String,
        val ext: String,
        val width: Int,
        val height: Int,
        val tbr: Double,
        val sizeBytes: Long,
        val isDirectHttp: Boolean,
    )

    private data class ThumbCandidate(
        val url: String,
        val width: Int?,
        val height: Int?,
    )

    fun detectPlatform(extractorRaw: String, url: String): Platform {
        val e = extractorRaw.lowercase()
        val u = url.lowercase()
        return when {
            "instagram" in e || "instagram.com" in u -> Platform.INSTAGRAM
            "threads" in e || "threads.net" in u || "threads.com" in u -> Platform.THREADS
            "facebook" in e || "facebook.com" in u || "fb.watch" in u -> Platform.FACEBOOK
            "twitter" in e || "x.com" in u || "twitter.com" in u -> Platform.TWITTER_X
            "reddit" in e || "reddit.com" in u || "redd.it" in u -> Platform.REDDIT
            "tiktok" in e || "tiktok.com" in u -> Platform.TIK_TOK
            "youtube" in e || "youtube.com" in u || "youtu.be" in u -> Platform.YOU_TUBE
            else -> Platform.GENERIC_WEB
        }
    }

    /**
     * Converts a yt-dlp `--dump-single-json` response for a social carousel (e.g. Instagram multi-slide
     * post with photos, videos, and/or audio) or a social photo-only post into a native [ExtractedMedia]
     * so every slide can be previewed and downloaded separately.
     *
     * Returns null for regular single videos or non-social playlists (e.g. YouTube playlists) so they
     * continue through the standard [YtdlpMediaInfo] flow.
     */
    fun tryParseSocialCarouselOrPhoto(sourceUrl: String, obj: JSONObject): ExtractedMedia? {
        val extractorRaw = obj.optString("extractor_key", "").ifBlank { obj.optString("extractor", "") }
        val platform = detectPlatform(extractorRaw, sourceUrl)
        if (platform !in SOCIAL_CAROUSEL_PLATFORMS) return null

        val isPlaylist = obj.optString("_type") == "playlist"
        val entries = obj.optJSONArray("entries")

        val title = obj.optString("title", "").trim().ifBlank { "Social Post" }
        val author = obj.optString("uploader_id", "").trim()
            .ifBlank { obj.optString("uploader", "").trim() }
            .ifBlank { obj.optString("channel", "").trim() }
            .takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("@") || ' ' in it) it else "@$it" }
        val prefix = platformPrefix(platform)
        val baseName = sanitizeBaseName("${prefix}_${title.take(40)}")

        if (isPlaylist && entries != null && entries.length() > 0) {
            return parseCarouselEntries(
                platform = platform,
                sourceUrl = sourceUrl,
                title = title,
                author = author,
                rootThumb = bestThumbnailOf(obj)?.url,
                baseName = baseName,
                entries = entries,
            )
        }

        // Single social post that fell back to yt-dlp but contains ONLY a photo (no video/audio formats).
        // Never convert explicit Reel/Watch/Video URLs into a photo!
        if (!isPlaylist && !isVideoOnlySocialUrl(sourceUrl)) {
            val (muxed, videoOnly, audioOnly) = classifyEntryFormats(obj)
            if (muxed == null && videoOnly == null && audioOnly == null) {
                val bestPhoto = bestThumbnailOf(obj) ?: topLevelImageOf(obj) ?: return null
                val (ext, mime) = inferImageExtMime(bestPhoto.url)
                val label = if ((bestPhoto.width ?: 0) > 0 && (bestPhoto.height ?: 0) > 0) {
                    "Photo (${bestPhoto.width}x${bestPhoto.height})"
                } else {
                    "Photo"
                }
                val asset = MediaAsset(
                    id = "${prefix}_photo_1",
                    url = bestPhoto.url,
                    filename = "${baseName}_photo_1.$ext",
                    mimeType = mime,
                    category = MediaCategory.PHOTO,
                    qualityLabel = label,
                    width = bestPhoto.width?.takeIf { it > 0 }?.toUInt(),
                    height = bestPhoto.height?.takeIf { it > 0 }?.toUInt(),
                    sizeBytes = null,
                    isAudioOnly = false,
                    headers = publicHeadersOf(obj),
                )
                return ExtractedMedia(
                    platform = platform,
                    sourceUrl = sourceUrl,
                    title = title,
                    author = author,
                    thumbnailUrl = bestPhoto.url,
                    items = listOf(asset),
                    requiresYtdlpFallback = false,
                )
            }
        }

        return null
    }

    /**
     * Extracts all playable video quality tiers (both progressive muxed MP4 and DASH video + best audio)
     * from a yt-dlp JSON dump so in-app preview works WITH sound and live quality switching across
     * Instagram Reels, Facebook Reels, YouTube, TikTok, X/Twitter, Threads, Reddit, and any other site.
     */
    fun extractPreviewStreams(obj: JSONObject): PreviewStreams {
        val rootHeaders = streamHeadersOf(obj, fallback = emptyList())
        val sharedHeaders = rootHeaders.filterNot { it.name.equals("Cookie", true) }
        fun headersFor(url: String) = if (url == obj.optString("url")) rootHeaders else sharedHeaders
        val formats = obj.optJSONArray("formats")

        // Keep the best encoding per language, including one unlabelled fallback for DASH.
        data class AudioPick(val track: PreviewAudioTrack, val preference: Int, val score: Double)
        val audioPicks = mutableMapOf<String, AudioPick>()
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val fUrl = f.optString("url", "").trim()
                if (!fUrl.startsWith("http://") && !fUrl.startsWith("https://")) continue
                val vcodec = f.optString("vcodec", "").trim().lowercase()
                val acodec = f.optString("acodec", "").trim().lowercase()
                val ext = f.optString("ext", "").trim().lowercase()
                if (ext in IMAGE_EXTS) continue
                val isAudioOnly = vcodec == "none" && acodec != "none" && (acodec.isNotEmpty() || ext in AUDIO_EXTS)
                if (!isAudioOnly || f.optBoolean("has_drm")) continue
                val protocol = f.optString("protocol", "").trim().lowercase()
                if ("dash" in protocol && f.has("fragments") && ".mpd" !in fUrl.lowercase()) continue
                val isDirect = "m3u8" !in protocol && ".m3u8" !in fUrl.lowercase() && ".mpd" !in fUrl.lowercase()
                val directBonus = if (isDirect) 1_000_000.0 else 0.0
                val mp4Bonus = if (ext == "m4a" || ext == "mp4") 100_000.0 else 0.0
                val abr = f.optDouble("abr", 0.0).takeIf { !it.isNaN() && it > 0.0 }
                    ?: f.optDouble("tbr", 0.0).takeIf { !it.isNaN() && it > 0.0 }
                    ?: 0.0
                val score = directBonus + mp4Bonus + abr
                val language = f.audioLanguage()
                val note = f.optString("format_note").lowercase()
                val preference = when {
                    language.endsWith("-desc") -> -10
                    "original" in note -> 10
                    "(default)" in note -> 5
                    else -> f.optInt("language_preference", -1)
                }
                val previous = audioPicks[language]
                if (previous == null || score > previous.score) {
                    val track = PreviewAudioTrack(language, fUrl, streamHeadersOf(f, fallback = headersFor(fUrl)))
                    audioPicks[language] = AudioPick(track, maxOf(preference, previous?.preference ?: preference), score)
                } else if (preference > previous.preference) {
                    audioPicks[language] = previous.copy(preference = preference)
                }
            }
        }
        val rankedAudio = audioPicks.values
            .sortedWith(compareByDescending<AudioPick> { it.preference }.thenByDescending { it.score })
            .map { it.track }
        val bestAudioUrl = rankedAudio.firstOrNull()?.url
        val bestAudioHeaders = rankedAudio.firstOrNull()?.headers.orEmpty()

        // 2. Collect best playable stream per (resolution_bucket, fps_tier)
        data class BucketPick(
            val stream: YtdlpPreviewStream,
            val score: Double,
        )
        val picks = mutableMapOf<Pair<Int, Int>, BucketPick>()
        var fallbackUnlabeled: BucketPick? = null

        fun considerVideoFormat(f: JSONObject) {
            val fUrl = f.optString("url", "").trim()
            if (!fUrl.startsWith("http://") && !fUrl.startsWith("https://")) return
            val ext = f.optString("ext", "").trim().lowercase()
            if (ext in IMAGE_EXTS || ext in AUDIO_EXTS) return
            val vcodec = f.optString("vcodec", "").trim().lowercase()
            val acodec = f.optString("acodec", "").trim().lowercase()
            if (vcodec == "none") return
            val isVideo = vcodec.isNotEmpty() || ext in VIDEO_EXTS
            if (!isVideo) return

            val protocol = f.optString("protocol", "").trim().lowercase()
            val lowerUrl = fUrl.lowercase()
            // Fragment lists are not standalone streams. Actual MPD manifests are playable via Media3 DASH.
            if ("dash" in protocol && listOf(".mpd", ".mp4", ".webm", ".m3u8").none { it in lowerUrl }) return

            val isMuxed = acodec != "none" && (acodec.isNotEmpty() || ext in VIDEO_EXTS)
            val audioPair = if (isMuxed) null else bestAudioUrl
            val fmtHeaders = streamHeadersOf(f, fallback = headersFor(fUrl))
            val w = f.optInt("width", 0).coerceAtLeast(0)
            val h = f.optInt("height", 0).coerceAtLeast(0)
            val effectiveH = if (w > 0 && h > w) w else h
            val fps = f.optDouble("fps", 0.0).takeIf { !it.isNaN() }?.toInt() ?: 0
            val fpsTier = when {
                fps >= 55 -> 60
                fps > 35 -> fps
                else -> 0
            }
            val tbr = f.optDouble("tbr", 0.0).takeIf { !it.isNaN() && it > 0.0 } ?: 0.0
            val isHls = "m3u8" in protocol || ".m3u8" in lowerUrl
            val muxBonus = if (isMuxed) 2_000_000.0 else if (audioPair != null) 1_000_000.0 else 0.0
            val directBonus = if (!isHls) 500_000.0 else 0.0
            val mp4Bonus = if (ext == "mp4") 200_000.0 else 0.0
            val avcBonus = if (vcodec.startsWith("avc")) 100_000.0 else 0.0
            val score = muxBonus + directBonus + mp4Bonus + avcBonus + tbr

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
                val fpsSuffix = if (fpsTier > 0) "${fpsTier}fps" else ""
                val label = when (bucket) {
                    2160 -> "2160p$fpsSuffix 4K"
                    1440 -> "1440p$fpsSuffix 2K"
                    1080 -> "1080p$fpsSuffix HD"
                    720 -> "720p$fpsSuffix HD"
                    480 -> "480p$fpsSuffix SD"
                    else -> "${bucket}p$fpsSuffix"
                }
                val key = bucket to fpsTier
                val prev = picks[key]
                if (prev == null || score > prev.score) {
                    picks[key] = BucketPick(
                        stream = YtdlpPreviewStream(
                            label = label,
                            videoUrl = fUrl,
                            audioUrl = audioPair,
                            height = bucket,
                            fps = fpsTier,
                            headers = fmtHeaders,
                            audioHeaders = if (audioPair == null) emptyList() else bestAudioHeaders,
                        ),
                        score = score,
                    )
                }
            } else {
                val fmtNote = f.optString("format_note", "").trim()
                val label = when {
                    fmtNote.isNotEmpty() -> fmtNote.uppercase()
                    isMuxed -> "HD"
                    else -> "Video"
                }
                if (fallbackUnlabeled == null || score > fallbackUnlabeled!!.score) {
                    fallbackUnlabeled = BucketPick(
                        stream = YtdlpPreviewStream(
                            label = label,
                            videoUrl = fUrl,
                            audioUrl = audioPair,
                            height = 0,
                            fps = 0,
                            headers = fmtHeaders,
                            audioHeaders = if (audioPair == null) emptyList() else bestAudioHeaders,
                        ),
                        score = score,
                    )
                }
            }
        }

        if (formats != null && formats.length() > 0) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                considerVideoFormat(f)
            }
        } else {
            considerVideoFormat(obj)
        }

        val sorted = picks.entries
            .sortedWith(compareByDescending<Map.Entry<Pair<Int, Int>, BucketPick>> { it.key.first }.thenByDescending { it.key.second })
            .map { it.value.stream }
            .distinctBy { it.videoUrl }

        val result = if (sorted.isNotEmpty()) {
            sorted
        } else {
            listOfNotNull(fallbackUnlabeled?.stream)
        }
        return PreviewStreams(result, sharedHeaders, rankedAudio.filter { it.language.isNotBlank() }.distinctBy { it.url })
    }

    private fun streamHeadersOf(obj: JSONObject, fallback: List<HttpHeader>): List<HttpHeader> {
        val merged = linkedMapOf<String, HttpHeader>()
        fallback.forEach { merged[it.name.lowercase()] = it }
        obj.optJSONObject("http_headers")?.let { hdrs ->
            val keys = hdrs.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val lower = k.lowercase()
                if (lower !in SAFE_PUBLIC_HEADER_NAMES && lower != "cookie" && lower != "origin") continue
                val v = hdrs.optString(k, "").trim()
                if (v.isNotEmpty()) merged[lower] = HttpHeader(k, v)
            }
        }
        // yt-dlp exposes CDN playback cookies (e.g. TikTok tt_chain_token) in the format/root `cookies` string
        val cookieStr = obj.optString("cookies", "").trim()
        if (cookieStr.isNotEmpty()) {
            merged["cookie"] = HttpHeader("Cookie", cookieStr)
        }
        return merged.values.toList()
    }

    fun fallbackPlaylistThumbnail(obj: JSONObject): String? {
        bestThumbnailOf(obj)?.url?.let { return it }
        val entries = obj.optJSONArray("entries") ?: return null
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            bestThumbnailOf(entry)?.url?.let { return it }
        }
        return null
    }

    private fun parseCarouselEntries(
        platform: Platform,
        sourceUrl: String,
        title: String,
        author: String?,
        rootThumb: String?,
        baseName: String,
        entries: JSONArray,
    ): ExtractedMedia? {
        val assets = mutableListOf<MediaAsset>()
        val seenUrls = mutableSetOf<String>()
        var coverThumb: String? = rootThumb

        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val slideNum = i + 1
            val entryHeaders = publicHeadersOf(entry)
            val thumb = bestThumbnailOf(entry)
            if (coverThumb == null && thumb != null) {
                coverThumb = thumb.url
            }

            val (muxed, videoOnly, audioOnly) = classifyEntryFormats(entry)
            val bestVideo = muxed ?: videoOnly

            if (bestVideo != null) {
                if (seenUrls.add(bestVideo.url)) {
                    val effectiveH = if (bestVideo.width > 0 && bestVideo.height > bestVideo.width) {
                        bestVideo.width
                    } else {
                        bestVideo.height
                    }
                    val label = if (effectiveH > 0) {
                        "Slide $slideNum · ${effectiveH}p Video (MP4)"
                    } else {
                        "Slide $slideNum · Video (MP4)"
                    }
                    val itemHeaders = entryHeaders.toMutableList()
                    if (thumb != null) {
                        itemHeaders.add(HttpHeader(INTERNAL_HEADER_THUMB_URL, thumb.url))
                    }
                    if (muxed == null && audioOnly != null) {
                        itemHeaders.add(HttpHeader(INTERNAL_HEADER_PREVIEW_AUDIO_URL, audioOnly.url))
                    }
                    // If only separate DASH video + audio exist (no muxed MP4), route download through yt-dlp
                    // for this exact slide index so video + audio are muxed cleanly.
                    val needsYtdlpMux = (muxed == null && audioOnly != null) || !bestVideo.isDirectHttp
                    if (needsYtdlpMux) {
                        itemHeaders.add(HttpHeader(INTERNAL_HEADER_YTDLP_ITEM, slideNum.toString()))
                        itemHeaders.add(HttpHeader(INTERNAL_HEADER_YTDLP_SOURCE, sourceUrl))
                    }
                    val totalSize = if (bestVideo.sizeBytes > 0L) {
                        val extraAudio = if (muxed == null) (audioOnly?.sizeBytes ?: 0L) else 0L
                        (bestVideo.sizeBytes + extraAudio).toULong()
                    } else {
                        null
                    }
                    assets.add(
                        MediaAsset(
                            id = "carousel_slide_${slideNum}_vid",
                            url = bestVideo.url,
                            filename = "${baseName}_slide_${slideNum}.mp4",
                            mimeType = "video/mp4",
                            category = MediaCategory.VIDEO,
                            qualityLabel = label,
                            width = bestVideo.width.takeIf { it > 0 }?.toUInt(),
                            height = bestVideo.height.takeIf { it > 0 }?.toUInt(),
                            sizeBytes = totalSize,
                            isAudioOnly = false,
                            headers = itemHeaders,
                        ),
                    )
                }
                // Also expose separate audio stream when present so users can preview & download audio separately.
                if (audioOnly != null && audioOnly.isDirectHttp && seenUrls.add(audioOnly.url)) {
                    val (aExt, aMime) = inferAudioExtMime(audioOnly.ext, audioOnly.url)
                    val audioHeaders = entryHeaders.toMutableList()
                    if (thumb != null) {
                        audioHeaders.add(HttpHeader(INTERNAL_HEADER_THUMB_URL, thumb.url))
                    }
                    assets.add(
                        MediaAsset(
                            id = "carousel_slide_${slideNum}_audio",
                            url = audioOnly.url,
                            filename = "${baseName}_slide_${slideNum}_audio.$aExt",
                            mimeType = aMime,
                            category = MediaCategory.AUDIO,
                            qualityLabel = "Slide $slideNum · Audio (${aExt.uppercase()})",
                            width = null,
                            height = null,
                            sizeBytes = audioOnly.sizeBytes.takeIf { it > 0L }?.toULong(),
                            isAudioOnly = true,
                            headers = audioHeaders,
                        ),
                    )
                }
            } else if (audioOnly != null) {
                if (seenUrls.add(audioOnly.url)) {
                    val (aExt, aMime) = inferAudioExtMime(audioOnly.ext, audioOnly.url)
                    val audioHeaders = entryHeaders.toMutableList()
                    if (thumb != null) {
                        audioHeaders.add(HttpHeader(INTERNAL_HEADER_THUMB_URL, thumb.url))
                    }
                    assets.add(
                        MediaAsset(
                            id = "carousel_slide_${slideNum}_audio",
                            url = audioOnly.url,
                            filename = "${baseName}_slide_${slideNum}_audio.$aExt",
                            mimeType = aMime,
                            category = MediaCategory.AUDIO,
                            qualityLabel = "Slide $slideNum · Audio (${aExt.uppercase()})",
                            width = null,
                            height = null,
                            sizeBytes = audioOnly.sizeBytes.takeIf { it > 0L }?.toULong(),
                            isAudioOnly = true,
                            headers = audioHeaders,
                        ),
                    )
                }
            } else {
                val photo = thumb ?: topLevelImageOf(entry)
                if (photo != null && seenUrls.add(photo.url)) {
                    val (ext, mime) = inferImageExtMime(photo.url)
                    val label = if ((photo.width ?: 0) > 0 && (photo.height ?: 0) > 0) {
                        "Slide $slideNum · Photo (${photo.width}x${photo.height})"
                    } else {
                        "Slide $slideNum · Photo"
                    }
                    assets.add(
                        MediaAsset(
                            id = "carousel_slide_${slideNum}_photo",
                            url = photo.url,
                            filename = "${baseName}_slide_${slideNum}.$ext",
                            mimeType = mime,
                            category = MediaCategory.PHOTO,
                            qualityLabel = label,
                            width = photo.width?.takeIf { it > 0 }?.toUInt(),
                            height = photo.height?.takeIf { it > 0 }?.toUInt(),
                            sizeBytes = null,
                            isAudioOnly = false,
                            headers = entryHeaders,
                        ),
                    )
                }
            }
        }

        if (assets.isEmpty()) return null

        return ExtractedMedia(
            platform = platform,
            sourceUrl = sourceUrl,
            title = title,
            author = author,
            thumbnailUrl = coverThumb,
            items = assets,
            requiresYtdlpFallback = false,
        )
    }

    private fun classifyEntryFormats(
        entry: JSONObject,
    ): Triple<FormatCandidate?, FormatCandidate?, FormatCandidate?> {
        val muxed = mutableListOf<FormatCandidate>()
        val videoOnly = mutableListOf<FormatCandidate>()
        val audioOnly = mutableListOf<FormatCandidate>()

        val formats = entry.optJSONArray("formats")
        if (formats != null && formats.length() > 0) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                addClassifiedFormat(f, muxed, videoOnly, audioOnly)
            }
        } else {
            // Single-format entry without `formats` array
            addClassifiedFormat(entry, muxed, videoOnly, audioOnly)
        }

        val bestMuxed = muxed.maxWithOrNull(videoComparator)
        val bestVideoOnly = videoOnly.maxWithOrNull(videoComparator)
        val bestAudioOnly = audioOnly.maxWithOrNull(audioComparator)
        return Triple(bestMuxed, bestVideoOnly, bestAudioOnly)
    }

    private fun addClassifiedFormat(
        f: JSONObject,
        muxed: MutableList<FormatCandidate>,
        videoOnly: MutableList<FormatCandidate>,
        audioOnly: MutableList<FormatCandidate>,
    ) {
        val fUrl = f.optString("url", "").trim()
        if (!fUrl.startsWith("http://") && !fUrl.startsWith("https://")) return
        val ext = f.optString("ext", "").trim().lowercase()
        if (ext in IMAGE_EXTS) return

        val vcodec = f.optString("vcodec", "").trim().lowercase()
        val acodec = f.optString("acodec", "").trim().lowercase()
        val protocol = f.optString("protocol", "").trim().lowercase()
        val lowerUrl = fUrl.lowercase()
        val isManifest = "m3u8" in protocol || "dash" in protocol || ".m3u8" in lowerUrl || ".mpd" in lowerUrl
        val isDirectHttp = !isManifest

        val isAudioExt = ext in AUDIO_EXTS
        val isVideoExt = ext in VIDEO_EXTS
        val hasVideo = !isAudioExt && vcodec != "none" && (vcodec.isNotEmpty() || isVideoExt)
        val hasAudio = acodec != "none" && (acodec.isNotEmpty() || isAudioExt || isVideoExt)
        if (!hasVideo && !hasAudio) return

        val w = f.optInt("width", 0).coerceAtLeast(0)
        val h = f.optInt("height", 0).coerceAtLeast(0)
        val tbr = f.optDouble("tbr", 0.0).takeIf { !it.isNaN() && it > 0.0 }
            ?: f.optDouble("abr", 0.0).takeIf { !it.isNaN() && it > 0.0 }
            ?: 0.0
        val sz = f.optLong("filesize", 0L).takeIf { it > 0L }
            ?: f.optLong("filesize_approx", 0L).takeIf { it > 0L }
            ?: 0L

        val cand = FormatCandidate(
            url = fUrl,
            ext = ext,
            width = w,
            height = h,
            tbr = tbr,
            sizeBytes = sz,
            isDirectHttp = isDirectHttp,
        )
        when {
            hasVideo && hasAudio -> muxed.add(cand)
            hasVideo -> videoOnly.add(cand)
            hasAudio -> audioOnly.add(cand)
        }
    }

    private val videoComparator = compareBy<FormatCandidate>(
        { if (it.isDirectHttp) 1 else 0 },
        { if (it.ext == "mp4") 1 else 0 },
        { it.width.toLong() * it.height.toLong() },
        { it.tbr },
    )

    private val audioComparator = compareBy<FormatCandidate>(
        { if (it.isDirectHttp) 1 else 0 },
        { if (it.ext == "m4a" || it.ext == "mp3") 1 else 0 },
        { it.tbr },
        { it.sizeBytes },
    )

    private fun bestThumbnailOf(obj: JSONObject): ThumbCandidate? {
        var best: ThumbCandidate? = null
        var bestPixels = -1L
        val thumbs = obj.optJSONArray("thumbnails")
        if (thumbs != null) {
            for (i in 0 until thumbs.length()) {
                val t = thumbs.optJSONObject(i) ?: continue
                val u = t.optString("url", "").trim()
                if (!u.startsWith("http://") && !u.startsWith("https://")) continue
                val w = t.optInt("width", 0).takeIf { it > 0 }
                val h = t.optInt("height", 0).takeIf { it > 0 }
                val pixels = if (w != null && h != null) w.toLong() * h.toLong() else 0L
                if (best == null || pixels >= bestPixels) {
                    best = ThumbCandidate(u, w, h)
                    bestPixels = pixels
                }
            }
        }
        if (best != null) return best
        val single = obj.optString("thumbnail", "").trim()
        if (single.startsWith("http://") || single.startsWith("https://")) {
            val w = obj.optInt("width", 0).takeIf { it > 0 }
            val h = obj.optInt("height", 0).takeIf { it > 0 }
            return ThumbCandidate(single, w, h)
        }
        return null
    }

    private fun topLevelImageOf(obj: JSONObject): ThumbCandidate? {
        val u = obj.optString("url", "").trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        val ext = obj.optString("ext", "").trim().lowercase()
        val pathExt = u.substringBefore('?').substringAfterLast('.', "").lowercase()
        if (ext in IMAGE_EXTS || pathExt in IMAGE_EXTS) {
            val w = obj.optInt("width", 0).takeIf { it > 0 }
            val h = obj.optInt("height", 0).takeIf { it > 0 }
            return ThumbCandidate(u, w, h)
        }
        return null
    }

    private fun publicHeadersOf(obj: JSONObject): List<HttpHeader> {
        val hdrs = obj.optJSONObject("http_headers") ?: return emptyList()
        val out = mutableListOf<HttpHeader>()
        val keys = hdrs.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.lowercase() !in SAFE_PUBLIC_HEADER_NAMES) continue
            val v = hdrs.optString(k, "").trim()
            if (v.isNotEmpty()) out.add(HttpHeader(k, v))
        }
        return out
    }

    private fun inferImageExtMime(url: String): Pair<String, String> {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".png") -> "png" to "image/png"
            path.endsWith(".webp") -> "webp" to "image/webp"
            path.endsWith(".gif") -> "gif" to "image/gif"
            else -> "jpg" to "image/jpeg"
        }
    }

    private fun inferAudioExtMime(ext: String, url: String): Pair<String, String> {
        val e = ext.lowercase().ifBlank { url.substringBefore('?').substringAfterLast('.', "").lowercase() }
        return when (e) {
            "mp3" -> "mp3" to "audio/mpeg"
            "opus", "ogg" -> "opus" to "audio/ogg"
            "wav" -> "wav" to "audio/wav"
            "flac" -> "flac" to "audio/flac"
            else -> "m4a" to "audio/mp4"
        }
    }

    private fun platformPrefix(platform: Platform): String = when (platform) {
        Platform.INSTAGRAM -> "ig"
        Platform.THREADS -> "threads"
        Platform.FACEBOOK -> "fb"
        Platform.TWITTER_X -> "x"
        Platform.REDDIT -> "reddit"
        Platform.TIK_TOK -> "tiktok"
        Platform.YOU_TUBE -> "yt"
        else -> "media"
    }

    private fun sanitizeBaseName(raw: String): String {
        val cleaned = raw.replace(Regex("""[^\w\s.-]"""), "_").replace(Regex("""\s+"""), "_").trim('_', '.', ' ')
        return cleaned.ifBlank { "media" }.take(48)
    }
}
