package com.jarvis.assistant

import com.jarvis.assistant.assist.VoiceCommandClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandClassifierTest {

    @Test
    fun recognizesDismissPhrases() {
        assertTrue(VoiceCommandClassifier.isDismissCommand("Stand down"))
        assertTrue(VoiceCommandClassifier.isDismissCommand("Hey Jarvis, never mind"))
        assertTrue(VoiceCommandClassifier.isDismissCommand("Power down."))
        assertFalse(VoiceCommandClassifier.isDismissCommand("Open Spotify"))
    }

    @Test
    fun parsesVoiceConfirmationsSafely() {
        assertEquals(true, VoiceCommandClassifier.parseConfirmation("Confirm"))
        assertEquals(true, VoiceCommandClassifier.parseConfirmation("Yes, go ahead"))
        assertEquals(true, VoiceCommandClassifier.parseConfirmation("Ja"))
        assertEquals(false, VoiceCommandClassifier.parseConfirmation("Cancel"))
        assertEquals(false, VoiceCommandClassifier.parseConfirmation("No, stop"))
        assertEquals(false, VoiceCommandClassifier.parseConfirmation("Nein abbrechen"))
        assertNull(VoiceCommandClassifier.parseConfirmation("what time is it"))
    }

    @Test
    fun formatsConciseInstantConfirmationPrompts() {
        assertEquals(
            "Confirm tapping Send, Sir?",
            com.jarvis.assistant.assist.JarvisTaskCoordinator.formatConfirmationPrompt("Tap 'Send'", "Sir")
        )
        assertEquals(
            "Confirm tapping Confirm Payment, Sir?",
            com.jarvis.assistant.assist.JarvisTaskCoordinator.formatConfirmationPrompt("Tap 'Confirm Payment'", "Sir")
        )
        assertEquals(
            "Confirm calling +491234, Sir?",
            com.jarvis.assistant.assist.JarvisTaskCoordinator.formatConfirmationPrompt("Dial +491234", "Sir")
        )
    }

    @Test
    fun recognizesBilingualConversationEndingPhrasesAndGuardsFollowUps() {
        // Positive English wrap-ups, gratitude & farewells (with contractions, punctuation & affixes)
        val enClosings = listOf(
            "that's it",
            "thats it",
            "That is it.",
            "That's all",
            "thats all",
            "That is all, Jarvis.",
            "Thank you",
            "Thank you, Jarvis!",
            "Hey Jarvis, thanks!",
            "OK, thank you very much",
            "Alright, thanks a lot",
            "Many thanks",
            "I'm good",
            "im good",
            "Thanks, I'm good",
            "All good",
            "All set",
            "Okay, all set, Jarvis",
            "All set, thanks!",
            "I'm done",
            "We're done",
            "Nothing else",
            "No thanks",
            "No thank you",
            "Never mind",
            "You can stop",
            "Dismiss",
            "Standby",
            "Go to standby",
            "Goodbye, Jarvis",
            "Bye",
            "Bye bye",
            "See you",
            "Good night",
            "Goodnight",
            "Cheers",
            "That's all, thank you Jarvis!"
        )
        for (phrase in enClosings) {
            assertTrue("Expected EN closing for '$phrase'", VoiceCommandClassifier.isConversationEndingPhrase(phrase))
        }

        // Positive German wrap-ups, gratitude & farewells
        val deClosings = listOf(
            "Danke",
            "Danke, Jarvis!",
            "Danke sehr",
            "Vielen Dank",
            "Dankeschön",
            "Dankeschoen",
            "Das war's",
            "Das wars",
            "Danke, das war's",
            "Das ist alles",
            "Das reicht",
            "Reicht",
            "Reicht schon",
            "Fertig",
            "Ich bin fertig",
            "Alles klar",
            "Alles klar, Jarvis",
            "Alles klar, danke",
            "Alles gut",
            "Passt",
            "Passt schon",
            "Nichts weiter",
            "Sonst nichts",
            "Nein danke",
            "Schon gut",
            "Egal",
            "Vergiss es",
            "Tschüss",
            "Tschuess Jarvis",
            "Tschau",
            "Ciao",
            "Auf Wiedersehen",
            "Bis dann",
            "Bis später",
            "Bis spaeter",
            "Gute Nacht"
        )
        for (phrase in deClosings) {
            assertTrue("Expected DE closing for '$phrase'", VoiceCommandClassifier.isConversationEndingPhrase(phrase))
        }

        // Negative guards: empty, questions, > 7 words, follow-up request markers, standalone fillers, commands
        val nonClosings = listOf(
            "",
            "   ",
            "Thanks, can you check the weather?",
            "Alles klar?",
            "Fertig?",
            "Okay thank you very much for all your help today",
            "Thanks, and open Spotify",
            "Thanks, also set a timer",
            "All set, set an alarm",
            "Alright, now play some jazz",
            "Thanks, search for news",
            "Okay, send a message to Alex",
            "Thanks, turn off the lights",
            "Danke, und öffne WhatsApp",
            "Danke, noch eine Frage",
            "Alles klar, oeffne Spotify",
            "Danke, spiele Musik",
            "Danke, suche das Wetter",
            "Danke, stelle einen Wecker",
            "Danke, sende eine Nachricht",
            "Alles klar, mach das Licht an",
            "Alles klar, schalte die Taschenlampe ein",
            "Hey Jarvis",
            "Ok",
            "Okay",
            "Alright",
            "Open Spotify",
            "What time is it"
        )
        for (phrase in nonClosings) {
            assertFalse("Expected non-closing for '$phrase'", VoiceCommandClassifier.isConversationEndingPhrase(phrase))
        }

        // Polite closings must NOT be silently swallowed by abrupt isDismissCommand
        assertFalse(VoiceCommandClassifier.isDismissCommand("Thank you Jarvis"))
        assertFalse(VoiceCommandClassifier.isDismissCommand("That's it"))
        assertFalse(VoiceCommandClassifier.isDismissCommand("Danke, das war's"))
        assertFalse(VoiceCommandClassifier.isDismissCommand("Alles klar, danke"))
    }
}
