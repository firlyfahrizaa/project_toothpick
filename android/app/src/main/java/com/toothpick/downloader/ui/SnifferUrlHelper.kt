package com.toothpick.downloader.ui

import uniffi.toothpick_core.HttpHeader
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

data class SniffedResource(
    val url: String,
    val label: String,
    val isStreamPlaylist: Boolean,
    val isAudio: Boolean = false,
    val suggestedFilename: String? = null,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookie: String? = null,
) {
    fun toHeaders(): List<HttpHeader> = buildList {
        if (!referer.isNullOrBlank()) add(HttpHeader("Referer", referer))
        if (!userAgent.isNullOrBlank()) add(HttpHeader("User-Agent", userAgent))
        if (!cookie.isNullOrBlank()) add(HttpHeader("Cookie", cookie))
    }
}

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

    private val CHUNK_QUERY_KEYS = setOf("bytestart", "byteend")
    private val GOOGLEVIDEO_CHUNK_KEYS = setOf("range", "rn", "rbuf")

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

        val isAudio = detectAudioTrack(normalizedUrl, normLower, matchedExt, accept)
        val effectiveExt = when {
            matchedExt != null -> if (matchedExt == "mp4" && isAudio) "m4a" else matchedExt
            ".m3u8" in normLower -> "m3u8"
            ".mpd" in normLower -> "mpd"
            isAudio -> "m4a"
            else -> "mp4"
        }
        val isStream = effectiveExt in STREAM_EXTS
        val label = when {
            effectiveExt == "m3u8" -> "HLS Stream (M3U8)"
            effectiveExt == "mpd" -> "DASH Stream (MPD)"
            isAudio -> "${effectiveExt.uppercase(Locale.ROOT)} Audio"
            effectiveExt in setOf("pdf", "zip", "apk", "7z", "rar") -> "${effectiveExt.uppercase(Locale.ROOT)} File"
            else -> "${effectiveExt.uppercase(Locale.ROOT)} Video"
        }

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
        )
    }

    private fun detectAudioTrack(
        originalUrl: String,
        normLower: String,
        ext: String?,
        accept: String,
    ): Boolean {
        if (ext in AUDIO_EXTS) return true
        if (accept.contains("audio/") && !accept.contains("video/")) return true
        if ("mime=audio" in normLower || "mime_type=audio" in normLower) return true
        // Meta CDN encodes DASH track tags inside case-sensitive base64 ?efg=... query parameter
        val efgStart = normLower.indexOf("efg=")
        if (efgStart >= 0) {
            val rawEfg = originalUrl.substring(efgStart + 4).substringBefore('&')
            val decoded = runCatching {
                val urlDec = URLDecoder.decode(rawEfg, StandardCharsets.UTF_8.name())
                String(Base64.getUrlDecoder().decode(urlDec), StandardCharsets.UTF_8).lowercase(Locale.ROOT)
            }.getOrNull()
            if (decoded != null && ("audio" in decoded || "dash_ln_heaac" in decoded || "dash_audio" in decoded)) {
                return true
            }
        }
        return false
    }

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
