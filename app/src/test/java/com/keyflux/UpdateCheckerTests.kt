package com.keyflux

import org.junit.Assert.*
import org.junit.Test

// Version comparison for the update row. Tags carry a leading v and sometimes a
// suffix; the comparison only looks at the numeric part.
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
    fun `cleanNotes strips markdown headings, bold, and bullet syntax`() {
        val cleaned = UpdateChecker.cleanNotes("### What's New\r\n- **Clipboard** cap fixed\r\n* Gboard 18.8.4\n\n\n- Extra")
        assertEquals("What's New\n• Clipboard cap fixed\n• Gboard 18.8.4\n\n• Extra", cleaned)
        assertEquals("", UpdateChecker.cleanNotes("   "))
    }

    @Test
    fun `selectApkUrl keeps only https apk assets`() {
        val picked = UpdateChecker.selectApkUrl(
            listOf(
                "notes.txt" to "https://example.com/notes.txt",
                "KeyFlux_insecure.apk" to "http://example.com/KeyFlux.apk",
                "KeyFlux_release_1.1.3.apk" to "https://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/KeyFlux.apk"
            )
        )
        assertEquals(
            "https://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/KeyFlux.apk",
            picked
        )
        assertNull(UpdateChecker.selectApkUrl(listOf("notes.txt" to "https://example.com/notes.txt")))
    }

    @Test
    fun `latestRelease prefers stable release over prerelease`() {
        val pre = UpdateChecker.Release("v1.2.0-rc1", "", UpdateChecker.RELEASES_PAGE, null, "2026-12-14", "", prerelease = true)
        val stable = UpdateChecker.Release("v1.1.3", "", UpdateChecker.RELEASES_PAGE, null, "2026-12-13", "", prerelease = false)
        assertEquals("v1.1.3", UpdateChecker.latestRelease(listOf(pre, stable))?.tag)
        assertEquals("v1.2.0-rc1", UpdateChecker.latestRelease(listOf(pre))?.tag)
        assertNull(UpdateChecker.latestRelease(emptyList()))
    }

    @Test
    fun `formatReleasesDialog renders header, releases, and fallbacks`() {
        val empty = UpdateChecker.formatReleasesDialog(
            emptyList(), "Installed: v1.1.2", "Up to date", "No releases", "No notes"
        )
        assertTrue(empty.contains("Installed: v1.1.2"))
        assertTrue(empty.contains("No releases"))

        val withItems = UpdateChecker.formatReleasesDialog(
            listOf(
                UpdateChecker.Release("v1.1.3", "v1.1.3", UpdateChecker.RELEASES_PAGE, null, "2026-12-13", ""),
                UpdateChecker.Release("v1.1.2", "Release 1.1.2", UpdateChecker.RELEASES_PAGE, null, "2026-12-12", "• Fix undo")
            ),
            "Installed: v1.1.2",
            "Update available",
            "No releases",
            "No notes"
        )
        assertTrue(withItems.contains("v1.1.3  (2026-12-13)\nNo notes"))
        assertTrue(withItems.contains("v1.1.2  (2026-12-12)\nRelease 1.1.2\n• Fix undo"))
    }

    @Test
    fun `isAllowedApkUrl restricts downloads to official KeyFlux GitHub releases`() {
        assertTrue(UpdateChecker.isAllowedApkUrl("https://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/KeyFlux_1.1.3.apk"))
        assertFalse(UpdateChecker.isAllowedApkUrl("https://github.com/OtherUser/KeyFlux/releases/download/v1.1.3/KeyFlux.apk"))
        assertFalse(UpdateChecker.isAllowedApkUrl("http://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/KeyFlux.apk"))
        assertFalse(UpdateChecker.isAllowedApkUrl("https://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/notes.txt"))
        assertFalse(UpdateChecker.isAllowedApkUrl(null))
    }

    @Test
    fun `isAllowedDownloadHost allows only GitHub release CDN hosts over https`() {
        assertTrue(UpdateChecker.isAllowedDownloadHost("https://github.com/NawafCode/KeyFlux/releases/download/v1.1.3/a.apk"))
        assertTrue(UpdateChecker.isAllowedDownloadHost("https://release-assets.githubusercontent.com/abc/a.apk"))
        assertTrue(UpdateChecker.isAllowedDownloadHost("https://objects.githubusercontent.com/abc/a.apk"))
        assertFalse(UpdateChecker.isAllowedDownloadHost("http://release-assets.githubusercontent.com/abc/a.apk"))
        assertFalse(UpdateChecker.isAllowedDownloadHost("https://evil.example.com/a.apk"))
    }

    @Test
    fun `hasZipMagic accepts PK archive header only`() {
        assertTrue(UpdateChecker.hasZipMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)))
        assertFalse(UpdateChecker.hasZipMagic(byteArrayOf(0x50, 0x4B, 0x03)))
        assertFalse(UpdateChecker.hasZipMagic("<html>err</html>".toByteArray()))
    }
}
