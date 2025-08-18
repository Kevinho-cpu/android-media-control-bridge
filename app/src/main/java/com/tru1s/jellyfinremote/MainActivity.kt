package com.tru1s.jellyfinremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.appbar.AppBarLayout


class MainActivity : ComponentActivity() {

    private lateinit var chipStatus: Chip
    private lateinit var switchService: MaterialSwitch
    private lateinit var textEndpoint: TextView
    private lateinit var logsRecycler: RecyclerView
    private val logs = ArrayList<String>(200)
    private lateinit var logsAdapter: LogsAdapter
    private var settingSwitchProgrammatically = false

    private val busReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UiBus.ACTION_LOG -> {
                    val line = intent.getStringExtra(UiBus.EXTRA_LINE) ?: return
                    addLog(line)
                }
                UiBus.ACTION_STATUS -> {
                    val running = intent.getBooleanExtra(UiBus.EXTRA_RUNNING, false)
                    val endpoint = intent.getStringExtra(UiBus.EXTRA_ENDPOINT)
                    renderStatus(running, endpoint)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val appBar = findViewById<AppBarLayout>(R.id.appbar)
        val content = findViewById<androidx.constraintlayout.widget.ConstraintLayout>(R.id.content)

        chipStatus = findViewById(R.id.chipStatus)
        switchService = findViewById(R.id.switchService)
        textEndpoint = findViewById(R.id.textEndpoint)
        logsRecycler = findViewById(R.id.recyclerLogs)

        logsAdapter = LogsAdapter(logs)
        logsRecycler.adapter = logsAdapter
        logsRecycler.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }

        // Push the AppBar below the status bar
        ViewCompat.setOnApplyWindowInsetsListener(appBar) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            v.updatePadding(top = sysBars.top)
            insets
        }

        // Give the content a bottom inset for gesture nav bar when present
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = sysBars.bottom)
            insets
        }


        // Initial UI
        renderStatus(false, null)

        // Toggle starts/stops the service
        switchService.setOnCheckedChangeListener { _, isChecked ->
            if (settingSwitchProgrammatically) return@setOnCheckedChangeListener
            if (isChecked) startBridge() else stopBridge()
        }
    }

    override fun onStart() {
        super.onStart()
        // listen for logs + status updates
        LocalBroadcastManager.getInstance(this).registerReceiver(
            busReceiver,
            IntentFilter().apply {
                addAction(UiBus.ACTION_LOG)
                addAction(UiBus.ACTION_STATUS)
            }
        )
        // Ping current endpoint guess (until service reports the real one)
        val pref = getSharedPreferences("bridge", MODE_PRIVATE)
        val ip = Utils.currentIpAddress(this) ?: "0.0.0.0"
        textEndpoint.text = "Endpoint: http://$ip:${pref.getInt("port", 8765)}"
    }

    override fun onStop() {
        LocalBroadcastManager.getInstance(this).unregisterReceiver(busReceiver)
        super.onStop()
    }

    private fun startBridge() {
        addLog("Starting service…")
        ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
    }

    private fun stopBridge() {
        addLog("Stopping service…")
        stopService(Intent(this, BridgeService::class.java))
    }

    private fun renderStatus(running: Boolean, endpoint: String?) {
        chipStatus.text = if (running) "Service: ON" else "Service: OFF"
        // If you added green_700/red_700 in colors.xml, you can tint the chip icon there.
        textEndpoint.text = "Endpoint: " + (endpoint ?: "—")
        // keep switch in sync without firing listener
        if (switchService.isChecked != running) {
            settingSwitchProgrammatically = true
            switchService.isChecked = running
            settingSwitchProgrammatically = false
        }
    }

    private fun addLog(line: String) {
        if (logs.size >= 200) logs.removeAt(0)
        logs.add(line)
        logsAdapter.notifyItemInserted(logs.size - 1)
        logsRecycler.scrollToPosition(logs.size - 1)
    }
}

// Minimal adapter for log lines
private class LogsAdapter(private val items: List<String>) :
    RecyclerView.Adapter<LogsVH>() {
    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): LogsVH {
        val tv = TextView(parent.context).apply {
            setPadding(16, 8, 16, 8)
        }
        return LogsVH(tv)
    }
    override fun onBindViewHolder(holder: LogsVH, position: Int) {
        (holder.itemView as TextView).text = items[position]
    }
    override fun getItemCount() = items.size
}
private class LogsVH(view: android.view.View) : RecyclerView.ViewHolder(view)
