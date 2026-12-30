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
    fun stripsMetaByteRangeChunkParamsAndDeduplicatesToFullVideo() {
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
        assertEquals("MP4 Video", res1.label)
        assertEquals("Cool Reel on Instagram.mp4", res1.suggestedFilename)
        assertEquals("https://www.instagram.com/reel/DhefKJAy7Ao/", res1.referer)
    }

    @Test
    fun detectsMetaDashAudioTrackFromEfgTag() {
        val efg = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"vencode_tag":"dash_ln_heaac_vbr3_audio"}""".toByteArray())
        val audioUrl = "https://scontent.cdninstagram.com/v/t50.2886-16/audio123.mp4?efg=$efg&bytestart=0&byteend=65535"

        val res = SnifferUrlHelper.inspectSniffedRequest(
            rawUrl = audioUrl,
            acceptHeader = "*/*",
            pageTitle = "Reel Sound",
            pageUrl = "https://www.instagram.com/reel/abc/",
            refererHeader = "https://www.instagram.com/",
            userAgent = "UA",
            cookie = null,
        )

        assertNotNull(res)
        assertTrue(res!!.isAudio)
        assertEquals("M4A Audio", res.label)
        assertEquals("Reel Sound_audio.m4a", res.suggestedFilename)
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
}
