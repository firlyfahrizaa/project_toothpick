package com.toothpick.downloader.ui

import com.toothpick.downloader.auth.LoginPlatform
import com.toothpick.downloader.auth.SupportedLoginPlatforms
import java.net.URI

enum class ExtractionErrorKind {
    LOGIN_REQUIRED,
    RATE_LIMITED,
    UNAVAILABLE,
    NETWORK,
    UNSUPPORTED_OR_EMPTY,
}

data class ExtractionErrorGuidance(
    val kind: ExtractionErrorKind,
    val title: String,
    val summary: String,
    val steps: List<String>,
    val loginPlatform: LoginPlatform?,
    val loginActionLabel: String?,
    val suggestSniffer: Boolean,
    val suggestSettingsCookies: Boolean,
    val allowDirectDownload: Boolean,
    val rawError: String,
)

object ExtractionErrorGuide {

    fun detectLoginPlatform(url: String, rawError: String): LoginPlatform? {
        val host = runCatching { URI(url.trim()).host?.lowercase() }.getOrNull()
        if (!host.isNullOrBlank()) {
            for (platform in SupportedLoginPlatforms.all) {
                if (platform.matchDomains.any { host == it || host.endsWith(".$it") }) {
                    return platform
                }
            }
        }
        val lowerErr = rawError.lowercase()
        return when {
            "[instagram" in lowerErr -> platformByKey("instagram")
            "[facebook" in lowerErr -> platformByKey("facebook")
            "[twitter" in lowerErr || "[x]" in lowerErr -> platformByKey("twitter")
            "[threads" in lowerErr -> platformByKey("threads")
            "[youtube" in lowerErr -> platformByKey("youtube")
            "[tiktok" in lowerErr -> platformByKey("tiktok")
            "[reddit" in lowerErr -> platformByKey("reddit")
            else -> null
        }
    }

    fun build(
        url: String,
        rawError: String,
        hasSavedAccountForPlatform: Boolean,
        savedAccountCountForPlatform: Int = if (hasSavedAccountForPlatform) 1 else 0,
    ): ExtractionErrorGuidance {
        val platform = detectLoginPlatform(url, rawError)
        val lower = rawError.lowercase()
        val kind = classifyError(lower, platform != null)
        val platformName = platform?.label ?: "this site"

        return when (kind) {
            ExtractionErrorKind.LOGIN_REQUIRED -> buildLoginGuidance(
                platform = platform,
                platformName = platformName,
                lowerError = lower,
                hasSavedAccount = hasSavedAccountForPlatform,
                savedAccountCount = savedAccountCountForPlatform,
                rawError = rawError,
            )
            ExtractionErrorKind.RATE_LIMITED -> buildRateLimitGuidance(
                platform = platform,
                platformName = platformName,
                hasSavedAccount = hasSavedAccountForPlatform,
                rawError = rawError,
            )
            ExtractionErrorKind.UNAVAILABLE -> ExtractionErrorGuidance(
                kind = kind,
                title = "Post unavailable or removed",
                summary = "This $platformName link could not be found, was deleted, or is region-locked.",
                steps = buildList {
                    add("Open the link in $platformName to verify the post still exists and is viewable.")
                    add("Copy the link again using the Share button (avoid truncated or expired links).")
                    if (platform != null && !hasSavedAccountForPlatform) {
                        add("If this is a private post, sign in to $platformName below and tap Check Link again.")
                    }
                },
                loginPlatform = platform,
                loginActionLabel = if (platform != null) {
                    if (hasSavedAccountForPlatform) "Switch / Re-login ${platform.label}" else "Sign in to ${platform.label}"
                } else {
                    null
                },
                suggestSniffer = platform == null,
                suggestSettingsCookies = false,
                allowDirectDownload = false,
                rawError = rawError,
            )
            ExtractionErrorKind.NETWORK -> ExtractionErrorGuidance(
                kind = kind,
                title = "Connection error",
                summary = "Toothpick could not reach $platformName due to a network timeout or blocked connection.",
                steps = listOf(
                    "Check your internet connection (try switching between Wi-Fi and mobile data).",
                    "If $platformName is restricted on your network, enable or disable your VPN/Private DNS.",
                    "Tap Check Link again to retry.",
                ),
                loginPlatform = null,
                loginActionLabel = null,
                suggestSniffer = false,
                suggestSettingsCookies = false,
                allowDirectDownload = platform == null,
                rawError = rawError,
            )
            ExtractionErrorKind.UNSUPPORTED_OR_EMPTY -> ExtractionErrorGuidance(
                kind = kind,
                title = if (platform != null) "Could not extract media from $platformName" else "No downloadable media detected",
                summary = if (platform != null) {
                    "$platformName did not return downloadable media for this link. It may require login, have no video/photo, or use a newer format."
                } else {
                    "No direct media stream was found on this page automatically."
                },
                steps = buildList {
                    if (platform != null) {
                        if (!hasSavedAccountForPlatform) {
                            add("If the post is private or restricted, tap \"Sign in to ${platform.label}\" below.")
                        } else {
                            add("Try switching the selected ${platform.label} account (or choose Auto) above, or re-login if the session expired.")
                        }
                        add("Tap \"Update yt-dlp\" in Settings if $platformName recently changed its format.")
                    }
                    add("Tap \"Open Sniffer\" to load the page in the built-in browser and capture hidden video/audio streams.")
                },
                loginPlatform = platform,
                loginActionLabel = if (platform != null) {
                    if (hasSavedAccountForPlatform) "Re-login ${platform.label}" else "Sign in to ${platform.label}"
                } else {
                    null
                },
                suggestSniffer = true,
                suggestSettingsCookies = platform == null,
                allowDirectDownload = platform == null,
                rawError = rawError,
            )
        }
    }

    private fun classifyError(lower: String, isSocialPlatform: Boolean): ExtractionErrorKind {
        val loginSignals = listOf(
            "--cookies-from-browser",
            "--cookies",
            "only available for registered users",
            "who follow this account",
            "isn't available to everyone",
            "is not available to everyone",
            "not available to everyone",
            "can't be seen by certain audiences",
            "certain audiences",
            "sensitive content",
            "mature content",
            "login required",
            "login_required",
            "require_login",
            "not logged in",
            "sign in to confirm",
            "confirm you're not a bot",
            "confirm your age",
            "age-restricted",
            "age restricted",
            "age-gated",
            "nsfw",
            "members-only",
            "members only",
            "join this channel",
            "private video",
            "private account",
            "protected tweet",
            "protected account",
            "this account is private",
            "must be logged in",
            "authentication",
            "session expired",
            "cookies are needed",
            "http error 401",
            "http 401",
            "http error 403",
            "http 403",
            "forbidden",
            "unauthorized",
            "quarantined",
            "private subreddit",
            "empty media response",
            "restricted",
        )
        if (loginSignals.any { it in lower }) {
            return ExtractionErrorKind.LOGIN_REQUIRED
        }

        val rateLimitSignals = listOf(
            "rate-limit",
            "rate limit",
            "too many requests",
            "http error 429",
            "http 429",
            "please wait a few minutes",
            "try again later",
            "temporarily blocked",
            "checkpoint",
        )
        if (rateLimitSignals.any { it in lower }) {
            return ExtractionErrorKind.RATE_LIMITED
        }

        val unavailableSignals = listOf(
            "http error 404",
            "http 404",
            "not found",
            "video unavailable",
            "post unavailable",
            "has been deleted",
            "was deleted",
            "removed by",
            "does not exist",
            "no longer available",
            "content isn't available",
            "geo-restricted",
            "not available in your country",
            "copyright",
            "account has been suspended",
        )
        if (unavailableSignals.any { it in lower }) {
            return ExtractionErrorKind.UNAVAILABLE
        }

        val networkSignals = listOf(
            "timed out",
            "timeout",
            "unable to resolve host",
            "failed to resolve",
            "name or service not known",
            "connection refused",
            "connection reset",
            "network is unreachable",
            "ssl",
            "tls",
            "handshake",
            "socket",
        )
        if (networkSignals.any { it in lower }) {
            return ExtractionErrorKind.NETWORK
        }

        // On Instagram/Facebook/Threads/X, generic "no downloadable media" when unauthenticated
        // often happens because the site served a login wall.
        if (isSocialPlatform && ("login" in lower || "sign in" in lower)) {
            return ExtractionErrorKind.LOGIN_REQUIRED
        }

        return ExtractionErrorKind.UNSUPPORTED_OR_EMPTY
    }

    private fun buildLoginGuidance(
        platform: LoginPlatform?,
        platformName: String,
        lowerError: String,
        hasSavedAccount: Boolean,
        savedAccountCount: Int,
        rawError: String,
    ): ExtractionErrorGuidance {
        val accessDetail = when (platform?.key) {
            "instagram" -> "an Instagram account that follows this creator or meets the post's age/audience setting"
            "facebook" -> "a Facebook account that can view this profile, reel, or private group"
            "twitter" -> "an X / Twitter account that follows this protected account or passes age verification"
            "threads" -> "a Threads account that follows this private profile"
            "youtube" -> "a Google / YouTube account (required for age-restricted, members-only, or bot-check videos)"
            "tiktok" -> "a TikTok account that can view this private or age-restricted post"
            "reddit" -> "a Reddit account with access to this private, quarantined, or NSFW community"
            else -> "an account that has permission to view this content"
        }

        val reasonHint = when {
            "available to everyone" in lowerError || "certain audiences" in lowerError ->
                "This $platformName post has an age or audience restriction, so it cannot be viewed anonymously. Sign in so $platformName can verify your account."
            "follow this account" in lowerError || "private" in lowerError || "protected" in lowerError ->
                "This $platformName post is private or followers-only, so it cannot be downloaded anonymously."
            "age" in lowerError || "nsfw" in lowerError || "sensitive" in lowerError ->
                "This $platformName content is age-restricted and requires a signed-in account."
            "bot" in lowerError ->
                "$platformName asked for account verification to confirm you are not a bot."
            "members" in lowerError || "join this channel" in lowerError ->
                "This $platformName video is members-only and requires a signed-in member account."
            else ->
                "$platformName requires you to sign in before this media can be accessed."
        }

        val steps = if (platform != null) {
            if (!hasSavedAccount) {
                listOf(
                    "Tap \"Sign in to ${platform.label}\" below (or open Settings → Accounts & Encrypted Cookies → ${platform.label} → Add).",
                    "Log in using $accessDetail.",
                    "Wait for Toothpick to automatically detect and save your encrypted session cookies.",
                    "Return here — Toothpick will re-check the link automatically (or tap Check Link) and you can download.",
                )
            } else {
                buildList {
                    if (savedAccountCount > 1) {
                        add("Select an account above that has access to this post (or choose \"Auto\" to try all saved ${platform.label} accounts).")
                    } else {
                        add("Make sure your saved ${platform.label} account actually follows/can view this post in the ${platform.label} app.")
                    }
                    add("If your login session expired or you need another account, tap \"Re-login / Add ${platform.label}\" below and sign in with $accessDetail.")
                    add("Once saved, tap Check Link again to load and download the media.")
                }
            }
        } else {
            listOf(
                "Export cookies from your browser (Netscape cookies.txt format) after logging in to the site.",
                "Go to Settings → Accounts & Encrypted Cookies → Import cookies.txt.",
                "Or tap \"Open Sniffer\" below, sign in inside the built-in browser, and capture the media stream directly.",
                "Return here and tap Check Link again.",
            )
        }

        return ExtractionErrorGuidance(
            kind = ExtractionErrorKind.LOGIN_REQUIRED,
            title = if (platform != null) "${platform.label} login required" else "Login required to download",
            summary = reasonHint,
            steps = steps,
            loginPlatform = platform,
            loginActionLabel = platform?.let {
                if (hasSavedAccount) "Re-login / Add ${it.label}" else "Sign in to ${it.label}"
            },
            suggestSniffer = platform == null,
            suggestSettingsCookies = platform == null,
            allowDirectDownload = false,
            rawError = rawError,
        )
    }

    private fun buildRateLimitGuidance(
        platform: LoginPlatform?,
        platformName: String,
        hasSavedAccount: Boolean,
        rawError: String,
    ): ExtractionErrorGuidance {
        val steps = buildList {
            if (platform != null && !hasSavedAccount) {
                add("Tap \"Sign in to ${platform.label}\" below — signed-in sessions are far less likely to be rate-limited.")
            } else if (platform != null) {
                add("Switch to another saved ${platform.label} account above, or re-login if the current session is challenged.")
            }
            add("Wait 1–2 minutes (or switch between Wi-Fi and mobile data to refresh your IP).")
            add("Tap Check Link again to retry.")
        }
        return ExtractionErrorGuidance(
            kind = ExtractionErrorKind.RATE_LIMITED,
            title = "$platformName temporarily rate-limited",
            summary = "$platformName is limiting too many requests right now.",
            steps = steps,
            loginPlatform = platform,
            loginActionLabel = platform?.let {
                if (hasSavedAccount) "Re-login / Add ${it.label}" else "Sign in to ${it.label}"
            },
            suggestSniffer = false,
            suggestSettingsCookies = false,
            allowDirectDownload = false,
            rawError = rawError,
        )
    }

    private fun platformByKey(key: String): LoginPlatform? =
        SupportedLoginPlatforms.all.firstOrNull { it.key == key }
}
