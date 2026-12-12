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
    }
}
