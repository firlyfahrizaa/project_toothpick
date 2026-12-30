package com.toothpick.downloader.hybrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoSelectorsTest {
    @Test
    fun everyFallbackRetainsTheChosenResolutionCap() {
        for (fps in listOf(0, 60)) {
            val selector = videoSelector(720, fps, preferStandard = true)
            for (choice in listOf(selector, mutedFormatSelector(selector))) {
                assertTrue(choice.split('/').all { "[height<=720]" in it || "[width<=720]" in it })
            }
        }
    }

    @Test
    fun mutePrefersVideoOnlyAndKeepsMuxedFallbackForRemuxing() {
        assertEquals("bv/b", mutedFormatSelector(videoSelector(null)))
        assertEquals("bv[height<=480]/b[height<=480]", mutedFormatSelector("bv*[height<=480]+ba/b[height<=480]"))
    }
}
