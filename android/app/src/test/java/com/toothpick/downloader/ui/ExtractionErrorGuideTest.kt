package com.toothpick.downloader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionErrorGuideTest {

    @Test
    fun explainsInstagramFollowersOnlyErrorWithStepByStepAndSignIn() {
        val raw = "ERROR: [Instagram] C01QYp7S5CgZYnAm0TXj7RKxPXGe8CIGu5pFww0: This content is only available for registered users who follow this account. Use --cookies-from-browser or --cookies for the authentication."
        val guide = ExtractionErrorGuide.build(
            url = "https://www.instagram.com/p/C01QYp7S5CgZYnAm0TXj7RKxPXGe8CIGu5pFww0/",
            rawError = raw,
            hasSavedAccountForPlatform = false,
        )

        assertEquals(ExtractionErrorKind.LOGIN_REQUIRED, guide.kind)
        assertEquals("instagram", guide.loginPlatform?.key)
        assertEquals("Sign in to Instagram", guide.loginActionLabel)
        assertTrue(guide.steps.size >= 3)
        assertTrue(guide.steps.any { "follow" in it.lowercase() })
        assertFalse(guide.allowDirectDownload)
    }

    @Test
    fun classifiesInstagramAudienceRestrictedReelAsLoginRequired() {
        val raw = "ERROR: [Instagram] DhjXvaFhXfE: This content isn't available to everyone: It can't be seen by certain audiences."
        val guide = ExtractionErrorGuide.build(
            url = "https://www.instagram.com/reel/DhjXvaFhXfE/?lqvp=ZTl1eTlwenlvOHAz",
            rawError = raw,
            hasSavedAccountForPlatform = false,
        )

        assertEquals(ExtractionErrorKind.LOGIN_REQUIRED, guide.kind)
        assertEquals("instagram", guide.loginPlatform?.key)
        assertEquals("Sign in to Instagram", guide.loginActionLabel)
        assertTrue(guide.summary.contains("audience", ignoreCase = true))
        assertFalse(guide.allowDirectDownload)
    }

    @Test
    fun adaptsStepsWhenAccountAlreadySaved() {
        val guide = ExtractionErrorGuide.build(
            url = "https://www.instagram.com/p/PRIVATE123/",
            rawError = "ERROR: [Instagram] This content is only available for registered users who follow this account.",
            hasSavedAccountForPlatform = true,
            savedAccountCountForPlatform = 2,
        )

        assertEquals(ExtractionErrorKind.LOGIN_REQUIRED, guide.kind)
        assertEquals("Re-login / Add Instagram", guide.loginActionLabel)
        assertTrue(guide.steps.any { "auto" in it.lowercase() })
    }

    @Test
    fun coversAllSupportedSocialMediaPlatforms() {
        val cases = listOf(
            Triple("https://www.facebook.com/groups/123/posts/456", "ERROR: [Facebook] Login required to view private group", "facebook"),
            Triple("https://x.com/user/status/123456", "ERROR: [twitter] Protected tweet, authentication required", "twitter"),
            Triple("https://www.threads.net/@user/post/ABC", "HTTP Error 401: Unauthorized", "threads"),
            Triple("https://www.youtube.com/watch?v=abc123", "ERROR: [youtube] Sign in to confirm you're not a bot. Use --cookies-from-browser", "youtube"),
            Triple("https://www.tiktok.com/@user/video/12345", "ERROR: [TikTok] Private video, login required", "tiktok"),
            Triple("https://www.reddit.com/r/privatesub/comments/xyz", "ERROR: [Reddit] HTTP Error 403: private subreddit", "reddit"),
        )

        for ((url, err, expectedKey) in cases) {
            val guide = ExtractionErrorGuide.build(url, err, hasSavedAccountForPlatform = false)
            assertEquals("Failed for $expectedKey", ExtractionErrorKind.LOGIN_REQUIRED, guide.kind)
            assertEquals("Wrong platform for $url", expectedKey, guide.loginPlatform?.key)
            assertNotNull("Expected sign-in label for $expectedKey", guide.loginActionLabel)
            assertTrue("Expected step-by-step instructions for $expectedKey", guide.steps.size >= 3)
            assertFalse("Should not suggest direct download for login wall on $expectedKey", guide.allowDirectDownload)
        }
    }

    @Test
    fun handlesRateLimitAndGenericLoginWebsites() {
        val rateLimited = ExtractionErrorGuide.build(
            url = "https://www.instagram.com/p/DgdL5zPmjFX/",
            rawError = "HTTP Error 429: Too Many Requests — Please wait a few minutes",
            hasSavedAccountForPlatform = false,
        )
        assertEquals(ExtractionErrorKind.RATE_LIMITED, rateLimited.kind)
        assertEquals("instagram", rateLimited.loginPlatform?.key)
        assertTrue(rateLimited.steps.isNotEmpty())

        val generic = ExtractionErrorGuide.build(
            url = "https://private-courses.example.com/lesson/1",
            rawError = "ERROR: Use --cookies for authentication",
            hasSavedAccountForPlatform = false,
        )
        assertEquals(ExtractionErrorKind.LOGIN_REQUIRED, generic.kind)
        assertNull(generic.loginPlatform)
        assertTrue(generic.suggestSniffer)
        assertTrue(generic.suggestSettingsCookies)
    }
}
