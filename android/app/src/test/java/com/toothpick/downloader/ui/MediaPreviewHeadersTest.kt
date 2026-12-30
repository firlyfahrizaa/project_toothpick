package com.toothpick.downloader.ui

import com.toothpick.downloader.hybrid.YtdlpCarouselParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.toothpick_core.HttpHeader

class MediaPreviewHeadersTest {

    @Test
    fun preservesTikTokStreamCookieAndRefererForTrustedHttpsCdn() {
        val json = JSONObject(
            """
            {
              "title": "TikTok video #7722411534168755463",
              "formats": [
                {
                  "url": "https://v16-webapp-prime.tiktok.com/video/tos/useast2a/v1.mp4",
                  "ext": "mp4",
                  "vcodec": "h264",
                  "acodec": "aac",
                  "width": 576,
                  "height": 1024,
                  "cookies": "tt_chain_token=abc123; sid_tt=xyz",
                  "http_headers": {
                    "User-Agent": "Mozilla/5.0 Test",
                    "Referer": "https://www.tiktok.com/"
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val (streams, rootHeaders) = YtdlpCarouselParser.extractPreviewStreams(json)
        assertEquals(1, streams.size)
        val (ua, extra) = buildPlaybackHeaders(
            mediaUrl = streams[0].videoUrl,
            slideHeaders = rootHeaders,
            qualityHeaders = streams[0].headers,
        )
        assertEquals("Mozilla/5.0 Test", ua)
        assertEquals("https://www.tiktok.com/", extra["Referer"])
        assertEquals("tt_chain_token=abc123; sid_tt=xyz", extra["Cookie"])
    }

    @Test
    fun stripsCookiesForUntrustedHostsAndPlainHttpWhileInjectingDefaultReferer() {
        val cookieHdr = listOf(HttpHeader("Cookie", "secret=1"))

        val (_, untrustedExtra) = buildPlaybackHeaders(
            mediaUrl = "https://cdn.example-untrusted.com/video.mp4",
            slideHeaders = cookieHdr,
        )
        assertFalse(untrustedExtra.containsKey("Cookie"))

        val (_, httpExtra) = buildPlaybackHeaders(
            mediaUrl = "http://v16-webapp-prime.tiktok.com/video.mp4",
            slideHeaders = cookieHdr,
        )
        assertFalse(httpExtra.containsKey("Cookie"))
        assertEquals("https://www.tiktok.com/", httpExtra["Referer"])

        val (_, igExtra) = buildPlaybackHeaders(
            mediaUrl = "https://scontent.cdninstagram.com/v/reel.mp4",
            slideHeaders = emptyList(),
        )
        assertEquals("https://www.instagram.com/", igExtra["Referer"])
        assertTrue(igExtra.containsKey("Referer"))
    }
}
