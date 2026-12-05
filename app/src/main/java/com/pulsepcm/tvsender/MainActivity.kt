package com.pulsepcm.tvsender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var etServerUrl: EditText
    private lateinit var tvPermissionStatus: TextView

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshStatus() }

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshStatus() }

    private val requestOverlayPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.etServerUrl)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)

        etServerUrl.setText(PrefsManager.getServerUrl(this))

        findViewById<Button>(R.id.btnSaveUrl).setOnClickListener {
            saveUrl()
            Toast.makeText(this, "WebSocket URL saved", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnGrantMic).setOnClickListener {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        findViewById<Button>(R.id.btnGrantNotifications).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(
                    this,
                    "Notifications permission not required below Android 13",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        findViewById<Button>(R.id.btnGrantOverlay).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            requestOverlayPermission.launch(intent)
        }

        findViewById<Button>(R.id.btnStartService).setOnClickListener {
            saveUrl()
            if (!hasMicPermission()) {
                Toast.makeText(this, "Please grant RECORD_AUDIO first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(
                this,
                Intent(this, AudioStreamService::class.java)
            )
            Toast.makeText(this, "AudioStreamService started", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopService(Intent(this, AudioStreamService::class.java))
            Toast.makeText(this, "AudioStreamService stopped", Toast.LENGTH_SHORT).show()
        }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun saveUrl() {
        PrefsManager.setServerUrl(this, etServerUrl.text.toString())
        etServerUrl.setText(PrefsManager.getServerUrl(this))
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun refreshStatus() {
        val status = buildString {
            appendLine("RECORD_AUDIO: ${if (hasMicPermission()) "GRANTED" else "MISSING"}")
            appendLine("POST_NOTIFICATIONS: ${if (hasNotificationPermission()) "GRANTED" else "MISSING"}")
            append("SYSTEM_ALERT_WINDOW (Boot FGS Exemption): ${if (hasOverlayPermission()) "GRANTED" else "MISSING"}")
        }
        tvPermissionStatus.text = status
    }
}
