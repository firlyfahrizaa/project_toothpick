package com.toothpick.downloader.ui

import com.toothpick.downloader.hybrid.YtdlpCarouselParser
import com.toothpick.downloader.hybrid.YtdlpMediaInfo
import com.toothpick.downloader.hybrid.nativePreviewAudioTracks
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.toothpick_core.HttpHeader
import java.util.Locale

class MediaPreviewHeadersTest {

    @Test
    fun nativeTracksKeepTheSignedStreamAgentButNeverBecomePlaybackHeaders() {
        val metadata = HttpHeader("X-Preview-Audio-Tracks", """[
            {"language":"en","url":"https://cdn/en"},
            {"language":"PT_BR","url":"https://cdn/br"},
            {"language":"pt-br","url":"https://cdn/duplicate"},
            {"language":"fr","url":"file:///local"}
        ]""")
        val agent = HttpHeader("User-Agent", "Preview client")
        val headers = listOf(metadata, agent, HttpHeader("Cookie", "page=secret"))
        val tracks = nativePreviewAudioTracks(headers)
        assertEquals(listOf("en", "pt-br"), tracks.map { it.language })
        assertEquals("https://cdn/br", tracks.last().url)
        assertTrue(tracks.all { it.headers == listOf(agent) })
        assertEquals(listOf(agent), sanitizePreviewHeaders(headers))
        assertTrue(nativePreviewAudioTracks(listOf(metadata.copy(value = "invalid"))).isEmpty())
        assertEquals("Portuguese (Brazil)", audioLanguageName("pt-br", Locale.ENGLISH))
    }

    @Test
    fun youtubePreviewKeepsOneAudioSourcePerLanguageAlongsideMuxedAndDashVideo() {
        val preview = YtdlpCarouselParser.extractPreviewStreams(JSONObject("""
            {"cookies":"page=secret","formats":[
              {"url":"https://cdn/muxed","height":360,"ext":"mp4","vcodec":"avc1","acodec":"aac"},
              {"url":"https://cdn/dash","height":720,"ext":"mp4","vcodec":"avc1","acodec":"none"},
              {"url":"https://cdn/id-low","language":"id","vcodec":"none","ext":"m4a","abr":64},
              {"url":"https://cdn/id","language":"ID","vcodec":"none","ext":"m4a","abr":192,
               "http_headers":{"User-Agent":"Dub client"},"cookies":"dub=only"},
              {"url":"https://cdn/en","language":"en","vcodec":"none","ext":"m4a","abr":96,
               "language_preference":10,"cookies":"en=only"},
              {"url":"https://cdn/fr","language":"fr","vcodec":"none","ext":"m4a","has_drm":true},
              {"url":"https://cdn/unknown","language":null,"vcodec":"none","ext":"m4a"}
            ]}
        """))
        val info = YtdlpMediaInfo(
            sourceUrl = "https://youtu.be/example", platformLabel = "YouTube", title = "Example",
            uploader = null, durationSec = null, isPlaylist = false, playlistCount = 0,
            hasSubtitles = false, options = emptyList(), previewQualities = preview.qualities,
            previewAudioTracks = preview.audioTracks, previewHeaders = preview.headers,
        )
        val slide = buildYtdlpPreviewPayload(info)!!.slides.single()
        assertEquals(listOf("en", "id"), slide.audioTracks.map { it.language })
        assertEquals("https://cdn/en", slide.qualities.first().audioUrl)
        assertEquals(null, slide.qualities.last().audioUrl)
        val dub = slide.audioTracks.last()
        assertEquals("https://cdn/id", dub.url)
        assertEquals(setOf("Dub client", "dub=only"), dub.headers.map { it.value }.toSet())
        assertTrue(slide.headers.isEmpty())
        assertEquals(dub, slide.resolveAudioTrack("id"))
        val renewed = dub.copy(url = "https://cdn/renewed", headers = emptyList())
        val fresh = slide.copy(audioTracks = listOf(renewed, slide.audioTracks.first()))
        assertEquals(renewed, fresh.resolveAudioTrack("id"))
        assertEquals(renewed, fresh.resolveAudioTrack("missing"))
        assertEquals(null, fresh.resolveAudioTrack(null))
        assertEquals(null, slide.copy(audioTracks = listOf(dub)).resolveAudioTrack("id"))
    }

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

    @Test
    fun separatesAudioAndVideoCredentialsAndNeverInheritsPageCookies() {
        val input = JSONObject("""{
            "cookies":"page=secret",
            "formats":[
              {"url":"https://v.fbcdn.net/720.mp4","ext":"mp4","height":720,"vcodec":"avc1","acodec":"none","cookies":"video=ok"},
              {"url":"https://v.fbcdn.net/480.mp4","ext":"mp4","height":480,"vcodec":"avc1","acodec":"aac"},
              {"url":"https://a.fbcdn.net/track.m4a","ext":"m4a","vcodec":"none","acodec":"aac","cookies":"audio=ok"}
            ]
        }""")
        val (streams, shared) = YtdlpCarouselParser.extractPreviewStreams(input)
        assertTrue(shared.isEmpty())
        assertEquals("video=ok", streams.first().headers.single().value)
        assertEquals("audio=ok", streams.first().audioHeaders.single().value)
        assertTrue(streams.last().headers.isEmpty())
        assertTrue(streams.last().audioHeaders.isEmpty())
    }

    @Test
    fun refreshesExpiredUrlsButNotRateLimitsOrServerErrors() {
        listOf(401, 403, 404, 410).forEach { assertTrue(shouldRefreshPreview(it)) }
        listOf(null, 400, 429, 500).forEach { assertFalse(shouldRefreshPreview(it)) }
    }
}
