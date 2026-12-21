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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private data class AppEntry(
        val packageName: String,
        val label: String
    )

    companion object {
        private const val PREFS_NAME = "vpn_prefs"
        private const val KEY_EXCLUDED_APPS = "excluded_apps"
    }

    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var connectButton: MaterialButton
    private lateinit var excludedSummaryText: TextView
    private lateinit var splitTunnelButton: MaterialButton
    private lateinit var logText: TextView

    private val excludedApps = mutableSetOf<String>()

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
        excludedSummaryText = findViewById(R.id.excludedSummaryText)
        splitTunnelButton = findViewById(R.id.splitTunnelButton)
        logText = findViewById(R.id.logText)

        excludedApps.addAll(loadExcludedApps())
        updateExcludedSummary()

        connectButton.setOnClickListener {
            if (TunnelVpnService.isRunning) {
                stopVpnService()
            } else {
                checkNotificationAndConnect()
            }
        }

        splitTunnelButton.setOnClickListener {
            showSplitTunnelDialog()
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

    private fun loadExcludedApps(): Set<String> {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_EXCLUDED_APPS, emptySet())?.toSet() ?: emptySet()
    }

    private fun saveExcludedApps() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putStringSet(KEY_EXCLUDED_APPS, HashSet(excludedApps)).apply()
    }

    private fun updateExcludedSummary() {
        val count = excludedApps.size
        excludedSummaryText.text = when (count) {
            0 -> "المستثناة حالياً: 0 تطبيق"
            1 -> "المستثناة حالياً: تطبيق واحد"
            2 -> "المستثناة حالياً: تطبيقان"
            in 3..10 -> "المستثناة حالياً: $count تطبيقات"
            else -> "المستثناة حالياً: $count تطبيقاً"
        }
    }

    private fun showSplitTunnelDialog() {
        splitTunnelButton.isEnabled = false
        val currentExcluded = HashSet(excludedApps)

        Thread {
            try {
                val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.queryIntentActivities(
                        queryIntent,
                        PackageManager.ResolveInfoFlags.of(0L)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.queryIntentActivities(queryIntent, 0)
                }

                val seen = mutableSetOf<String>()
                val apps = mutableListOf<AppEntry>()
                for (info in resolveInfos) {
                    val pkg = info.activityInfo?.packageName ?: continue
                    if (pkg == packageName || !seen.add(pkg)) continue
                    val label = try {
                        info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    apps.add(AppEntry(pkg, if (label.isNotEmpty()) label else pkg))
                }

                apps.sortWith(
                    compareBy<AppEntry>(
                        { !currentExcluded.contains(it.packageName) },
                        { it.label.lowercase(Locale.getDefault()) }
                    )
                )

                runOnUiThread {
                    splitTunnelButton.isEnabled = true
                    if (isFinishing || isDestroyed) return@runOnUiThread

                    if (apps.isEmpty()) {
                        appendLog("لم يتم العثور على تطبيقات أخرى للاستثناء")
                        return@runOnUiThread
                    }

                    val labels = apps.map { it.label }.toTypedArray()
                    val checked = BooleanArray(apps.size) { index ->
                        currentExcluded.contains(apps[index].packageName)
                    }

                    MaterialAlertDialogBuilder(this)
                        .setTitle("اختر التطبيقات المستثناة")
                        .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                            checked[which] = isChecked
                        }
                        .setPositiveButton("حفظ") { _, _ ->
                            val updated = mutableSetOf<String>()
                            for (i in apps.indices) {
                                if (checked[i]) {
                                    updated.add(apps[i].packageName)
                                }
                            }
                            excludedApps.clear()
                            excludedApps.addAll(updated)
                            saveExcludedApps()
                            updateExcludedSummary()
                            appendLog("تم حفظ الاستثناءات (${excludedApps.size})")
                            if (TunnelVpnService.isRunning) {
                                appendLog("تنبيه: افصل وأعد الاتصال لتطبيق التغيير")
                            }
                        }
                        .setNeutralButton("مسح الكل") { _, _ ->
                            excludedApps.clear()
                            saveExcludedApps()
                            updateExcludedSummary()
                            appendLog("تم مسح قائمة التطبيقات المستثناة")
                            if (TunnelVpnService.isRunning) {
                                appendLog("تنبيه: افصل وأعد الاتصال لتطبيق التغيير")
                            }
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    splitTunnelButton.isEnabled = true
                    if (!isFinishing && !isDestroyed) {
                        appendLog("تعذّر تحميل التطبيقات: ${e.message ?: "خطأ غير معروف"}")
                    }
                }
            }
        }.start()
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
        val excludedList = ArrayList(excludedApps)
        appendLog("جاري تشغيل الخدمة (المستثناة: ${excludedList.size})...")
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_CONNECT
            putStringArrayListExtra(TunnelVpnService.EXTRA_EXCLUDED_APPS, excludedList)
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
