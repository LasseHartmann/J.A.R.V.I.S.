package com.jarvis.assistant.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.JarvisApplication
import com.jarvis.assistant.assist.JarvisAssistActivity

/**
 * Handles interactive quick actions tapped on the expanded Xiaomi HyperIsland card
 * or Android 16/17 Live Update notification (Stop, Open HUD, Approve, Deny).
 */
class JarvisIslandActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? JarvisApplication ?: return
        val container = app.container

        Log.i(TAG, "Island action received: $action")
        when (action) {
            ACTION_STOP -> {
                container.hyperIslandController.cancelPreview()
                container.taskCoordinator.triggerInstantVoiceCancel(fromRemote = false)
                if (container.visualOverlayManager.activeOverlays.value.any { it.streamingStatus.isNotBlank() }) {
                    container.visualOverlayManager.dismissAll()
                }
            }

            ACTION_OPEN_HUD -> {
                if (container.settingsStore.current().jarvisEnabled) {
                    runCatching {
                        context.startActivity(
                            Intent(context, JarvisAssistActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                            )
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Unable to launch HUD from island: ${err.message}")
                    }
                }
            }

            ACTION_APPROVE -> {
                if (container.taskCoordinator.remoteConfirmBanner.value != null) {
                    container.taskCoordinator.resolveRemoteConfirmBanner(true)
                } else {
                    container.orchestrator.resolveConfirmation(true)
                }
            }

            ACTION_DENY -> {
                if (container.taskCoordinator.remoteConfirmBanner.value != null) {
                    container.taskCoordinator.resolveRemoteConfirmBanner(false)
                } else {
                    container.orchestrator.resolveConfirmation(false)
                }
            }
        }
    }

    companion object {
        private const val TAG = "JarvisIslandAction"

        const val ACTION_STOP = "com.jarvis.assistant.ACTION_ISLAND_STOP"
        const val ACTION_OPEN_HUD = "com.jarvis.assistant.ACTION_ISLAND_OPEN_HUD"
        const val ACTION_APPROVE = "com.jarvis.assistant.ACTION_ISLAND_APPROVE"
        const val ACTION_DENY = "com.jarvis.assistant.ACTION_ISLAND_DENY"
    }
}
