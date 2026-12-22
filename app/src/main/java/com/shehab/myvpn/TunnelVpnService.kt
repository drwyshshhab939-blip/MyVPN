package com.shehab.myvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.Interface
import java.io.BufferedReader
import java.io.StringReader
import java.util.concurrent.Executors

class TunnelVpnService : Service() {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var userStopping: Boolean = false

    companion object {
        const val ACTION_CONNECT = "com.shehab.myvpn.CONNECT"
        const val ACTION_DISCONNECT = "com.shehab.myvpn.DISCONNECT"
        const val ACTION_STATE_CHANGED = "com.shehab.myvpn.STATE_CHANGED"

        const val EXTRA_EXCLUDED_APPS = "excluded_apps"
        const val EXTRA_CONFIG_TEXT = "config_text"
        const val EXTRA_SERVER_NAME = "server_name"
        const val EXTRA_IS_CONNECTED = "is_connected"
        const val EXTRA_ERROR_MESSAGE = "error_message"

        private const val CHANNEL_ID = "vpn_status_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var connectedSinceMs: Long = 0L
            private set

        @Volatile
        var activeServerName: String = ""
            private set

        @Volatile
        private var sharedBackend: GoBackend? = null

        @Volatile
        private var activeTunnel: Tunnel? = null

        private fun getOrCreateBackend(service: Service): GoBackend {
            sharedBackend?.let { return it }
            return synchronized(this) {
                sharedBackend ?: GoBackend(service.applicationContext).also {
                    sharedBackend = it
                }
            }
        }

        fun getTrafficStats(): Pair<Long, Long>? {
            val backend = sharedBackend ?: return null
            val tunnel = activeTunnel ?: return null
            if (!isRunning) return null
            return try {
                val stats = backend.getStatistics(tunnel)
                Pair(stats.totalRx(), stats.totalTx())
            } catch (_: Exception) {
                null
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn(errorMessage = null)
                START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val excludedApps = intent.getStringArrayListExtra(EXTRA_EXCLUDED_APPS) ?: arrayListOf()
                val configText = intent.getStringExtra(EXTRA_CONFIG_TEXT)
                val serverName = intent.getStringExtra(EXTRA_SERVER_NAME)?.takeIf { it.isNotBlank() }
                    ?: "WireGuard"
                startVpn(configText, serverName, excludedApps)
                START_STICKY
            }
            else -> {
                if (!isRunning) {
                    stopSelf()
                }
                START_NOT_STICKY
            }
        }
    }

    private fun startVpn(configText: String?, serverName: String, excludedApps: List<String>) {
        createNotificationChannel()
        val initialNotification = buildNotification("جاري الاتصال بـ $serverName...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        if (isRunning) {
            broadcastState(true, null)
            return
        }

        if (configText.isNullOrBlank()) {
            stopVpn(errorMessage = "لا يوجد سيرفر محدد — أضف ملف إعدادات WireGuard (.conf) أولاً")
            return
        }

        if (VpnService.prepare(this) != null) {
            stopVpn(errorMessage = "يرجى منح صلاحية VPN للتطبيق أولاً")
            return
        }

        userStopping = false
        val backend = getOrCreateBackend(this)
        val tunnel = object : Tunnel {
            override fun getName(): String = "myvpn"

            override fun onStateChange(newState: Tunnel.State) {
                if (newState == Tunnel.State.DOWN && isRunning && !userStopping) {
                    markDisconnectedAndStop(errorMessage = null)
                }
            }
        }

        executor.execute {
            try {
                val finalConfig = parseAndBuildConfig(configText, excludedApps)
                if (userStopping) return@execute

                activeTunnel = tunnel
                backend.setState(tunnel, Tunnel.State.UP, finalConfig)

                if (userStopping) {
                    try {
                        backend.setState(tunnel, Tunnel.State.DOWN, null)
                    } catch (_: Exception) { }
                    return@execute
                }

                isRunning = true
                connectedSinceMs = System.currentTimeMillis()
                activeServerName = serverName
                updateNotification("متصل — $serverName")
                broadcastState(true, null)
            } catch (e: BadConfigException) {
                activeTunnel = null
                markDisconnectedAndStop("ملف .conf غير صالح: ${e.reason}")
            } catch (e: BackendException) {
                activeTunnel = null
                markDisconnectedAndStop("فشل تشغيل محرك WireGuard: ${e.reason}")
            } catch (e: Exception) {
                activeTunnel = null
                markDisconnectedAndStop("خطأ في الاتصال: ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun parseAndBuildConfig(configText: String, excludedApps: List<String>): Config {
        val parsed = Config.parse(BufferedReader(StringReader(configText)))
        val oldInterface = parsed.`interface`

        val interfaceBuilder = Interface.Builder()
            .setKeyPair(oldInterface.keyPair)
            .addAddresses(oldInterface.addresses)
            .addDnsServers(oldInterface.dnsServers)
            .addDnsSearchDomains(oldInterface.dnsSearchDomains)

        oldInterface.listenPort.ifPresent { interfaceBuilder.setListenPort(it) }
        oldInterface.mtu.ifPresent { interfaceBuilder.setMtu(it) }

        if (oldInterface.includedApplications.isNotEmpty()) {
            interfaceBuilder.includeApplications(oldInterface.includedApplications)
        } else {
            interfaceBuilder.excludeApplications(oldInterface.excludedApplications)
            // استبعاد MyVPN نفسه لمنع حلقة التوجيه
            interfaceBuilder.excludeApplication(packageName)

            val pm = packageManager
            for (pkg in excludedApps) {
                if (pkg.isBlank() || pkg == packageName) continue
                val isInstalled = try {
                    pm.getApplicationInfo(pkg, 0)
                    true
                } catch (_: Exception) {
                    false
                }
                if (isInstalled) {
                    interfaceBuilder.excludeApplication(pkg)
                }
            }
        }

        return Config.Builder()
            .setInterface(interfaceBuilder.build())
            .addPeers(parsed.peers)
            .build()
    }

    private fun stopVpn(errorMessage: String?) {
        userStopping = true
        val backend = sharedBackend
        val tunnel = activeTunnel

        executor.execute {
            if (backend != null && tunnel != null) {
                try {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                } catch (_: Exception) { }
            }
            activeTunnel = null
            markDisconnectedAndStop(errorMessage)
        }
    }

    private fun markDisconnectedAndStop(errorMessage: String?) {
        isRunning = false
        connectedSinceMs = 0L
        activeServerName = ""

        broadcastState(false, errorMessage)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun broadcastState(connected: Boolean, errorMessage: String?) {
        val stateIntent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_IS_CONNECTED, connected)
            putExtra(EXTRA_SERVER_NAME, activeServerName)
            if (!errorMessage.isNullOrBlank()) {
                putExtra(EXTRA_ERROR_MESSAGE, errorMessage)
            }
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
                description = "يعرض حالة اتصال WireGuard في شريط الإشعارات"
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
