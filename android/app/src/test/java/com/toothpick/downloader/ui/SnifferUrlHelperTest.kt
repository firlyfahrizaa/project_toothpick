package com.toothpick.downloader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SnifferUrlHelperTest {

    @Test
    fun rewritesInstagramApplinkIntentToHttpsWebUrl() {
        val intent = "intent://applink.instagram.com/reel/DhefKJAy7Ao/?ig_mid=123#Intent;package=com.instagram.android;scheme=https;end"
        val action = SnifferUrlHelper.resolveNavigationOverride(intent)
        assertTrue(action is SnifferNavAction.LoadFallback)
        assertEquals(
            "https://www.instagram.com/reel/DhefKJAy7Ao/?ig_mid=123",
            (action as SnifferNavAction.LoadFallback).url,
        )
    }

    @Test
    fun extractsBrowserFallbackUrlFromIntent() {
        val intent = "intent://example.com/v/1#Intent;scheme=https;S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fwatch%3Fv%3D1;end"
        val action = SnifferUrlHelper.resolveNavigationOverride(intent)
        assertTrue(action is SnifferNavAction.LoadFallback)
        assertEquals(
            "https://example.com/watch?v=1",
            (action as SnifferNavAction.LoadFallback).url,
        )
    }

    @Test
    fun blocksUnknownExternalAppSchemes() {
        assertEquals(SnifferNavAction.Block, SnifferUrlHelper.resolveNavigationOverride("instagram://reel/123"))
        assertEquals(SnifferNavAction.Block, SnifferUrlHelper.resolveNavigationOverride("fb://watch/123"))
        assertEquals(SnifferNavAction.Block, SnifferUrlHelper.resolveNavigationOverride("snssdk1233://aweme/123"))
        assertEquals(SnifferNavAction.Allow, SnifferUrlHelper.resolveNavigationOverride("https://www.instagram.com/reel/123/"))
    }

    @Test
    fun stripsMetaByteRangeChunkParamsAndDetectsDashVideoOnlyAndHeight() {
        val chunk1 = "https://scontent.cdninstagram.com/v/t50.2886-16/AQOTdISiz.mp4?efg=eyJ2ZW5jb2RlX3RhZyI6InZ0c192b2RfdXJsZ2VuLmNsaXBzLmMyLjcyMC5iYXNlbGluZSJ9&bytestart=0&byteend=504218&oe=1234"
        val chunk2 = "https://scontent.cdninstagram.com/v/t50.2886-16/AQOTdISiz.mp4?efg=eyJ2ZW5jb2RlX3RhZyI6InZ0c192b2RfdXJsZ2VuLmNsaXBzLmMyLjcyMC5iYXNlbGluZSJ9&bytestart=504219&byteend=1008436&oe=1234"

        val res1 = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = chunk1,
            acceptHeader = "*/*",
            pageTitle = "Cool Reel on Instagram",
            pageUrl = "https://www.instagram.com/reel/DhefKJAy7Ao/",
            refererHeader = null,
            userAgent = "UA",
            cookie = "sessionid=abc",
        )
        val res2 = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = chunk2,
            acceptHeader = "*/*",
            pageTitle = "Cool Reel on Instagram",
            pageUrl = "https://www.instagram.com/reel/DhefKJAy7Ao/",
            refererHeader = null,
            userAgent = "UA",
            cookie = "sessionid=abc",
        )

        assertNotNull(res1)
        assertNotNull(res2)
        assertEquals(res1!!.url, res2!!.url)
        assertFalse(res1.url.contains("bytestart"))
        assertFalse(res1.url.contains("byteend"))
        assertEquals(SniffedTrackKind.VIDEO_ONLY, res1.trackKind)
        assertEquals(720, res1.height)
        assertEquals("720p MP4 Video Only", res1.label)
        assertEquals("Cool Reel on Instagram.mp4", res1.suggestedFilename)
        assertEquals("https://www.instagram.com/reel/DhefKJAy7Ao/", res1.referer)
    }

    @Test
    fun detectsMetaDashAudioTrackFromEfgTagAndPairsWithVideoOnly() {
        val page = "https://www.instagram.com/reel/abc/"
        val videoEfg = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"vencode_tag":"dash_h264-basic-gen2_1080p"}""".toByteArray())
        val audioEfg = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"vencode_tag":"dash_ln_heaac_vbr3_audio"}""".toByteArray())

        val videoRes = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://scontent.cdninstagram.com/v/t50.2886-16/video1080.mp4?efg=$videoEfg&bytestart=0&byteend=65535",
            acceptHeader = "*/*",
            pageTitle = "Reel Sound",
            pageUrl = page,
            refererHeader = "https://www.instagram.com/",
            userAgent = "UA",
            cookie = null,
        )!!
        val audioRes = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://scontent.cdninstagram.com/v/t50.2886-16/audio123.mp4?efg=$audioEfg&bytestart=0&byteend=65535",
            acceptHeader = "*/*",
            pageTitle = "Reel Sound",
            pageUrl = page,
            refererHeader = "https://www.instagram.com/",
            userAgent = "UA",
            cookie = null,
        )!!

        assertEquals(SniffedTrackKind.VIDEO_ONLY, videoRes.trackKind)
        assertEquals(1080, videoRes.height)
        assertTrue(audioRes.isAudio)
        assertEquals(SniffedTrackKind.AUDIO_ONLY, audioRes.trackKind)
        assertEquals(128, audioRes.bitrateKbps)
        assertEquals("M4A Audio · 128 kbps", audioRes.label)
        assertEquals("Reel Sound_audio.m4a", audioRes.suggestedFilename)

        val all = listOf(videoRes, audioRes)
        // With paired audio present, all 3 modes should be available and default to VIDEO_WITH_AUDIO
        val modes = SnifferUrlHelper.availableModesFor(videoRes, all)
        assertEquals(
            setOf(
                SnifferDownloadMode.VIDEO_WITH_AUDIO,
                SnifferDownloadMode.VIDEO_ONLY,
                SnifferDownloadMode.AUDIO_ONLY,
            ),
            modes,
        )
        assertEquals(SnifferDownloadMode.VIDEO_WITH_AUDIO, SnifferUrlHelper.defaultModeFor(videoRes, all))

        val vaChoices = SnifferUrlHelper.buildQualityChoices(videoRes, all, SnifferDownloadMode.VIDEO_WITH_AUDIO)
        assertEquals(1, vaChoices.size)
        assertTrue(vaChoices[0].hasSound)
        assertEquals(audioRes.url, vaChoices[0].pairedAudio?.url)
        assertTrue(vaChoices[0].soundSummary.contains("Video + Sound"))

        // Without paired audio, video-only should report only VIDEO_ONLY mode
        val soloModes = SnifferUrlHelper.availableModesFor(videoRes, listOf(videoRes))
        assertEquals(setOf(SnifferDownloadMode.VIDEO_ONLY), soloModes)
        assertEquals(SnifferDownloadMode.VIDEO_ONLY, SnifferUrlHelper.defaultModeFor(videoRes, listOf(videoRes)))

        // Sound only should include Original Audio + 3 MP3 quality options
        val audioChoices = SnifferUrlHelper.buildQualityChoices(videoRes, all, SnifferDownloadMode.AUDIO_ONLY)
        assertEquals(4, audioChoices.size)
        assertEquals("original", audioChoices[0].audioFormat)
        assertEquals(listOf(320, 192, 128), audioChoices.drop(1).map { it.audioBitrateKbps })
    }

    @Test
    fun classifiesGoogleVideoAndRedditDashTracksAccurately() {
        val ytMuxed = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://rr1---sn.googlevideo.com/videoplayback?itag=22&mime=video%2Fmp4&range=0-1000",
            acceptHeader = "*/*",
            pageTitle = "YouTube Clip",
            pageUrl = "https://www.youtube.com/watch?v=abc",
            refererHeader = null,
            userAgent = "UA",
            cookie = null,
        )!!
        assertEquals(SniffedTrackKind.VIDEO_WITH_AUDIO, ytMuxed.trackKind)
        assertEquals(720, ytMuxed.height)

        val ytVideoOnly = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://rr1---sn.googlevideo.com/videoplayback?itag=137&mime=video%2Fmp4&range=0-1000",
            acceptHeader = "*/*",
            pageTitle = "YouTube Clip",
            pageUrl = "https://www.youtube.com/watch?v=abc",
            refererHeader = null,
            userAgent = "UA",
            cookie = null,
        )!!
        assertEquals(SniffedTrackKind.VIDEO_ONLY, ytVideoOnly.trackKind)
        assertEquals(1080, ytVideoOnly.height)

        val ytAudioOnly = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&mime=audio%2Fwebm&range=0-1000",
            acceptHeader = "*/*",
            pageTitle = "YouTube Clip",
            pageUrl = "https://www.youtube.com/watch?v=abc",
            refererHeader = null,
            userAgent = "UA",
            cookie = null,
        )!!
        assertEquals(SniffedTrackKind.AUDIO_ONLY, ytAudioOnly.trackKind)
        assertEquals(160, ytAudioOnly.bitrateKbps)

        val redditVid = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = "https://v.redd.it/abc123/DASH_720.mp4",
            acceptHeader = "*/*",
            pageTitle = "Reddit Clip",
            pageUrl = "https://www.reddit.com/r/videos/comments/abc/",
            refererHeader = null,
            userAgent = "UA",
            cookie = null,
        )!!
        assertEquals(SniffedTrackKind.VIDEO_ONLY, redditVid.trackKind)
        assertEquals(720, redditVid.height)
    }

    @Test
    fun parsesHlsAndDashManifestQualitiesAndAudioPresence() {
        val hls = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO="aud"
            1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=720x1280,AUDIO="aud"
            720_vertical.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO="aud"
            360.m3u8
        """.trimIndent()

        val hlsInfo = SnifferUrlHelper.parseHlsMasterPlaylist(hls)
        assertTrue(hlsInfo.hasAudio)
        assertEquals(listOf(1080, 720, 360), hlsInfo.heights)

        val mpd = """
            <MPD>
              <Period>
                <AdaptationSet mimeType="video/mp4">
                  <Representation id="1" width="1920" height="1080"/>
                  <Representation id="2" width="1280" height="720"/>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4">
                  <Representation id="3" bandwidth="128000"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val mpdInfo = SnifferUrlHelper.parseDashMpdManifest(mpd)
        assertTrue(mpdInfo.hasAudio)
        assertEquals(listOf(1080, 720), mpdInfo.heights)
    }

    @Test
    fun ignoresStaticAssetsAndNonMediaRequests() {
        assertNull(
            SnifferUrlHelper.inspectSniffedRequest(
                rawUrl = "https://static.cdninstagram.com/rsrc.php/bundle.js",
                acceptHeader = "*/*",
                pageTitle = "Instagram",
                pageUrl = "https://www.instagram.com/",
                refererHeader = null,
                userAgent = "UA",
                cookie = null,
            ),
        )
        assertNull(
            SnifferUrlHelper.inspectSniffedRequest(
                rawUrl = "blob:https://www.instagram.com/1234-5678",
                acceptHeader = "video/mp4",
                pageTitle = "Instagram",
                pageUrl = "https://www.instagram.com/",
                refererHeader = null,
                userAgent = "UA",
                cookie = null,
            ),
        )
    }

    @Test
    fun neverPairsAcrossPagesOrDifferentMediaIds() {
        val video = SniffedResource("https://v.redd.it/item/video.mp4", "video", false,
            pageUrl = "https://reddit.com/feed", trackKind = SniffedTrackKind.VIDEO_ONLY)
        val audio = video.copy(url = "https://v.redd.it/item/audio.m4a", trackKind = SniffedTrackKind.AUDIO_ONLY)
        val wrong = listOf(audio.copy(pageUrl = "https://reddit.com/other"),
            audio.copy(url = "https://v.redd.it/other/audio.m4a"))
        assertNull(SnifferUrlHelper.findBestPairedAudio(video, wrong))
        assertTrue(SnifferUrlHelper.relatedAudioTracks(video, wrong).isEmpty())
        assertEquals(audio, SnifferUrlHelper.findBestPairedAudio(video, wrong + audio))
        assertNull(SnifferUrlHelper.findBestPairedAudio(video.copy(pageUrl = null), listOf(audio.copy(pageUrl = null))))
    }

    @Test
    fun doesNotForwardCookiesOverHttp() {
        val item = SniffedResource("http://cdn.test/a.mp4", "video", false, cookie = "sid=test")
        assertTrue(item.toHeaders().none { it.name.equals("cookie", true) })
        assertEquals("sid=test", item.copy(url = "https://cdn.test/a.mp4").toHeaders().single().value)
    }

    @Test
    fun readsShortManifestChunksAndRejectsTruncation() {
        val manifest = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO"
        val chunks = object : java.io.StringReader(manifest) {
            override fun read(buf: CharArray, off: Int, len: Int) = super.read(buf, off, minOf(len, 3))
        }
        assertEquals(manifest, SnifferMediaProbe.readManifest(chunks, manifest.length))
        assertNull(SnifferMediaProbe.readManifest(manifest.reader(), manifest.length - 1))
    }
}
