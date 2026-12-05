package com.pulsepcm.tvsender

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO not granted; skipping silent boot start.")
            return
        }

        val serviceIntent = Intent(context, AudioStreamService::class.java)
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(TAG, "Started AudioStreamService silently on boot ($action).")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioStreamService on boot: ${e.message}", e)
        }
    }
}
