package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.assist.AmbientPillStateResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientPillStateTest {

    @Test
    fun hidesPillWhileFullScreenWakeOverlayIsVisible() {
        val snap = AmbientPillStateResolver.resolve(
            overlayVisible = true,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Neural cycle 1/10...",
            isListening = true,
            isSpeakingHeadless = true
        )
        assertFalse(snap.visible)
    }

    @Test
    fun showsDistinctPassiveStatesWhenOverlayHidden() {
        val listening = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = true,
            isSpeakingHeadless = false
        )
        assertTrue(listening.visible)
        assertEquals(JarvisState.LISTENING, listening.state)
        assertEquals("Listening", listening.label)

        val thinking = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Neural cycle 2/10...",
            isListening = false,
            isSpeakingHeadless = false
        )
        assertTrue(thinking.visible)
        assertEquals(JarvisState.THINKING, thinking.state)
        assertEquals("Thinking", thinking.label)

        val executing = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 1 • open_app",
            isListening = false,
            isSpeakingHeadless = false
        )
        assertTrue(executing.visible)
        assertEquals(JarvisState.EXECUTING, executing.state)
        assertEquals("Opening app", executing.label)

        val tapping = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 2 • Tapping Thomas",
            isListening = false,
            isSpeakingHeadless = false
        )
        assertEquals("Tapping Thomas", tapping.label)

        val openingNamed = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 1 • Opening WhatsApp",
            isListening = false,
            isSpeakingHeadless = false
        )
        assertEquals("Opening WhatsApp", openingNamed.label)

        val idle = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "Standby",
            isListening = false,
            isSpeakingHeadless = false
        )
        assertFalse(idle.visible)
    }

    @Test
    fun hidesStaleExecutingOrThinkingPillWhenNoTaskIsActive() {
        val staleExec = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 1 • Tapping screen",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false
        )
        assertFalse(staleExec.visible)

        val staleThink = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Neural cycle 1/10...",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false
        )
        assertFalse(staleThink.visible)

        val meshLabel = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 1 • mesh_device_action",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true
        )
        assertTrue(meshLabel.visible)
        assertEquals("Mesh control", meshLabel.label)
    }

    @Test
    fun displaysRemoteProgressWhileRunningAndNeverSticksWhenIdle() {
        val activeRemote = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "Step 1 • mesh_device_action",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            remoteProgressLabel = "Desk PC · Opening Chrome"
        )
        assertTrue(activeRemote.visible)
        assertEquals(JarvisState.EXECUTING, activeRemote.state)
        assertEquals("Desk PC · Opening Chrome", activeRemote.label)

        // Safety invariant: even if remoteProgressLabel hasn't cleared yet, pill MUST stay hidden when idle
        val staleRemote = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "Standby",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false,
            remoteProgressLabel = "Desk PC · Opening Chrome"
        )
        assertFalse(staleRemote.visible)

        // New v5.3.0 remote mesh tools humanize cleanly
        assertEquals("Mesh control", AmbientPillStateResolver.humanizeActionLabel("Step 1 • mesh_remote_tool"))
        assertEquals("Mesh control", AmbientPillStateResolver.humanizeActionLabel("Step 1 • mesh_list_remote_tools"))
        assertEquals("Mesh control", AmbientPillStateResolver.humanizeActionLabel("Step 1 • mesh_remote_session"))
    }
}
