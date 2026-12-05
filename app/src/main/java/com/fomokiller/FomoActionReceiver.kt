package com.fomokiller

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import android.widget.Toast

class FomoActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val modeStr = intent.getStringExtra("mode") ?: return
        val appContext = context.applicationContext

        AppState.init(appContext)
        val mode = try {
            FomoMode.valueOf(modeStr)
        } catch (e: Exception) {
            return
        }

        AppState.currentMode = mode
        
        // Appliquer le mode au service
        FomoNotificationService.triggerApplyMode(appContext)
        
        // Mettre à jour la tuile (Quick Settings)
        try {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, FomoTileService::class.java)
            )
        } catch (_: Exception) {}

        // Notification UI
        appContext.sendBroadcast(Intent(FomoNotificationService.ACTION_STATE_CHANGED).apply {
            setPackage(appContext.packageName)
        })

        // Message bulle (Toast)
        val message = when (mode) {
            FomoMode.OFF -> appContext.getString(R.string.mode_off)
            FomoMode.KILL_ALL -> appContext.getString(R.string.mode_kill_all)
            FomoMode.VIP_ONLY -> appContext.getString(R.string.mode_vip_only)
        }
        Toast.makeText(appContext, "$message : OK", Toast.LENGTH_SHORT).show()
    }
}
