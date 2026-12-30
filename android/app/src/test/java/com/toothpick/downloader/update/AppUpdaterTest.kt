package com.toothpick.downloader.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test
    fun detectsMatchingAndMismatchedSigningCertificates() {
        val certA = setOf("3ca681134c290a6591f8a77b952f3397")
        val certB = setOf("1504d715c849d02ba0158b3e1ea7e8b5")

        assertTrue(AppUpdater.hasMatchingCertDigest(certA, certA) == true)
        assertTrue(AppUpdater.hasMatchingCertDigest(certA, certB) == false)
        assertTrue(AppUpdater.hasMatchingCertDigest(certA, certA + certB) == false)
        assertTrue(AppUpdater.hasMatchingCertDigest(certA + certB, certA) == false)
        assertTrue(AppUpdater.hasMatchingCertDigest(emptySet(), certA) == null)
        assertTrue(AppUpdater.hasMatchingCertDigest(certA, emptySet()) == null)
    }

    @Test
    fun identifiesUpdatesInRustJobSubdirectoriesOnly() {
        val dir = File("downloads/updates")
        assertTrue(AppUpdater.isStagedUpdate(dir, "job", File("downloads/updates/job/update.apk")))
        assertFalse(AppUpdater.isStagedUpdate(dir, "job", File("downloads/job/update.apk")))
        assertFalse(AppUpdater.isStagedUpdate(dir, "job", File("downloads/updates/other/update.apk")))
    }
}
