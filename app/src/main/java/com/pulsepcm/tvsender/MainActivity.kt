package com.pulsepcm.tvsender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var urlInput: EditText
    private lateinit var statusText: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms[Manifest.permission.RECORD_AUDIO] == true) {
            startStreamingService()
        } else {
            statusText.text = "Status: Microphone permission denied!"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "PulsePCM TV Audio Sender (Dual Mode)"
            textSize = 20f
        }

        statusText = TextView(this).apply {
            text = "Status: Ready (Local Port 8085 + Cloud)"
            textSize = 15f
            setPadding(0, 16, 0, 24)
        }

        urlInput = EditText(this).apply {
            hint = "wss://pulsepcm-relay.onrender.com/ws?role=sender"
            setText(PrefsManager.getServerUrl(this@MainActivity))
        }

        val saveStartBtn = Button(this).apply {
            text = "SAVE & START SERVICE"
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (url.isNotEmpty()) {
                    PrefsManager.setServerUrl(this@MainActivity, url)
                }
                checkPermissionsAndStart()
            }
        }

        val stopBtn = Button(this).apply {
            text = "STOP SERVICE"
            setOnClickListener {
                stopService(Intent(this@MainActivity, AudioStreamService::class.java))
                statusText.text = "Status: Stopped"
            }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(urlInput)
        layout.addView(saveStartBtn)
        layout.addView(stopBtn)
        setContentView(layout)

        checkPermissionsAndStart()
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            startStreamingService()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startStreamingService() {
        try {
            val intent = Intent(this, AudioStreamService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
            statusText.text = "Status: Streaming Active (Local: 8085 & Cloud)"
        } catch (e: Exception) {
            statusText.text = "Error: ${e.message}"
            Toast.makeText(this, "Start error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
