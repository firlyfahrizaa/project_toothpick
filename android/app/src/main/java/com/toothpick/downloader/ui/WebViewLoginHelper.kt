package com.toothpick.downloader.ui

import java.net.URI
import java.util.Locale

object WebViewLoginHelper {

    /**
     * Firefox Mobile User-Agent for Google OAuth / Sign-In pages.
     * Avoids Google's "This browser or app may not be secure" block triggered by Android WebView's
     * `; wv` marker or spoofed Chrome User-Agent / Sec-CH-UA mismatches.
     */
    const val GOOGLE_AUTH_SAFE_UA =
        "Mozilla/5.0 (Android 14; Mobile; rv:136.0) Gecko/136.0 Firefox/136.0"

    const val FALLBACK_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    private val GOOGLE_AUTH_HOSTS = listOf(
        "accounts.google.com",
        "accounts.youtube.com",
        "myaccount.google.com",
        "gds.google.com",
        "accounts.googleusercontent.com",
    )

    fun isGoogleAuthUrl(rawUrl: String?): Boolean {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return false
        val host = runCatching { URI(url).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        if (host.isEmpty()) return false
        return GOOGLE_AUTH_HOSTS.any { h -> host == h || host.endsWith(".$h") }
    }

    /**
     * Removes Android WebView tokens (`; wv` and `Version/4.0 `) from the system WebView UA so
     * social login pages see the phone's genuine Chromium version without WebView flags.
     */
    fun sanitizeWebViewUserAgent(defaultUa: String?): String {
        val raw = defaultUa?.trim().orEmpty()
        if (raw.isEmpty()) return FALLBACK_MOBILE_UA
        val cleaned = raw
            .replace("; wv)", ")")
            .replace("; wv;", ";")
            .replace(Regex("""\bVersion/\d+(?:\.\d+)*\s*"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return cleaned.ifBlank { FALLBACK_MOBILE_UA }
    }

    fun userAgentForUrl(rawUrl: String?, sanitizedDefaultUa: String): String {
        return if (isGoogleAuthUrl(rawUrl)) {
            GOOGLE_AUTH_SAFE_UA
        } else {
            sanitizedDefaultUa
        }
    }
}
