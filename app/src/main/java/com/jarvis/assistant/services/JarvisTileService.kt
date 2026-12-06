package com.jarvis.assistant.services

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.jarvis.assistant.JarvisApplication
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.assist.JarvisAssistActivity

class JarvisTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    private fun refreshTile() {
        val app = applicationContext as? JarvisApplication
        val enabled = app?.container?.settingsStore?.current()?.jarvisEnabled ?: true
        qsTile?.apply {
            label = "J.A.R.V.I.S."
            if (!enabled) {
                state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = "OFF"
                }
            } else {
                state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = if (JarvisAccessibilityService.instance != null) "Pilot Online" else "Voice Summon"
                }
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? JarvisApplication
        val enabled = app?.container?.settingsStore?.current()?.jarvisEnabled ?: true
        val intent = if (!enabled) {
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        } else {
            Intent(this, JarvisAssistActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
        }
        val requestCode = if (!enabled) 702 else 701
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestListeningStateUpdate(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, JarvisTileService::class.java)
                )
            }
        }
    }
}
