package com.jarvis.assistant.link

import com.jarvis.assistant.assist.VoiceCommandClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisPcLinkTest {

    @Test
    fun quickCancelPhraseMatchesStandaloneTriggersOnly() {
        assertTrue(VoiceCommandClassifier.isQuickCancelPhrase("cancel"))
        assertTrue(VoiceCommandClassifier.isQuickCancelPhrase("Cancel."))
        assertTrue(VoiceCommandClassifier.isQuickCancelPhrase("Hey Jarvis, stop!"))
        assertTrue(VoiceCommandClassifier.isQuickCancelPhrase("abbrechen"))
        assertTrue(VoiceCommandClassifier.isQuickCancelPhrase("Jarvis stopp"))
        // Must NOT cancel normal full directives containing 'cancel' or 'stop'
        assertFalse(VoiceCommandClassifier.isQuickCancelPhrase("cancel my 7am alarm"))
        assertFalse(VoiceCommandClassifier.isQuickCancelPhrase("stop playing music on spotify"))
    }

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

    @Test
    fun filenameSanitizerStripsPathTraversalAndUnsafeChars() {
        assertEquals("report_2026.pdf", JarvisPcLinkClient.sanitizeFilename("../../report 2026.pdf"))
        assertEquals("screenshot.jpg", JarvisPcLinkClient.sanitizeFilename("C:\\Users\\test\\screenshot.jpg"))
        assertEquals("jarvis_beam.bin", JarvisPcLinkClient.sanitizeFilename("   "))
    }

    @Test
    fun personaAdaptsCleanlyToStandaloneAndOptionalHardware() {
        val settings = com.jarvis.assistant.agent.JarvisSettings()
        val standalone = com.jarvis.assistant.agent.JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Device: Generic Phone (Android 15)",
            memories = emptyList(),
            hasIrBlaster = false,
            pcLinked = false
        )
        assertFalse(standalone.contains("control_ir_device"))
        assertFalse(standalone.contains("pc_bridge_action"))

        val linkedWithIr = com.jarvis.assistant.agent.JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Device: Generic Phone (Android 15)",
            memories = emptyList(),
            hasIrBlaster = true,
            pcLinked = true
        )
        assertTrue(linkedWithIr.contains("control_ir_device"))
        assertTrue(linkedWithIr.contains("pc_bridge_action"))
    }
}
