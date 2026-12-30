package com.toothpick.downloader.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExportFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun duplicateNamesPreserveExistingFiles() {
        val original = reserveExport(temp.root, "movie.mp4")
        original.writeText("original")
        assertEquals("movie (1).mp4", reserveExport(temp.root, "movie.mp4").name)
        assertEquals("movie (2).mp4", reserveExport(temp.root, "movie.mp4").name)
        assertEquals("original", original.readText())
    }

    @Test fun rejectsNonLeafNames() {
        for (name in listOf("", "..", "../outside", "dir\\file", "/absolute")) {
            assertThrows(IllegalArgumentException::class.java) { reserveExport(temp.root, name) }
        }
    }
}
