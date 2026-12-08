package com.jarvis.assistant.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.JarvisApplication
import com.jarvis.assistant.assist.MinimizedWindowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles interactive quick actions tapped on the expanded Xiaomi HyperIsland card
 * or Android 16/17 Live Update notification (Stop, Approve/Deny, Undo/Clear overlay,
 * Restore/Close minimized window).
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
                    JarvisVoiceInteractionService.triggerAssistantPopup(context)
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

            ACTION_UNDO_OVERLAY -> {
                container.visualOverlayManager.undo()
            }

            ACTION_CLEAR_OVERLAY -> {
                container.visualOverlayManager.dismissAll()
            }

            ACTION_RESTORE_WINDOW -> {
                val kindName = intent.getStringExtra(EXTRA_WINDOW_KIND).orEmpty()
                val targetKind = runCatching { MinimizedWindowKind.valueOf(kindName) }.getOrNull()
                when (targetKind) {
                    MinimizedWindowKind.IMAGE_CANVAS -> container.imageCanvasManager.setMinimized(false)
                    MinimizedWindowKind.WEB_APP -> container.webAppWindowManager.setMinimized(false)
                    MinimizedWindowKind.NOTE -> container.notesManager.setMinimized(false)
                    else -> {
                        if (container.imageCanvasManager.activeCanvas.value?.minimized == true) {
                            container.imageCanvasManager.setMinimized(false)
                        } else if (container.webAppWindowManager.activeWindow.value?.minimized == true) {
                            container.webAppWindowManager.setMinimized(false)
                        } else if (container.notesManager.activeWindow.value?.minimized == true) {
                            container.notesManager.setMinimized(false)
                        }
                    }
                }
            }

            ACTION_CLOSE_WINDOW -> {
                val kindName = intent.getStringExtra(EXTRA_WINDOW_KIND).orEmpty()
                val targetKind = runCatching { MinimizedWindowKind.valueOf(kindName) }.getOrNull()
                when (targetKind) {
                    MinimizedWindowKind.IMAGE_CANVAS -> container.imageCanvasManager.close()
                    MinimizedWindowKind.WEB_APP -> container.webAppWindowManager.close()
                    MinimizedWindowKind.NOTE -> container.notesManager.closeWindow()
                    else -> {
                        if (container.imageCanvasManager.activeCanvas.value?.minimized == true) {
                            container.imageCanvasManager.close()
                        } else if (container.webAppWindowManager.activeWindow.value?.minimized == true) {
                            container.webAppWindowManager.close()
                        } else if (container.notesManager.activeWindow.value?.minimized == true) {
                            container.notesManager.closeWindow()
                        }
                    }
                }
            }

            ACTION_TEST_INTEGRATIONS -> {
                if (!BuildConfig.DEBUG) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val s = container.settingsStore.current()
                        Log.i(INTEGRATION_TEST_TAG, "=== Starting Live Integration Health Check ===")
                        container.googleWorkspaceClient.runFullHealthCheck().forEach { item ->
                            val status = if (item.ok) "PASS" else "FAIL"
                            Log.i(INTEGRATION_TEST_TAG, "Google ${item.service}: $status — ${item.detail}")
                        }
                        if (s.isGoogleWorkspaceConnected() && s.googleNotesDriveSyncEnabled) {
                            val syncReport = container.googleDriveNotesSync.syncBidirectional()
                            val status = if (syncReport.success) "PASS" else "FAIL"
                            Log.i(INTEGRATION_TEST_TAG, "Google Drive Notes Sync: $status — ${syncReport.message}")
                        }
                        container.spotifyClient.runFullHealthCheck().forEach { item ->
                            val status = if (item.ok) "PASS" else "FAIL"
                            Log.i(INTEGRATION_TEST_TAG, "${item.service}: $status — ${item.detail}")
                        }
                        Log.i(INTEGRATION_TEST_TAG, "=== Integration Health Check Complete ===")
                    } catch (err: Throwable) {
                        Log.e(INTEGRATION_TEST_TAG, "Health check error: ${err.message}")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "JarvisIslandAction"
        private const val INTEGRATION_TEST_TAG = "JarvisIntegrationTest"

        const val ACTION_STOP = "com.jarvis.assistant.ACTION_ISLAND_STOP"
        const val ACTION_OPEN_HUD = "com.jarvis.assistant.ACTION_ISLAND_OPEN_HUD"
        const val ACTION_APPROVE = "com.jarvis.assistant.ACTION_ISLAND_APPROVE"
        const val ACTION_DENY = "com.jarvis.assistant.ACTION_ISLAND_DENY"
        const val ACTION_UNDO_OVERLAY = "com.jarvis.assistant.ACTION_ISLAND_UNDO_OVERLAY"
        const val ACTION_CLEAR_OVERLAY = "com.jarvis.assistant.ACTION_ISLAND_CLEAR_OVERLAY"
        const val ACTION_RESTORE_WINDOW = "com.jarvis.assistant.ACTION_ISLAND_RESTORE_WINDOW"
        const val ACTION_CLOSE_WINDOW = "com.jarvis.assistant.ACTION_ISLAND_CLOSE_WINDOW"
        const val ACTION_TEST_INTEGRATIONS = "com.jarvis.assistant.ACTION_TEST_INTEGRATIONS"

        const val EXTRA_WINDOW_KIND = "extra_window_kind"
    }
}
