package com.toothpick.downloader.hybrid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.toothpick_core.MediaCategory
import uniffi.toothpick_core.Platform

class YtdlpCarouselParserTest {

    @Test
    fun parsesInstagramMixedCarouselFromYtdlpPlaylistJson() {
        val raw = """
            {
              "_type": "playlist",
              "extractor_key": "Instagram",
              "title": "Post by google",
              "uploader": "Google",
              "uploader_id": "google",
              "entries": [
                {
                  "id": "slide_1",
                  "thumbnails": [
                    {"url": "https://scontent.cdninstagram.com/v/s1_low.jpg", "width": 640, "height": 800},
                    {"url": "https://scontent.cdninstagram.com/v/s1_hd.jpg", "width": 1080, "height": 1350}
                  ],
                  "http_headers": {
                    "User-Agent": "Mozilla/5.0",
                    "Cookie": "sessionid=secret",
                    "Authorization": "Bearer secret"
                  }
                },
                {
                  "id": "slide_2",
                  "thumbnail": "https://scontent.cdninstagram.com/v/s2_poster.jpg",
                  "formats": [
                    {"url": "https://scontent.cdninstagram.com/v/s2_sd.mp4", "ext": "mp4", "width": 540, "height": 960},
                    {"url": "https://scontent.cdninstagram.com/v/s2_hd.mp4", "ext": "mp4", "width": 1080, "height": 1920}
                  ]
                },
                {
                  "id": "slide_3",
                  "thumbnail": "https://scontent.cdninstagram.com/v/s3_poster.jpg",
                  "formats": [
                    {"url": "https://scontent.cdninstagram.com/v/s3_dash_v.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "width": 1080, "height": 1920},
                    {"url": "https://scontent.cdninstagram.com/v/s3_dash_a.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a", "abr": 128}
                  ]
                }
              ]
            }
        """.trimIndent()

        val url = "https://www.instagram.com/p/DgdL5zPmjFX/?lqvp=emp6aTg3OHVzOHl6"
        val media = YtdlpCarouselParser.tryParseSocialCarouselOrPhoto(url, JSONObject(raw))
        assertNotNull(media)
        media!!

        assertEquals(Platform.INSTAGRAM, media.platform)
        assertEquals("Post by google", media.title)
        assertEquals("@google", media.author)
        assertEquals("https://scontent.cdninstagram.com/v/s1_hd.jpg", media.thumbnailUrl)
        assertTrue(isCarouselItems(media.items))

        // Slide 1 photo + Slide 2 muxed video + Slide 3 DASH video + Slide 3 separate audio
        assertEquals(4, media.items.size)

        val slide1 = media.items[0]
        assertEquals(MediaCategory.PHOTO, slide1.category)
        assertEquals("https://scontent.cdninstagram.com/v/s1_hd.jpg", slide1.url)
        assertTrue(slide1.qualityLabel.startsWith("Slide 1"))
        assertFalse(slide1.headers.any { it.name.equals("Cookie", true) || it.name.equals("Authorization", true) })

        val slide2 = media.items[1]
        assertEquals(MediaCategory.VIDEO, slide2.category)
        assertEquals("https://scontent.cdninstagram.com/v/s2_hd.mp4", slide2.url)
        assertEquals("https://scontent.cdninstagram.com/v/s2_poster.jpg", assetThumbnailUrl(slide2))
        assertNull(assetYtdlpSlideTarget(slide2))

        val slide3Vid = media.items[2]
        assertEquals(MediaCategory.VIDEO, slide3Vid.category)
        assertEquals(url to 3, assetYtdlpSlideTarget(slide3Vid))
        assertEquals("https://scontent.cdninstagram.com/v/s3_poster.jpg", assetThumbnailUrl(slide3Vid))

        val slide3Audio = media.items[3]
        assertEquals(MediaCategory.AUDIO, slide3Audio.category)
        assertEquals("https://scontent.cdninstagram.com/v/s3_dash_a.m4a", slide3Audio.url)
        assertTrue(slide3Audio.isAudioOnly)
    }

    @Test
    fun keepsYouTubePlaylistsOnStandardYtdlpFlowWithFallbackThumb() {
        val raw = """
            {
              "_type": "playlist",
              "extractor_key": "YoutubeTab",
              "title": "My Playlist",
              "entries": [
                {"id": "abc", "thumbnail": "https://i.ytimg.com/vi/abc/hqdefault.jpg"}
              ]
            }
        """.trimIndent()
        val obj = JSONObject(raw)
        assertNull(YtdlpCarouselParser.tryParseSocialCarouselOrPhoto("https://www.youtube.com/playlist?list=PL123", obj))
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", YtdlpCarouselParser.fallbackPlaylistThumbnail(obj))
    }

    @Test
    fun convertsSingleSocialPhotoFallbackToNativePhoto() {
        val raw = """
            {
              "extractor_key": "Instagram",
              "title": "Single photo post",
              "uploader_id": "google",
              "thumbnails": [
                {"url": "https://scontent.cdninstagram.com/v/photo_orig.jpg", "width": 1080, "height": 1350}
              ]
            }
        """.trimIndent()
        val media = YtdlpCarouselParser.tryParseSocialCarouselOrPhoto(
            "https://www.instagram.com/p/SINGLE123/",
            JSONObject(raw),
        )
        assertNotNull(media)
        assertEquals(1, media!!.items.size)
        assertEquals(MediaCategory.PHOTO, media.items.single().category)
        assertEquals("https://scontent.cdninstagram.com/v/photo_orig.jpg", media.items.single().url)
    }

    @Test
    fun extractsMultiQualityDashPreviewStreamsWithAudioForReels() {
        val raw = """
            {
              "extractor_key": "FacebookReel",
              "title": "Cool Reel",
              "thumbnail": "https://scontent.fbcdn.net/v/poster.jpg",
              "formats": [
                {"url": "https://video.fbcdn.net/v/720.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "width": 720, "height": 1280, "tbr": 1200},
                {"url": "https://video.fbcdn.net/v/1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "width": 1080, "height": 1920, "tbr": 2800},
                {"url": "https://video.fbcdn.net/v/audio.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a", "abr": 128}
              ]
            }
        """.trimIndent()
        val (streams, _) = YtdlpCarouselParser.extractPreviewStreams(JSONObject(raw))
        assertEquals(2, streams.size)
        assertEquals(1080, streams[0].height)
        assertEquals("https://video.fbcdn.net/v/1080.mp4", streams[0].videoUrl)
        assertEquals("https://video.fbcdn.net/v/audio.m4a", streams[0].audioUrl)
        assertEquals(720, streams[1].height)
        assertEquals("https://video.fbcdn.net/v/720.mp4", streams[1].videoUrl)
        assertEquals("https://video.fbcdn.net/v/audio.m4a", streams[1].audioUrl)
    }

    @Test
    fun neverTurnsReelUrlIntoPhotoWhenFormatsMissing() {
        val raw = """
            {
              "extractor_key": "Instagram",
              "title": "Reel without formats",
              "thumbnails": [{"url": "https://scontent.cdninstagram.com/v/cover.jpg", "width": 1080, "height": 1920}]
            }
        """.trimIndent()
        val media = YtdlpCarouselParser.tryParseSocialCarouselOrPhoto(
            "https://www.instagram.com/reel/DhjXvaFhXfE/",
            JSONObject(raw),
        )
        assertNull(media)
    }
}
