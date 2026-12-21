package com.shehab.myvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat

class TunnelVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null

    companion object {
        const val ACTION_CONNECT = "com.shehab.myvpn.CONNECT"
        const val ACTION_DISCONNECT = "com.shehab.myvpn.DISCONNECT"
        const val ACTION_STATE_CHANGED = "com.shehab.myvpn.STATE_CHANGED"

        const val EXTRA_EXCLUDED_APPS = "excluded_apps"
        const val EXTRA_IS_CONNECTED = "is_connected"

        private const val CHANNEL_ID = "vpn_status_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var connectedSinceMs: Long = 0L
            private set
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn()
                START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val excludedApps = intent.getStringArrayListExtra(EXTRA_EXCLUDED_APPS) ?: arrayListOf()
                startVpn(excludedApps)
                START_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    private fun startVpn(excludedApps: List<String>) {
        if (isRunning) {
            broadcastState(true)
            return
        }

        createNotificationChannel()
        val initialNotification = buildNotification("جاري الاتصال...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        try {
            val builder = Builder()
                .setSession("MyVPN")
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .setMtu(1500)

            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) { }

            for (pkg in excludedApps) {
                try {
                    builder.addDisallowedApplication(pkg)
                } catch (_: Exception) { }
            }

            vpnInterface = builder.establish()
            if (vpnInterface == null) {
                stopVpn()
                return
            }

            isRunning = true
            connectedSinceMs = System.currentTimeMillis()
            updateNotification("متصل")
            broadcastState(true)
        } catch (_: Exception) {
            stopVpn()
        }
    }

    private fun stopVpn() {
        isRunning = false
        connectedSinceMs = 0L

        try {
            vpnInterface?.close()
        } catch (_: Exception) { }
        vpnInterface = null

        broadcastState(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (isRunning || vpnInterface != null) {
            stopVpn()
        }
        super.onDestroy()
    }

    private fun broadcastState(connected: Boolean) {
        val stateIntent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_IS_CONNECTED, connected)
        }
        sendBroadcast(stateIntent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "حالة اتصال VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "يعرض حالة اتصال التطبيق في شريط الإشعارات"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val contentPendingIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val disconnectIntent = Intent(this, TunnelVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPendingIntent = PendingIntent.getService(this, 1, disconnectIntent, pendingFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MyVPN")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "قطع الاتصال",
                disconnectPendingIntent
            )
            .build()
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(statusText))
    }
}
