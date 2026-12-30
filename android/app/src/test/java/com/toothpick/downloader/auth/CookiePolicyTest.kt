package com.toothpick.downloader.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CookiePolicyTest {
    private val jar = listOf(
        "# Netscape HTTP Cookie File",
        ".example.org\tTRUE\t/\tTRUE\t0\tsid\tone",
        "#HttpOnly_www.example.org\tFALSE\t/post\tTRUE\t101\tsid\ttwo",
        "www.example.org\tFALSE\t/\tTRUE\t100\told\tstale",
        ".other.org\tTRUE\t/\tTRUE\t0\tsid\tother",
    ).joinToString("\n")

    @Test fun rejectsInsecureOrUnrelatedHosts() {
        for (url in listOf("http://example.org", "https://notexample.org", "https://example.org.evil.test",
            "https://example.org@evil.test", "malformed")) {
            assertNull(url, scopedCookieHeader(jar, url, 100))
        }
    }

    @Test fun honorsPathsHostOnlyExpiryAndHttpOnly() {
        assertEquals("sid=two; sid=one", scopedCookieHeader(jar, "https://WWW.example.org/post/42", 100))
        assertEquals("sid=one", scopedCookieHeader(jar, "https://www.example.org/posts", 100))
        assertEquals("sid=one", scopedCookieHeader(jar, "https://m.www.example.org/post", 100))
        assertEquals("sid=one", scopedCookieHeader(jar, "https://www.example.org/post", 101))
    }
}
