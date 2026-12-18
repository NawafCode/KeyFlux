package com.keyflux

import com.keyflux.hooks.gboard.NetworkBlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class NetworkBlockerTests {

    @Test fun `loopback addresses stay open`() {
        assertTrue(NetworkBlocker.isLocalhost("localhost"))
        assertTrue(NetworkBlocker.isLocalhost("localhost."))
        assertTrue(NetworkBlocker.isLocalhost("127.0.0.1"))
        assertTrue(NetworkBlocker.isLocalhost("127.0.0.2"))
        assertTrue(NetworkBlocker.isLocalhost("127.255.255.254"))
        assertTrue(NetworkBlocker.isLocalhost("::1"))
        assertTrue(NetworkBlocker.isLocalhost("[::1]"))
        assertTrue(NetworkBlocker.isLocalhost("0:0:0:0:0:0:0:1"))
        assertTrue(NetworkBlocker.isLocalhost("sub.localhost"))
    }

    @Test fun `external hosts and unspecified bind address are not loopback`() {
        assertFalse(NetworkBlocker.isLocalhost("google.com"))
        assertFalse(NetworkBlocker.isLocalhost("10.0.0.1"))
        assertFalse(NetworkBlocker.isLocalhost("0.0.0.0"))
        assertFalse(NetworkBlocker.isLocalhost("127.0.0.999"))
        assertFalse(NetworkBlocker.isLocalhost(""))
        assertFalse(NetworkBlocker.isLocalhost(null))
    }

    @Test fun `blocking is the inverse of loopback`() {
        assertTrue(NetworkBlocker.shouldBlock("google.com"))
        assertFalse(NetworkBlocker.shouldBlock("127.0.0.1"))
    }

    @Test fun `local non-network URL schemes are never blocked`() {
        assertFalse(NetworkBlocker.shouldBlockUrl(URL("file:///data/local/dict.bin")))
        assertFalse(NetworkBlocker.shouldBlockUrl(URL("http://127.0.0.1:8080/suggest")))
        assertTrue(NetworkBlocker.shouldBlockUrl(URL("https://clients2.google.com/log")))
    }

    @Test fun `hostOfUrl parses standard urls and rejects malformed input`() {
        assertEquals("clients2.google.com", NetworkBlocker.hostOfUrl("https://clients2.google.com/log"))
        assertEquals("127.0.0.1", NetworkBlocker.hostOfUrl("http://127.0.0.1:8080/suggest"))
        assertNull(NetworkBlocker.hostOfUrl(""))
        assertNull(NetworkBlocker.hostOfUrl("not a url ::"))
    }

    @Test fun `cronet blocked url targets loopback so nothing leaves the device`() {
        assertTrue(NetworkBlocker.isLocalhost(NetworkBlocker.hostOfUrl(NetworkBlocker.BLOCKED_URL)))
    }
}
