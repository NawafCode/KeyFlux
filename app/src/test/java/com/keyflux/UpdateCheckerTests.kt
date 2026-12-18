package com.keyflux

import com.keyflux.util.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// Version comparison and lightweight GitHub release check helpers.
class UpdateCheckerTests {

    @Test
    fun `same version is not newer`() {
        assertFalse(UpdateChecker.newer("1.1.0", "1.1.0"))
        assertFalse(UpdateChecker.newer("v1.1.0", "1.1.0"))
    }

    @Test
    fun `patch bump is newer`() {
        assertTrue(UpdateChecker.newer("v1.1.1", "1.1.0"))
        assertFalse(UpdateChecker.newer("v1.0.9", "1.1.0"))
    }

    @Test
    fun `numeric compare not string compare`() {
        assertTrue(UpdateChecker.newer("v1.10.0", "1.9.0"))
        assertTrue(UpdateChecker.newer("v2.0.0", "1.99.99"))
    }

    @Test
    fun `suffixes are ignored`() {
        assertTrue(UpdateChecker.newer("v1.2.0-beta", "1.1.0"))
        assertFalse(UpdateChecker.newer("1.1.0-diagnostic", "1.1.0"))
    }

    @Test
    fun `missing trailing parts count as zero`() {
        assertFalse(UpdateChecker.newer("1.1", "1.1.0"))
        assertTrue(UpdateChecker.newer("1.2", "1.1.9"))
    }

    @Test
    fun `newer handles huge numeric version parts without overflow`() {
        assertTrue(UpdateChecker.newer("v99999999999999.0.0", "1.1.3"))
        assertFalse(UpdateChecker.newer("1.1.3", "v99999999999999.0.0"))
    }

    @Test
    fun `repo is the upstream one`() {
        assertEquals("NawafCode/KeyFlux", UpdateChecker.REPO)
        assertEquals("https://github.com/NawafCode/KeyFlux/releases", UpdateChecker.RELEASES_PAGE)
    }

    @Test
    fun `isSafeUrl allows only https urls`() {
        assertTrue(UpdateChecker.isSafeUrl("https://github.com/NawafCode/KeyFlux/releases"))
        assertFalse(UpdateChecker.isSafeUrl("http://github.com/NawafCode/KeyFlux"))
        assertFalse(UpdateChecker.isSafeUrl("javascript:alert(1)"))
        assertFalse(UpdateChecker.isSafeUrl("intent://foo"))
        assertFalse(UpdateChecker.isSafeUrl(""))
        assertFalse(UpdateChecker.isSafeUrl(null))
    }

    @Test
    fun `readBounded caps response size`() {
        val ok = UpdateChecker.readBounded("hello".byteInputStream(), maxBytes = 10)
        assertEquals("hello", ok)
        try {
            UpdateChecker.readBounded("x".repeat(20).byteInputStream(), maxBytes = 10)
            fail("expected oversized stream to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("too large"))
        }
    }

    @Test
    fun `latestRelease prefers stable release over prerelease`() {
        val pre = UpdateChecker.Release("v1.2.0-rc1", UpdateChecker.RELEASES_PAGE, "2026-12-14", prerelease = true)
        val stable = UpdateChecker.Release("v1.1.3", UpdateChecker.RELEASES_PAGE, "2026-12-13", prerelease = false)
        assertEquals("v1.1.3", UpdateChecker.latestRelease(listOf(pre, stable))?.tag)
        assertEquals("v1.2.0-rc1", UpdateChecker.latestRelease(listOf(pre))?.tag)
        assertNull(UpdateChecker.latestRelease(emptyList()))
    }
}
