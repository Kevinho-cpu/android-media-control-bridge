package com.tru1s.jellyfinremote

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

// 🔽 NEW: imports for the Android 13+ notifications permission
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit

class MainActivity : ComponentActivity() {

    // 🔽 NEW: activity-result launcher for POST_NOTIFICATIONS (Android 13+)
    private val askNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* we don't need the result; service already tolerates missing notif */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val pref = getSharedPreferences("bridge", Context.MODE_PRIVATE)
        val secret = findViewById<EditText>(R.id.secret)
        val port = findViewById<EditText>(R.id.port)
        val status = findViewById<TextView>(R.id.status)

        secret.setText(pref.getString("secret", "changeme"))
        port.setText(pref.getInt("port", 8765).toString())

        findViewById<Button>(R.id.save).setOnClickListener {
            pref.edit {
                putString("secret", secret.text.toString())
                putInt("port", port.text.toString().toIntOrNull() ?: 8765)
            }

            // Restart the bridge safely
            stopService(Intent(this, BridgeService::class.java))
            startBridge()
        }

        findViewById<Button>(R.id.openNotifSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        val ip = Utils.currentIpAddress(this) ?: "0.0.0.0"
        status.text = "HTTP: http://$ip:${pref.getInt("port", 8765)}  (secret required)"
    }

    override fun onStart() {
        super.onStart()
        ensureNotifPermission()   // 🔽 NEW: ask for notifications on Android 13+
        startBridge()             // start FGS after Activity is visible
    }

    private fun startBridge() {
        val intent = Intent(this, BridgeService::class.java)
        // Uses startForegroundService on API 26+, startService on older
        ContextCompat.startForegroundService(this, intent)
    }

    // 🔽 NEW: runtime request for Android 13+ notifications
    private fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val perm = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                askNotifPermission.launch(perm)
            }
        }
    }
}
