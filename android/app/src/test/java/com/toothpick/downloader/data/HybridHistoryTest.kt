package com.toothpick.downloader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uniffi.toothpick_core.DownloadItem
import uniffi.toothpick_core.DownloadStatus
import uniffi.toothpick_core.MediaCategory
import java.io.File
import java.util.Properties

class HybridHistoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "ytdlp_8c807101-6101-4000-a8a3-400414256edd"
    private val item = DownloadItem(
        id, "https://example.org/?secret", "Lagu 🎧.mp3", "audio/mpeg", MediaCategory.AUDIO,
        "/untrusted/path", DownloadStatus.DOWNLOADING, 123uL, ULong.MAX_VALUE, 123uL, 8u,
        "secret engine log", 100, 200,
    )

    @Test fun restoredItemsContainNeitherSecretsNorPhantomWorkers() {
        val encoded = encodeHistory(listOf(item))
        assertFalse(encoded.values.any { "secret" in it.toString() })
        val restored = decodeHistory(encoded, temp.root).single()
        assertEquals(DownloadStatus.FAILED, restored.status)
        assertEquals(0uL, restored.speedBps)
        assertEquals(0u, restored.activeSegments)
        assertEquals(ULong.MAX_VALUE, restored.totalBytes)
        assertTrue(restored.errorMessage.orEmpty().contains("restart"))
    }

    @Test fun restoresUnicodeFileUnderOwnedDirectoryOnly() {
        val output = File(temp.newFolder(id), item.filename).apply { writeText("data") }
        val props = encodeHistory(listOf(item.copy(status = DownloadStatus.COMPLETED)))
        val file = temp.newFile()
        file.outputStream().use { props.store(it, null) }
        val loaded = Properties().apply { file.inputStream().use { load(it) } }
        val restored = decodeHistory(loaded, temp.root).single()
        assertEquals(DownloadStatus.COMPLETED, restored.status)
        assertEquals(output.absolutePath, restored.savePath)
        loaded.setProperty("$id.name", "../outside.mp3")
        assertTrue(decodeHistory(loaded, temp.root).isEmpty())
    }
}
