package com.toothpick.downloader.ui

import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.io.Reader

/**
 * Performs lightweight on-demand probing of sniffed media URLs when the user opens the
 * Detected Media sheet:
 * - For HLS (.m3u8) and DASH (.mpd) manifests: downloads manifest text and parses resolutions + audio presence.
 * - For direct media streams (.mp4/.webm/.m4a/...): uses Android's built-in MediaExtractor to inspect
 *   actual container tracks (video/audio presence, resolution, audio bitrate) without downloading the full file.
 */
object SnifferMediaProbe {

    suspend fun probeResource(res: SniffedResource): SniffedResource = withContext(Dispatchers.IO) {
        if (res.probed || res.trackKind == SniffedTrackKind.FILE) return@withContext res
        try {
            withTimeoutOrNull(4_500L) {
                if (res.isStreamPlaylist) probeManifest(res) else probeDirectContainer(res)
            } ?: res.copy(probed = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A malformed manifest or unavailable extractor must not cancel the entire batch.
            res.copy(probed = true)
        }
    }

    private fun probeManifest(res: SniffedResource): SniffedResource {
        val text = fetchText(res)
        if (text.isNullOrBlank()) return res.copy(probed = true)
        val trimmed = text.trimStart()
        val info = when {
            trimmed.startsWith("#EXTM3U", ignoreCase = true) || res.url.contains(".m3u8", ignoreCase = true) ->
                SnifferUrlHelper.parseHlsMasterPlaylist(text)
            trimmed.contains("<MPD", ignoreCase = true) || res.url.contains(".mpd", ignoreCase = true) ->
                SnifferUrlHelper.parseDashMpdManifest(text)
            else -> return res.copy(probed = true)
        }
        val bestHeight = info.heights.firstOrNull() ?: res.height
        return res.copy(
            manifestHeights = info.heights,
            manifestHasAudio = info.hasAudio,
            height = bestHeight,
            label = SnifferUrlHelper.formatResourceLabel(
                trackKind = res.trackKind,
                codecLabel = res.codecLabel,
                height = bestHeight,
                bitrateKbps = res.bitrateKbps,
            ),
            probed = true,
        )
    }

    private fun probeDirectContainer(res: SniffedResource): SniffedResource {
        val extractor = MediaExtractor()
        return try {
            val headers = buildMap<String, String> {
                res.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
                res.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                // MediaExtractor follows redirects without exposing each target for cookie checks.
            }
            extractor.setDataSource(res.url, headers)
            var hasVideo = false
            var hasAudio = false
            var detectedHeight: Int? = null
            var detectedBitrateKbps: Int? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                when {
                    mime.startsWith("video/") -> {
                        hasVideo = true
                        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        val shortSide = if (w > 0 && h > w) w else h
                        if (shortSide >= 144) {
                            detectedHeight = SnifferUrlHelper.bucketStandardHeight(shortSide)
                        }
                    }
                    mime.startsWith("audio/") -> {
                        hasAudio = true
                        if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            val bps = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                            if (bps > 8_000) {
                                detectedBitrateKbps = (bps / 1000).coerceIn(16, 1024)
                            }
                        }
                    }
                }
            }

            val resolvedKind = when {
                hasVideo && hasAudio -> SniffedTrackKind.VIDEO_WITH_AUDIO
                hasVideo -> SniffedTrackKind.VIDEO_ONLY
                hasAudio -> SniffedTrackKind.AUDIO_ONLY
                else -> res.trackKind
            }
            val finalHeight = detectedHeight ?: res.height
            val finalBitrate = detectedBitrateKbps ?: res.bitrateKbps
            res.copy(
                trackKind = resolvedKind,
                isAudio = resolvedKind == SniffedTrackKind.AUDIO_ONLY,
                height = finalHeight,
                bitrateKbps = finalBitrate,
                label = SnifferUrlHelper.formatResourceLabel(
                    trackKind = resolvedKind,
                    codecLabel = res.codecLabel,
                    height = finalHeight,
                    bitrateKbps = finalBitrate,
                ),
                probed = true,
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun fetchText(res: SniffedResource): String? {
        var url = URL(res.url)
        for (hop in 0..3) {
            if (url.protocol != "https" && url.protocol != "http") return null
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 3_500
                readTimeout = 3_500
                instanceFollowRedirects = false
                res.userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                res.referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                if (hop == 0 && url.protocol == "https") {
                    res.cookie?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
                }
            }
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    val next = URL(url, loc)
                    if (url.protocol == "https" && next.protocol != "https") return null
                    url = next
                    continue
                }
                if (code !in 200..299) return null
                return conn.inputStream.bufferedReader().use { readManifest(it) }
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    internal fun readManifest(reader: Reader, limit: Int = 512 * 1024): String? {
        val text = StringBuilder()
        val buffer = CharArray(8192)
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) return text.toString()
            if (count > limit - text.length) return null
            text.append(buffer, 0, count)
        }
    }
}
