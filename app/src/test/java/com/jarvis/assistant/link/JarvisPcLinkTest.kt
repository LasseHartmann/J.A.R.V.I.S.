package com.jarvis.assistant.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JarvisPcLinkTest {

    @Test
    fun wakeArbitrationMatchesWindowsDeterministicRules() {
        // Rule 1: unlocked beats locked
        val phoneLocked = WakeClaim("phone", 0.40f, screenUnlocked = false, userActiveLast30s = false, tsMs = 100L)
        val pcUnlocked = WakeClaim("laptop", 0.12f, screenUnlocked = true, userActiveLast30s = false, tsMs = 100L)
        assertEquals("laptop", JarvisPcLinkClient.resolveWakeWinner(phoneLocked, pcUnlocked))

        // Rule 2: louder mic wins when both unlocked
        val phoneCloser = WakeClaim("phone", 0.35f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L)
        val pcFarther = WakeClaim("laptop", 0.18f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L)
        assertEquals("phone", JarvisPcLinkClient.resolveWakeWinner(phoneCloser, pcFarther))

        // Rule 3: laptop wins exact tie when actively used
        val phoneTie = WakeClaim("phone", 0.20f, screenUnlocked = true, userActiveLast30s = false, tsMs = 100L)
        val pcTie = WakeClaim("laptop", 0.205f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L)
        assertEquals("laptop", JarvisPcLinkClient.resolveWakeWinner(phoneTie, pcTie))
    }

    @Test
    fun invalidPairingUriRejected() {
        assertNull(JarvisPcLinkClient.parsePairingUri("https://example.com"))
        assertNull(JarvisPcLinkClient.parsePairingUri(""))
    }
}
