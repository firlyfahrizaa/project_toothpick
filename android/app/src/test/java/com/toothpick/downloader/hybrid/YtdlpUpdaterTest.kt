package com.toothpick.downloader.hybrid

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class YtdlpUpdaterTest {
    @get:Rule val folder = TemporaryFolder()
    private val stable = YtdlpChannel.STABLE
    private val nightly = YtdlpChannel.NIGHTLY
    private val version = "2026.01.01"
    private val url = "https://github.com/yt-dlp/yt-dlp/releases/download/$version/yt-dlp"
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" // SHA-256 of abc
    private val release = YtdlpRelease(version, url, 3, digest)

    private fun metadata(link: String = url, checksum: String = "sha256:$digest"): JSONObject {
        val asset = JSONObject().put("name", "yt-dlp").put("size", 3)
            .put("browser_download_url", link).put("digest", checksum)
        return JSONObject().put("tag_name", version).put("assets", JSONArray().put(asset))
    }

    @Test fun restoresLastSuccessfulChannelAndMigratesLegacyTags() {
        assertEquals(stable, YtdlpChannel.restore(null, null))
        assertEquals(stable, YtdlpChannel.restore(null, "$version.1"))
        assertEquals(nightly, YtdlpChannel.restore(null, "$version.012345"))
        assertEquals(nightly, YtdlpChannel.restore("NIGHTLY", null))
        assertEquals(stable, YtdlpChannel.restore("STABLE", "$version.012345"))
    }

    @Test fun acceptsOnlyMatchingOfficialAssetAndChecksum() {
        assertEquals(release, YtdlpRelease.parse(stable, metadata()))
        assertTrue(runCatching { YtdlpRelease.parse(nightly, metadata()) }.isFailure)
        assertTrue(runCatching { YtdlpRelease.parse(stable, metadata("https://example.com/yt-dlp")) }.isFailure)
        assertTrue(runCatching { YtdlpRelease.parse(stable, metadata(checksum = "")) }.isFailure)
    }

    @Test fun invalidDownloadLeavesExistingEngineIntact() = runBlocking {
        val binary = folder.newFile("yt-dlp").apply { writeText("old") }
        val updater = YtdlpUpdater(binary)
        for (bytes in listOf("ab", "abcd", "xyz")) {
            assertTrue(runCatching { updater.stageAndInstall(release, bytes.byteInputStream()) {} }.isFailure)
            assertEquals("old", binary.readText())
            assertFalse(folder.root.resolve("yt-dlp.pending").exists())
        }
    }

    @Test fun waitsForReadersWithoutBlockingNewInspectionsAndCleansUpOnCancel() = runBlocking {
        val binary = folder.newFile("yt-dlp").apply { writeText("old") }
        val updater = YtdlpUpdater(binary)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val reader = async(Dispatchers.IO) {
            updater.runWithBinary {
                started.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                assertEquals("old", binary.readText())
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                updater.stageAndInstall(release, "abc".byteInputStream()) {}
            }
            cancelled.cancelAndJoin()
            assertFalse(folder.root.resolve("yt-dlp.pending").exists())
            val install = async(start = CoroutineStart.UNDISPATCHED) {
                updater.stageAndInstall(release, "abc".byteInputStream()) {}
            }
            assertFalse(install.isCompleted)
            assertEquals("old", updater.runWithBinary { binary.readText() })
            finish.countDown()
            reader.await()
            withTimeout(5_000) { install.await() }
            assertEquals("abc", binary.readText())
        } finally {
            finish.countDown()
        }
    }

    @Test fun onlyAcceptsHttpMediaLinks() {
        assertTrue(validYtdlpUrl("https://example.org/watch?v=1"))
        assertTrue(validYtdlpUrl("HTTP://example.org"))
        for (text in listOf("", "file:///a", "--help", "https://", "https://example.org/\nabc")) {
            assertFalse(validYtdlpUrl(text))
        }
    }
}
