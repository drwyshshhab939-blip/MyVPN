package com.shehab.myvpn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.StringReader
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MainActivity : AppCompatActivity() {

    private data class AppEntry(
        val packageName: String,
        val label: String
    )

    private data class ServerEntry(
        val id: String,
        val name: String,
        val configText: String,
        val endpoint: String
    )

    companion object {
        private const val PREFS_NAME = "vpn_prefs"
        private const val KEY_EXCLUDED_APPS = "excluded_apps"
        private const val KEY_SERVERS_ENC = "servers_encrypted_v1"
        private const val KEY_SELECTED_SERVER_ID = "selected_server_id"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "myvpn_servers_aes_key"
        private const val MAX_CONFIG_CHARS = 65536
        private const val MAX_LOG_LINES = 80
        private const val CONNECT_TIMEOUT_MS = 15000L
    }

    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var trafficStatsText: TextView
    private lateinit var serverNameText: TextView
    private lateinit var connectButton: MaterialButton
    private lateinit var selectedServerSummaryText: TextView
    private lateinit var manageServersButton: MaterialButton
    private lateinit var addServerButton: MaterialButton
    private lateinit var excludedSummaryText: TextView
    private lateinit var splitTunnelButton: MaterialButton
    private lateinit var clearLogButton: TextView
    private lateinit var logText: TextView

    private val excludedApps = mutableSetOf<String>()
    private val servers = mutableListOf<ServerEntry>()
    private var selectedServerId: String? = null
    private var pendingImportName: String = ""

    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            updateTimerAndStats()
            if (TunnelVpnService.isRunning) {
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (!TunnelVpnService.isRunning) {
            updateUi(false)
            appendLog("انتهت مهلة انتظار استجابة الخدمة — جرّب إعادة المحاولة")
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

    private val confFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        handleImportedConfigUri(uri)
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val connected = intent?.getBooleanExtra(TunnelVpnService.EXTRA_IS_CONNECTED, false) ?: false
            val serverName = intent?.getStringExtra(TunnelVpnService.EXTRA_SERVER_NAME).orEmpty()
            val errorMsg = intent?.getStringExtra(TunnelVpnService.EXTRA_ERROR_MESSAGE)

            updateUi(connected)

            when {
                connected -> {
                    val label = serverName.ifBlank { getSelectedServer()?.name ?: "WireGuard" }
                    appendLog("تم الاتصال بنجاح عبر WireGuard — $label")
                }
                !errorMsg.isNullOrBlank() -> appendLog("فشل الاتصال: $errorMsg")
                else -> appendLog("تم قطع الاتصال")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        timerText = findViewById(R.id.timerText)
        trafficStatsText = findViewById(R.id.trafficStatsText)
        serverNameText = findViewById(R.id.serverNameText)
        connectButton = findViewById(R.id.connectButton)
        selectedServerSummaryText = findViewById(R.id.selectedServerSummaryText)
        manageServersButton = findViewById(R.id.manageServersButton)
        addServerButton = findViewById(R.id.addServerButton)
        excludedSummaryText = findViewById(R.id.excludedSummaryText)
        splitTunnelButton = findViewById(R.id.splitTunnelButton)
        clearLogButton = findViewById(R.id.clearLogButton)
        logText = findViewById(R.id.logText)

        excludedApps.addAll(loadExcludedApps())
        loadEncryptedServers()
        updateExcludedSummary()
        updateServerSummary()

        connectButton.setOnClickListener {
            if (TunnelVpnService.isRunning) {
                stopVpnService()
            } else {
                if (getSelectedServer() == null) {
                    appendLog("أضف سيرفر WireGuard (.conf) أولاً قبل الاتصال")
                    showAddServerDialog()
                } else {
                    checkNotificationAndConnect()
                }
            }
        }

        manageServersButton.setOnClickListener {
            showManageServersDialog()
        }

        addServerButton.setOnClickListener {
            showAddServerDialog()
        }

        splitTunnelButton.setOnClickListener {
            showSplitTunnelDialog()
        }

        clearLogButton.setOnClickListener {
            logText.text = ""
        }

        appendLog("التطبيق جاهز (التخزين مشفّر بـ Android Keystore)")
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
        timerHandler.removeCallbacks(connectTimeoutRunnable)
        super.onStop()
    }

    // ---------- تشفير وتخزين السيرفرات بـ Android Keystore ----------

    private fun getOrCreateKeystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encryptString(plainText: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64:$dataB64"
    }

    private fun decryptString(payload: String): String {
        val parts = payload.split(":")
        require(parts.size == 2) { "Invalid encrypted payload" }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }

    private fun loadEncryptedServers() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        selectedServerId = prefs.getString(KEY_SELECTED_SERVER_ID, null)
        val encrypted = prefs.getString(KEY_SERVERS_ENC, null)

        servers.clear()
        if (!encrypted.isNullOrBlank()) {
            try {
                val jsonText = decryptString(encrypted)
                val array = JSONArray(jsonText)
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val name = obj.optString("name")
                    val config = obj.optString("config")
                    val endpoint = obj.optString("endpoint")
                    if (id.isNotBlank() && name.isNotBlank() && config.isNotBlank()) {
                        servers.add(ServerEntry(id, name, config, endpoint))
                    }
                }
            } catch (_: Exception) {
                appendLog("تعذّر فك تشفير السيرفرات المحفوظة — قد تحتاج لإضافتها مجدداً")
            }
        }

        if (servers.isEmpty()) {
            selectedServerId = null
        } else if (servers.none { it.id == selectedServerId }) {
            selectedServerId = servers.first().id
        }
    }

    private fun saveEncryptedServers(): Boolean {
        return try {
            val array = JSONArray()
            for (srv in servers) {
                val obj = JSONObject().apply {
                    put("id", srv.id)
                    put("name", srv.name)
                    put("config", srv.configText)
                    put("endpoint", srv.endpoint)
                }
                array.put(obj)
            }
            val encrypted = encryptString(array.toString())
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_SERVERS_ENC, encrypted)
                .putString(KEY_SELECTED_SERVER_ID, selectedServerId)
                .apply()
            true
        } catch (e: Exception) {
            appendLog("خطأ أثناء تشفير السيرفرات: ${e.localizedMessage ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun getSelectedServer(): ServerEntry? {
        val id = selectedServerId ?: return null
        return servers.firstOrNull { it.id == id }
    }

    private fun updateServerSummary() {
        val count = servers.size
        val selected = getSelectedServer()
        selectedServerSummaryText.text = when {
            count == 0 -> "المحفوظة حالياً: 0 سيرفر (أضف ملف .conf)"
            selected != null && selected.endpoint.isNotBlank() ->
                "المحفوظة: $count | المختار: ${selected.name} (${selected.endpoint})"
            selected != null ->
                "المحفوظة: $count | المختار: ${selected.name}"
            else -> "المحفوظة حالياً: $count سيرفر"
        }

        serverNameText.text = when {
            TunnelVpnService.isRunning -> {
                val active = TunnelVpnService.activeServerName.ifBlank { selected?.name ?: "WireGuard" }
                "السيرفر: $active"
            }
            selected != null -> "السيرفر المختار: ${selected.name}"
            else -> "السيرفر: لم يتم اختيار سيرفر"
        }
    }

    // ---------- إدارة وإضافة السيرفرات ----------

    private fun handleImportedConfigUri(uri: Uri) {
        try {
            val content = contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(MAX_CONFIG_CHARS + 1)
                val bytesRead = input.read(buffer)
                if (bytesRead <= 0) ""
                else if (bytesRead > MAX_CONFIG_CHARS) {
                    appendLog("الملف المختار كبير جداً — تأكد أنه ملف .conf")
                    return
                } else String(buffer, 0, bytesRead, Charsets.UTF_8)
            }.orEmpty()

            if (content.isBlank()) {
                appendLog("الملف فارغ أو تعذّر قراءته")
                return
            }

            val fileName = getDisplayName(uri)
                .removeSuffix(".conf")
                .removeSuffix(".CONF")
                .trim()
            val prefillName = pendingImportName.ifBlank { fileName }
            pendingImportName = ""

            showAddServerDialog(prefillName = prefillName, prefillConfig = content)
        } catch (e: Exception) {
            appendLog("تعذّر فتح الملف: ${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    private fun getDisplayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0 && cursor.moveToFirst()) cursor.getString(col).orEmpty() else ""
                }.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun showAddServerDialog(prefillName: String = "", prefillConfig: String = "") {
        val padding = dpToPx(20)
        val smallGap = dpToPx(8)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dpToPx(12), padding, dpToPx(4))
        }

        val nameLabel = TextView(this).apply {
            text = "اسم السيرفر"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
        }
        val nameInput = EditText(this).apply {
            hint = "مثال: Germany-1"
            setText(prefillName)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }

        val configLabel = TextView(this).apply {
            text = "محتوى ملف WireGuard (.conf)"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
            setPadding(0, dpToPx(12), 0, 0)
        }
        val configInput = EditText(this).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ...\n\n[Peer]\nPublicKey = ...\nEndpoint = ...\nAllowedIPs = 0.0.0.0/0, ::/0"
            setText(prefillConfig)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        val errorView = TextView(this).apply {
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_red))
            textSize = 13f
            setPadding(0, smallGap, 0, 0)
            visibility = View.GONE
        }

        container.addView(nameLabel)
        container.addView(nameInput)
        container.addView(configLabel)
        container.addView(configInput)
        container.addView(errorView)

        val scrollView = ScrollView(this).apply {
            addView(container)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("إضافة سيرفر WireGuard")
            .setView(scrollView)
            .setPositiveButton("حفظ مشفّر", null)
            .setNeutralButton("استيراد .conf") { _, _ ->
                pendingImportName = nameInput.text?.toString()?.trim().orEmpty()
                confFilePickerLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton("إلغاء", null)
            .create()

        dialog.setOnShowListener {
            val saveButton = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            saveButton.setOnClickListener {
                val name = nameInput.text?.toString()?.trim().orEmpty()
                val configText = configInput.text?.toString()?.trim().orEmpty()

                if (name.isEmpty()) {
                    errorView.text = "اكتب اسماً للسيرفر أولاً"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (configText.isEmpty()) {
                    errorView.text = "الصق نص ملف .conf أو اضغط استيراد .conf"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (configText.length > MAX_CONFIG_CHARS) {
                    errorView.text = "حجم نص الإعدادات أكبر من المسموح"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                val parsedEndpoint = try {
                    val parsed = Config.parse(BufferedReader(StringReader(configText)))
                    if (parsed.peers.isEmpty()) {
                        errorView.text = "ملف .conf لا يحتوي على قسم [Peer]"
                        errorView.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                    parsed.peers.firstOrNull()?.endpoint?.orElse(null)?.toString().orEmpty()
                } catch (e: BadConfigException) {
                    errorView.text = "ملف .conf غير صالح: ${e.reason}"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                } catch (e: Exception) {
                    errorView.text = "تعذّر قراءة ملف .conf: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                val entry = ServerEntry(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    configText = configText,
                    endpoint = parsedEndpoint
                )
                servers.add(entry)
                val previousSelected = selectedServerId
                selectedServerId = entry.id

                if (!saveEncryptedServers()) {
                    servers.removeAt(servers.lastIndex)
                    selectedServerId = previousSelected
                    errorView.text = "تعذّر تشفير وحفظ السيرفر على الجهاز"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                updateServerSummary()
                appendLog("تم حفظ وتشفير السيرفر: $name")
                if (TunnelVpnService.isRunning) {
                    appendLog("تنبيه: افصل وأعد الاتصال لاستخدام السيرفر الجديد")
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showManageServersDialog() {
        if (servers.isEmpty()) {
            appendLog("لا توجد سيرفرات محفوظة بعد")
            showAddServerDialog()
            return
        }

        val labels = servers.map { srv ->
            if (srv.endpoint.isNotBlank()) "${srv.name}\n${srv.endpoint}" else srv.name
        }.toTypedArray()

        var chosenIndex = servers.indexOfFirst { it.id == selectedServerId }.let {
            if (it >= 0) it else 0
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("اختيار / إدارة السيرفرات")
            .setSingleChoiceItems(labels, chosenIndex) { _, which ->
                chosenIndex = which
            }
            .setPositiveButton("اختيار") { _, _ ->
                if (chosenIndex in servers.indices) {
                    val picked = servers[chosenIndex]
                    selectedServerId = picked.id
                    saveEncryptedServers()
                    updateServerSummary()
                    appendLog("تم اختيار السيرفر: ${picked.name}")
                    if (TunnelVpnService.isRunning) {
                        appendLog("تنبيه: افصل وأعد الاتصال للتبديل للسيرفر المختار")
                    }
                }
            }
            .setNeutralButton("حذف المحدد") { _, _ ->
                if (chosenIndex in servers.indices) {
                    confirmDeleteServer(servers[chosenIndex])
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun confirmDeleteServer(server: ServerEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle("حذف السيرفر")
            .setMessage("هل تريد حذف السيرفر «${server.name}» من التخزين المشفّر؟")
            .setPositiveButton("حذف") { _, _ ->
                val removedIdx = servers.indexOfFirst { it.id == server.id }
                if (removedIdx >= 0) {
                    servers.removeAt(removedIdx)
                    if (selectedServerId == server.id) {
                        selectedServerId = servers.firstOrNull()?.id
                    }
                    saveEncryptedServers()
                    updateServerSummary()
                    appendLog("تم حذف السيرفر: ${server.name}")
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    // ---------- Split Tunneling ----------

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

    // ---------- الاتصال بالخدمة وتحديث الواجهة ----------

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
        val server = getSelectedServer()
        if (server == null) {
            appendLog("لا يوجد سيرفر محدد — أضف سيرفراً أولاً")
            return
        }

        val excludedList = ArrayList(excludedApps)
        connectButton.isEnabled = false
        connectButton.text = "جاري الاتصال..."
        appendLog("جاري تشغيل WireGuard على «${server.name}» (المستثناة: ${excludedList.size})...")

        timerHandler.removeCallbacks(connectTimeoutRunnable)
        timerHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)

        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_CONNECT
            putExtra(TunnelVpnService.EXTRA_CONFIG_TEXT, server.configText)
            putExtra(TunnelVpnService.EXTRA_SERVER_NAME, server.name)
            putStringArrayListExtra(TunnelVpnService.EXTRA_EXCLUDED_APPS, excludedList)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVpnService() {
        connectButton.isEnabled = false
        connectButton.text = "جاري القطع..."
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    private fun updateUi(connected: Boolean) {
        timerHandler.removeCallbacks(timerRunnable)
        timerHandler.removeCallbacks(connectTimeoutRunnable)
        connectButton.isEnabled = true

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
            trafficStatsText.text = "↓ 0 B   ↑ 0 B"
            connectButton.text = "اتصال"
            connectButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_orange)
            )
        }
        updateServerSummary()
    }

    private fun updateTimerAndStats() {
        val started = TunnelVpnService.connectedSinceMs
        if (started <= 0L) {
            timerText.text = "00:00:00"
        } else {
            val elapsedSec = ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L)
            val hours = elapsedSec / 3600
            val minutes = (elapsedSec % 3600) / 60
            val seconds = elapsedSec % 60
            timerText.text = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        }

        val stats = TunnelVpnService.getTrafficStats()
        if (stats != null) {
            trafficStatsText.text = "↓ ${formatBytes(stats.first)}   ↑ ${formatBytes(stats.second)}"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b < 1024L -> "$b B"
            b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun appendLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$time] $message"
        val current = logText.text?.toString().orEmpty()
        val combined = if (current.isBlank()) line else "$line\n$current"
        logText.text = combined.lineSequence().take(MAX_LOG_LINES).joinToString("\n")
    }
}

