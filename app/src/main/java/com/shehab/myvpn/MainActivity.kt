package com.shehab.myvpn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var connectButton: MaterialButton
    private lateinit var logText: TextView

    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            updateTimerText()
            if (TunnelVpnService.isRunning) {
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnService()
        } else {
            appendLog("تم رفض إذن الـ VPN من المستخدم")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            appendLog("تنبيه: الإشعارات مقفولة، يفضّل السماح بها")
        }
        requestVpnAndConnect()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val connected = intent?.getBooleanExtra(TunnelVpnService.EXTRA_IS_CONNECTED, false) ?: false
            updateUi(connected)
            appendLog(if (connected) "تم الاتصال بنجاح (نفق TUN جاهز)" else "تم قطع الاتصال")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        timerText = findViewById(R.id.timerText)
        connectButton = findViewById(R.id.connectButton)
        logText = findViewById(R.id.logText)

        connectButton.setOnClickListener {
            if (TunnelVpnService.isRunning) {
                stopVpnService()
            } else {
                checkNotificationAndConnect()
            }
        }

        appendLog("التطبيق جاهز")
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(TunnelVpnService.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        updateUi(TunnelVpnService.isRunning)
    }

    override fun onStop() {
        unregisterReceiver(stateReceiver)
        timerHandler.removeCallbacks(timerRunnable)
        super.onStop()
    }

    private fun checkNotificationAndConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestVpnAndConnect()
    }

    private fun requestVpnAndConnect() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        appendLog("جاري تشغيل الخدمة...")
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_CONNECT
            putStringArrayListExtra(TunnelVpnService.EXTRA_EXCLUDED_APPS, arrayListOf())
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVpnService() {
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    private fun updateUi(connected: Boolean) {
        timerHandler.removeCallbacks(timerRunnable)
        if (connected) {
            statusText.text = "الحالة: متصل"
            statusText.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            connectButton.text = "قطع الاتصال"
            connectButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_red)
            )
            timerHandler.post(timerRunnable)
        } else {
            statusText.text = "الحالة: غير متصل"
            statusText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            timerText.text = "00:00:00"
            connectButton.text = "اتصال"
            connectButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_orange)
            )
        }
    }

    private fun updateTimerText() {
        val started = TunnelVpnService.connectedSinceMs
        if (started <= 0L) {
            timerText.text = "00:00:00"
            return
        }
        val elapsedSec = ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L)
        val hours = elapsedSec / 3600
        val minutes = (elapsedSec % 3600) / 60
        val seconds = elapsedSec % 60
        timerText.text = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun appendLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$time] $message"
        val current = logText.text?.toString().orEmpty()
        logText.text = if (current.isBlank()) line else "$line\n$current"
    }
}
