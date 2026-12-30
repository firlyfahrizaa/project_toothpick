package com.toothpick.downloader.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdater.isRemoteNewer("0.2.0", "v0.3.0"))
        assertTrue(AppUpdater.isRemoteNewer("0.2.0", "v1.0.0"))
        assertFalse(AppUpdater.isRemoteNewer("0.3.0", "v0.3.0"))
        assertFalse(AppUpdater.isRemoteNewer("0.3.0", "v0.2.9"))
    }

    @Test
    fun respectsDailyDismissalAndRequiresApkAsset() {
        val newerRelease = ReleaseInfo(
            tagName = "v0.3.0",
            releaseNotes = "## Highlights\n- Fixed bug",
            apkUrl = "https://github.com/firlyfahrizaa/project_toothpick/releases/download/v0.3.0/Toothpick.apk",
            apkName = "Toothpick.apk",
            isNewer = true,
            apkSizeBytes = 60_000_000L,
        )

        assertTrue(AppUpdater.shouldShowAutoUpdatePrompt(null, "2026-12-30", newerRelease))
        assertTrue(AppUpdater.shouldShowAutoUpdatePrompt("2026-12-29", "2026-12-30", newerRelease))
        assertFalse(AppUpdater.shouldShowAutoUpdatePrompt("2026-12-30", "2026-12-30", newerRelease))
        assertFalse(
            AppUpdater.shouldShowAutoUpdatePrompt(
                null,
                "2026-12-30",
                newerRelease.copy(apkUrl = null),
            ),
        )
        assertFalse(
            AppUpdater.shouldShowAutoUpdatePrompt(
                null,
                "2026-12-30",
                newerRelease.copy(isNewer = false),
            ),
        )
    }

    @Test
    fun formatsMarkdownChangelogCleanly() {
        val formatted = AppUpdater.formatChangelogForDialog(
            "## Toothpick v0.3.0\n- **Fixed** crash in `yt-dlp`\n- Link [profile](https://github.com/firlyfahrizaa)",
        )
        assertTrue(formatted.contains("Toothpick v0.3.0"))
        assertTrue(formatted.contains("• Fixed crash in yt-dlp"))
        assertTrue(formatted.contains("• Link profile"))
        assertFalse(formatted.contains("**"))
    }
}
