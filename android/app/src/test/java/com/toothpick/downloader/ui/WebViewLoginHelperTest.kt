package com.toothpick.downloader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewLoginHelperTest {

    @Test
    fun selectsGoogleAuthSafeUaForGoogleSignInHosts() {
        val chromeUa = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
        assertEquals(
            WebViewLoginHelper.GOOGLE_AUTH_SAFE_UA,
            WebViewLoginHelper.userAgentForUrl("https://accounts.google.com/o/oauth2/v2/auth?client_id=123", chromeUa),
        )
        assertEquals(
            WebViewLoginHelper.GOOGLE_AUTH_SAFE_UA,
            WebViewLoginHelper.userAgentForUrl("https://accounts.youtube.com/accounts/SetSID", chromeUa),
        )
        assertEquals(
            chromeUa,
            WebViewLoginHelper.userAgentForUrl("https://www.tiktok.com/login", chromeUa),
        )
    }

    @Test
    fun stripsAndroidWebViewMarkersFromDefaultUa() {
        val rawWv = "Mozilla/5.0 (Linux; Android 14; SM-S918B Build/UP1A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.6998.135 Mobile Safari/537.36"
        val cleaned = WebViewLoginHelper.sanitizeWebViewUserAgent(rawWv)
        assertFalse(cleaned.contains("; wv"))
        assertFalse(cleaned.contains("Version/4.0"))
        assertTrue(cleaned.contains("Chrome/134.0.6998.135"))
    }
}
