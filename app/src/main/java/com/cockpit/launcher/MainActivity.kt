package com.cockpit.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var sensorManager: VehicleSensorManager
    private lateinit var obdManager: Obd2Manager
    private lateinit var assistantManager: ApexAssistantManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pageReady = false
    private var a2dpProxy: BluetoothProfile? = null
    private var headsetProxy: BluetoothProfile? = null
    private var novaReceiverRegistered = false
    private var screenReceiverRegistered = false
    private var pendingWakeStartAfterPermission = false

    private val btProfileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) a2dpProxy = proxy
            if (profile == BluetoothProfile.HEADSET) headsetProxy = proxy
            if (pageReady) pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dpProxy = null
            if (profile == BluetoothProfile.HEADSET) headsetProxy = null
            if (pageReady) pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
        }
    }

    private val novaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NovaWakeService.ACTION_NOVA_WAKE -> {
                    val trailing = intent.getStringExtra(NovaWakeService.EXTRA_COMMAND).orEmpty()
                    assistantManager.playWakeChime()
                    pushJsonEvent(
                        "onNativeNovaWake",
                        JSONObject().apply {
                            put("command", trailing)
                        }.toString()
                    )
                }
                NovaWakeService.ACTION_NOVA_STATUS -> {
                    val state = intent.getStringExtra(NovaWakeService.EXTRA_STATE).orEmpty()
                    val msg = intent.getStringExtra(NovaWakeService.EXTRA_MESSAGE).orEmpty()
                    pushJsonEvent(
                        "onNativeNovaStatus",
                        JSONObject().apply {
                            put("state", state)
                            put("message", msg)
                        }.toString()
                    )
                }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> recordCarPauseTimestamp()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> notifyCarStart()
            }
        }
    }

    private fun recordCarPauseTimestamp() {
        val now = System.currentTimeMillis()
        runCatching {
            getSharedPreferences(CLOCK_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(LAST_SLEEP_KEY, now)
                .apply()
        }
        pushJsonEvent("onNativeCarPause", now.toString())
    }

    private fun notifyCarStart() {
        val now = System.currentTimeMillis()
        val lastSleep = runCatching {
            getSharedPreferences(CLOCK_PREFS, Context.MODE_PRIVATE)
                .getLong(LAST_SLEEP_KEY, 0L)
        }.getOrDefault(0L)
        mainHandler.post {
            if (!pageReady) return@post
            try {
                webView.evaluateJavascript(
                    "if(window.onNativeCarStart){window.onNativeCarStart($now,$lastSleep);}",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    private val telemetryTick = object : Runnable {
        override fun run() {
            if (pageReady) {
                pushJsonEvent("onNativeTelemetry", sensorManager.getSnapshotJson())
                pushJsonEvent("onNativeMediaSession", ApexMediaListenerService.getSessionSnapshotJson(this@MainActivity))
                pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
            }
            mainHandler.postDelayed(this, TELEMETRY_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecoveryHandler()
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Color.parseColor("#06070A"))

        sensorManager = VehicleSensorManager(this)
        obdManager = Obd2Manager(this) { json ->
            pushJsonEvent("onNativeObd", json)
        }
        assistantManager = ApexAssistantManager(this) { json ->
            pushJsonEvent("onNativeAssistantEvent", json)
        }
        assistantManager.init()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#06070A"))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        configureWebView(webView)
        setContentView(webView)
        enterImmersiveMode()
        requestEssentialPermissions()
        bindBluetoothProfiles()
        registerNovaReceiver()
        registerScreenReceiver()
        maybeAutoStartNovaWake()

        if (savedInstanceState == null) {
            webView.loadUrl(ASSET_ENTRY_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setGeolocationEnabled(true)
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            textZoom = 100
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
        }

        view.addJavascriptInterface(AndroidBridge(this), BRIDGE_NAME)

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                pushJsonEvent("onNativeTelemetry", sensorManager.getSnapshotJson())
                pushJsonEvent("onNativeMediaSession", ApexMediaListenerService.getSessionSnapshotJson(this@MainActivity))
                pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
                pushJsonEvent("onNativeObd", obdManager.snapshotJson())
                notifyCarStart()
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_FILE_CHOOSER)
                    true
                } catch (_: Throwable) {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = null
                    false
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE_CHOOSER) {
            val result = if (resultCode == RESULT_OK && data != null) {
                WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            } else {
                null
            }
            fileUploadCallback?.onReceiveValue(result)
            fileUploadCallback = null
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            sensorManager.startGpsIfPermitted()
            maybeAutoStartNovaWake()
            pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
        } else if (requestCode == REQ_MIC_PERMISSION) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                if (pendingWakeStartAfterPermission) {
                    pendingWakeStartAfterPermission = false
                    startNovaWakeServiceInternal()
                } else {
                    assistantManager.startSingleListen()
                }
            } else {
                pendingWakeStartAfterPermission = false
                pushJsonEvent(
                    "onNativeAssistantEvent",
                    JSONObject().apply {
                        put("type", "error")
                        put("message", "Microphone permission denied.")
                        put("listening", false)
                    }.toString()
                )
                pushJsonEvent(
                    "onNativeNovaStatus",
                    JSONObject().apply {
                        put("state", "permission_required")
                        put("message", "Microphone permission denied. Grant it in App Settings to use NOVA wake word.")
                    }.toString()
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        acquireWakeLockSafe()
        sensorManager.start()
        maybeAutoStartNovaWake()
        mainHandler.removeCallbacks(telemetryTick)
        mainHandler.post(telemetryTick)
        webView.onResume()
        notifyCarStart()
    }

    override fun onPause() {
        recordCarPauseTimestamp()
        mainHandler.removeCallbacks(telemetryTick)
        assistantManager.stopListen()
        sensorManager.stop()
        webView.onPause()
        releaseWakeLockSafe()
        super.onPause()
    }

    override fun onDestroy() {
        recordCarPauseTimestamp()
        mainHandler.removeCallbacks(telemetryTick)
        unregisterNovaReceiver()
        unregisterScreenReceiver()
        unbindBluetoothProfiles()
        sensorManager.stop()
        obdManager.release()
        assistantManager.release()
        releaseWakeLockSafe()
        try {
            webView.removeJavascriptInterface(BRIDGE_NAME)
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Home launcher back-press guard
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val mediaAction = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "previous"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "play_pause"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
            KeyEvent.KEYCODE_BACK -> return true
            else -> null
        }

        if (mediaAction != null) {
            runOnUiThread {
                try {
                    webView.evaluateJavascript(
                        "if(window.onHardwareMediaKey){window.onHardwareMediaKey('$mediaAction');}",
                        null
                    )
                } catch (_: Throwable) {
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun pushJsonEvent(fnName: String, json: String) {
        mainHandler.post {
            if (!pageReady) return@post
            try {
                webView.evaluateJavascript(
                    "if(window.$fnName){window.$fnName($json);}",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private fun acquireWakeLockSafe() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm?.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "PriCar::ScreenWakeLock"
                )?.apply { setReferenceCounted(false) }
            }
            wakeLock?.let { if (!it.isHeld) it.acquire(4 * 60 * 60 * 1000L) }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLockSafe() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
    }

    private fun requestEssentialPermissions() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    private fun isNovaWakePrefEnabled(): Boolean {
        return try {
            getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                .getBoolean(NOVA_WAKE_ENABLED_KEY, true)
        } catch (_: Throwable) {
            true
        }
    }

    private fun setNovaWakePrefEnabled(enabled: Boolean) {
        try {
            getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(NOVA_WAKE_ENABLED_KEY, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun maybeAutoStartNovaWake() {
        if (!isNovaWakePrefEnabled()) return
        if (!assistantManager.hasMicPermission()) {
            pushJsonEvent(
                "onNativeNovaStatus",
                JSONObject().apply {
                    put("state", "permission_required")
                    put("message", "Grant microphone permission for hands-free \"Nova\" wake word.")
                }.toString()
            )
            return
        }
        if (NovaWakeService.currentState != "listening" && NovaWakeService.currentState != "paused") {
            startNovaWakeServiceInternal()
        }
    }

    private fun registerNovaReceiver() {
        if (novaReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(NovaWakeService.ACTION_NOVA_WAKE)
                addAction(NovaWakeService.ACTION_NOVA_STATUS)
            }
            ContextCompat.registerReceiver(
                this,
                novaReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            novaReceiverRegistered = true
        } catch (_: Throwable) {
            novaReceiverRegistered = false
        }
    }

    private fun unregisterNovaReceiver() {
        if (!novaReceiverRegistered) return
        try {
            unregisterReceiver(novaReceiver)
        } catch (_: Throwable) {
        }
        novaReceiverRegistered = false
    }

    private fun bindBluetoothProfiles() {
        try {
            val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: return
            adapter.getProfileProxy(this, btProfileListener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(this, btProfileListener, BluetoothProfile.HEADSET)
        } catch (_: Throwable) {
        }
    }

    private fun unbindBluetoothProfiles() {
        try {
            val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: return
            a2dpProxy?.let { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) }
            headsetProxy?.let { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        } catch (_: Throwable) {
        }
        a2dpProxy = null
        headsetProxy = null
    }

    private fun startNovaWakeServiceInternal() {
        try {
            val intent = Intent(this, NovaWakeService::class.java).apply {
                action = NovaWakeService.ACTION_START
            }
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Throwable) {
            pushJsonEvent(
                "onNativeNovaStatus",
                JSONObject().apply {
                    put("state", "unavailable")
                    put("message", "Could not start NOVA wake service on this Android build.")
                }.toString()
            )
        }
    }

    private fun stopNovaWakeServiceInternal() {
        try {
            val intent = Intent(this, NovaWakeService::class.java).apply {
                action = NovaWakeService.ACTION_STOP
            }
            startService(intent)
        } catch (_: Throwable) {
            runCatching { stopService(Intent(this, NovaWakeService::class.java)) }
        }
    }

    private fun resolveDeviceCategory(device: BluetoothDevice): String {
        return try {
            when (device.bluetoothClass?.majorDeviceClass) {
                BluetoothClass.Device.Major.PHONE -> "Phone"
                BluetoothClass.Device.Major.AUDIO_VIDEO -> "Audio"
                BluetoothClass.Device.Major.WEARABLE -> "Wearable"
                BluetoothClass.Device.Major.COMPUTER -> "Computer"
                else -> "Device"
            }
        } catch (_: SecurityException) {
            "Device"
        }
    }

    private fun readDeviceBattery(device: BluetoothDevice): Int {
        return try {
            val method = device.javaClass.getMethod("getBatteryLevel")
            val value = method.invoke(device) as? Int ?: -1
            if (value in 0..100) value else -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun isDeviceConnectedReflection(device: BluetoothDevice): Boolean {
        return try {
            val method = device.javaClass.getMethod("isConnected")
            (method.invoke(device) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildConnectivityJson(): String {
        var btSupported = false
        var btPermission = false
        var btEnabled = false
        var btConnectedDevice = ""
        var btConnectedPhone = ""
        var btConnectedAudio = ""
        var btPairedCount = 0
        val btDevices = JSONArray()

        try {
            val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = btManager?.adapter
            btSupported = adapter != null
            btPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED

            if (adapter != null) {
                btEnabled = adapter.isEnabled
                if (btEnabled && btPermission) {
                    try {
                        val connectedA2dp = a2dpProxy?.connectedDevices.orEmpty().map { it.address }.toSet()
                        val connectedHfp = headsetProxy?.connectedDevices.orEmpty().map { it.address }.toSet()
                        val bonded = adapter.bondedDevices.orEmpty()
                        btPairedCount = bonded.size

                        val seen = HashSet<String>()
                        val ordered = bonded.sortedByDescending {
                            connectedA2dp.contains(it.address) || connectedHfp.contains(it.address) || isDeviceConnectedReflection(it)
                        }

                        for (device in ordered) {
                            val addr = device.address ?: continue
                            if (!seen.add(addr)) continue
                            val name = device.name?.trim().orEmpty().ifBlank { "Bluetooth Device" }
                            val category = resolveDeviceCategory(device)
                            val inA2dp = connectedA2dp.contains(addr)
                            val inHfp = connectedHfp.contains(addr)
                            val connected = inA2dp || inHfp || isDeviceConnectedReflection(device)
                            val battery = readDeviceBattery(device)

                            val profileType = when {
                                inA2dp && inHfp -> "Audio & Calls"
                                inA2dp -> "Bluetooth Audio"
                                inHfp -> "Hands-Free"
                                category == "Phone" -> "Smartphone"
                                else -> category
                            }

                            if (connected) {
                                if (btConnectedDevice.isBlank()) btConnectedDevice = name
                                if (category == "Phone" && btConnectedPhone.isBlank()) btConnectedPhone = name
                                if ((inA2dp || category == "Audio") && btConnectedAudio.isBlank()) btConnectedAudio = name
                            }

                            btDevices.put(JSONObject().apply {
                                put("name", name)
                                put("category", category)
                                put("type", profileType)
                                put("connected", connected)
                                if (battery in 0..100) put("battery", battery)
                            })
                        }
                    } catch (_: SecurityException) {
                    }
                }
            }
        } catch (_: Throwable) {
        }

        var wifiEnabled = false
        var wifiConnected = false
        var wifiSsid = ""
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                wifiEnabled = wm.isWifiEnabled
            }
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork
                val caps = cm.getNetworkCapabilities(active)
                wifiConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (wifiConnected && wm != null) {
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                val rawSsid = info?.ssid?.replace("\"", "").orEmpty()
                if (rawSsid.isNotBlank() && rawSsid != "<unknown ssid>") {
                    wifiSsid = rawSsid
                }
            }
        } catch (_: Throwable) {
        }

        var hotspotEnabled = false
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
                m.isAccessible = true
                hotspotEnabled = (m.invoke(wm) as? Boolean) == true
            }
        } catch (_: Throwable) {
        }

        var usbPhoneConnected = false
        var usbDeviceName = ""
        try {
            val usb = getSystemService(Context.USB_SERVICE) as? UsbManager
            if (usb != null) {
                val accList = usb.accessoryList.orEmpty()
                if (accList.isNotEmpty()) {
                    usbPhoneConnected = true
                    usbDeviceName = listOfNotNull(accList[0].manufacturer, accList[0].model)
                        .joinToString(" ").trim().ifBlank { "USB Accessory" }
                } else {
                    val dev = usb.deviceList.values.firstOrNull()
                    if (dev != null) {
                        usbPhoneConnected = true
                        usbDeviceName = dev.productName?.trim().orEmpty()
                            .ifBlank { dev.manufacturerName?.trim().orEmpty() }
                            .ifBlank { "USB Device" }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val hasLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        val canWriteSettings = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(this)

        return JSONObject().apply {
            put("bluetoothSupported", btSupported)
            put("bluetoothPermission", btPermission)
            put("bluetoothEnabled", btEnabled)
            put("bluetoothConnectedDevice", btConnectedDevice)
            put("bluetoothConnectedPhone", btConnectedPhone)
            put("bluetoothConnectedAudio", btConnectedAudio)
            put("bluetoothPairedCount", btPairedCount)
            put("bluetoothDevices", btDevices)
            put("wifiEnabled", wifiEnabled)
            put("wifiConnected", wifiConnected)
            put("wifiSsid", wifiSsid)
            put("hotspotEnabled", hotspotEnabled)
            put("usbPhoneConnected", usbPhoneConnected)
            put("usbDeviceName", usbDeviceName)
            put("locationPermission", hasLocation)
            put("canWriteSettings", canWriteSettings)
            put("androidAutoInstalled", isPackagePresent(AA_OFFICIAL_PKG))
            put("hurInstalled", isPackagePresent(HUR_PRIMARY_PKG) || isPackagePresent(HUR_TRIAL_PKG))
            put("carPlayReceiverInstalled", isPackagePresent(CARPLAY_RECEIVER_PKG))
            put("novaWakeState", NovaWakeService.currentState)
            put("novaWakeMessage", NovaWakeService.currentMessage)
        }.toString()
    }

    private fun isPackagePresent(pkg: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun installCrashRecoveryHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val enabled = try {
                getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(CRASH_RECOVERY_ENABLED_KEY, true)
            } catch (_: Throwable) {
                true
            }
            val canRestart = enabled && recordCrashAndShouldRestart(applicationContext)
            if (canRestart) {
                try {
                    val restartIntent = Intent(applicationContext, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                    val pending = PendingIntent.getActivity(applicationContext, REQ_CRASH_RESTART, restartIntent, flags)
                    val alarm = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    alarm?.set(AlarmManager.RTC, System.currentTimeMillis() + 650L, pending)
                } catch (_: Throwable) {
                }
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            } else {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun recordCrashAndShouldRestart(ctx: Context): Boolean {
        return try {
            val prefs = ctx.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val oldArray = JSONArray(prefs.getString(CRASH_TIMESTAMPS_KEY, "[]") ?: "[]")
            val recent = JSONArray()
            for (i in 0 until oldArray.length()) {
                val ts = oldArray.optLong(i, 0L)
                if (now - ts <= CRASH_WINDOW_MS) recent.put(ts)
            }
            recent.put(now)
            prefs.edit().putString(CRASH_TIMESTAMPS_KEY, recent.toString()).commit()
            recent.length() < MAX_CRASHES_IN_WINDOW
        } catch (_: Throwable) {
            false
        }
    }

    inner class AndroidBridge(private val context: Context) {

        @JavascriptInterface
        fun launchApp(packageName: String) {
            runOnUiThread {
                val primary = context.packageManager.getLaunchIntentForPackage(packageName)
                val target = when {
                    primary != null -> primary
                    packageName == HUR_PRIMARY_PKG -> context.packageManager.getLaunchIntentForPackage(HUR_TRIAL_PKG)
                    else -> null
                }
                if (target != null) {
                    try {
                        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(target)
                    } catch (_: Throwable) {
                        Toast.makeText(context, "Unable to open selected app", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(context, "App not installed on this device", Toast.LENGTH_SHORT).show()
                }
            }
        }

        private fun findLaunchIntentByLabel(vararg keywords: String): Intent? {
            return try {
                val pm = context.packageManager
                val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val matches = pm.queryIntentActivities(query, 0)
                for (ri in matches) {
                    val label = ri.loadLabel(pm)?.toString()?.lowercase(java.util.Locale.US).orEmpty()
                    if (keywords.any { kw -> label.contains(kw) }) {
                        val pkg = ri.activityInfo?.packageName ?: continue
                        val intent = pm.getLaunchIntentForPackage(pkg)
                        if (intent != null) return intent
                    }
                }
                null
            } catch (_: Throwable) {
                null
            }
        }

        @JavascriptInterface
        fun launchAndroidAuto(): Boolean {
            val order = listOf(HUR_PRIMARY_PKG, HUR_TRIAL_PKG, AA_OFFICIAL_PKG)
            for (pkg in order) {
                val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                if (intent != null && tryStartIntent(intent)) return true
            }
            val byLabel = findLaunchIntentByLabel("headunit reloaded", "head unit reloaded")
            if (byLabel != null && tryStartIntent(byLabel)) return true
            return false
        }

        @JavascriptInterface
        fun launchCarPlay(): Boolean {
            val intent = context.packageManager.getLaunchIntentForPackage(CARPLAY_RECEIVER_PKG)
            if (intent != null && tryStartIntent(intent)) return true
            val byLabel = findLaunchIntentByLabel("diplay")
            if (byLabel != null && tryStartIntent(byLabel)) return true
            return false
        }

        @JavascriptInterface
        fun openAppStore(packageName: String, searchQuery: String) {
            runOnUiThread {
                val pkg = packageName.trim()
                val query = searchQuery.trim()
                val candidates = mutableListOf<Intent>()
                if (pkg.isNotEmpty()) {
                    candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
                }
                if (query.isNotEmpty()) {
                    val enc = Uri.encode(query)
                    candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$enc&c=apps")))
                    candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=$enc&c=apps")))
                }
                if (pkg.isNotEmpty()) {
                    candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
                }
                for (it in candidates) {
                    if (tryStartIntent(it)) return@runOnUiThread
                }
                Toast.makeText(context, "No app store available to install $query", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun isAppInstalled(packageName: String): Boolean {
            return if (packageName == HUR_PRIMARY_PKG) {
                isPackagePresent(HUR_PRIMARY_PKG) || isPackagePresent(HUR_TRIAL_PKG)
            } else {
                isPackagePresent(packageName)
            }
        }

        @JavascriptInterface
        fun getInstalledApps(): String {
            val result = JSONArray()
            try {
                val pm = context.packageManager
                val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(query, 0)
                }
                val seen = HashSet<String>()
                list.sortedBy { it.loadLabel(pm)?.toString()?.lowercase().orEmpty() }.forEach { info ->
                    val pkg = info.activityInfo?.packageName ?: return@forEach
                    if (pkg == context.packageName || !seen.add(pkg)) return@forEach
                    val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                    if (label.isNotEmpty()) {
                        result.put(JSONObject().apply {
                            put("label", label)
                            put("target", pkg)
                        })
                    }
                }
            } catch (_: Throwable) {
            }
            return result.toString()
        }

        @JavascriptInterface
        fun getNavigationApps(): String {
            val result = JSONArray()
            try {
                val pm = context.packageManager
                val geoIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(geoIntent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(geoIntent, 0)
                }
                val seen = HashSet<String>()
                list.forEach { info ->
                    val pkg = info.activityInfo?.packageName ?: return@forEach
                    if (!seen.add(pkg)) return@forEach
                    val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                    if (label.isNotEmpty()) {
                        result.put(JSONObject().apply {
                            put("label", label)
                            put("target", pkg)
                        })
                    }
                }
            } catch (_: Throwable) {
            }
            return result.toString()
        }

        @JavascriptInterface
        fun openNavigation() {
            runOnUiThread {
                val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                if (!tryStartIntent(geo)) {
                    Toast.makeText(context, "No navigation app installed", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun getConnectivityState(): String = buildConnectivityJson()

        @JavascriptInterface
        fun getTelemetryState(): String = sensorManager.getSnapshotJson()

        @JavascriptInterface
        fun calibrateSensors() {
            sensorManager.calibrate()
            pushJsonEvent("onNativeTelemetry", sensorManager.getSnapshotJson())
        }

        @JavascriptInterface
        fun resetTripNative() {
            sensorManager.resetTrip()
            pushJsonEvent("onNativeTelemetry", sensorManager.getSnapshotJson())
        }

        @JavascriptInterface
        fun setTripRunning(running: Boolean) {
            sensorManager.setTripRunning(running)
            pushJsonEvent("onNativeTelemetry", sensorManager.getSnapshotJson())
        }

        @JavascriptInterface
        fun getMediaSessionState(): String = ApexMediaListenerService.getSessionSnapshotJson(context)

        @JavascriptInterface
        fun hasMediaListenerPermission(): Boolean = ApexMediaListenerService.hasNotificationAccess(context)

        @JavascriptInterface
        fun openMediaListenerSettings() {
            runOnUiThread {
                if (!tryStartIntent(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) {
                    tryStartIntent(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        @JavascriptInterface
        fun sendMediaKey(action: String) {
            ApexMediaListenerService.sendCommand(context, action)
            mainHandler.postDelayed({
                pushJsonEvent("onNativeMediaSession", ApexMediaListenerService.getSessionSnapshotJson(context))
            }, 250L)
        }

        @JavascriptInterface
        fun getPairedBluetoothDevices(): String = obdManager.listPairedAdaptersJson()

        @JavascriptInterface
        fun connectObd(address: String) {
            obdManager.connect(address)
        }

        @JavascriptInterface
        fun disconnectObd() {
            obdManager.disconnect()
        }

        @JavascriptInterface
        fun getObdState(): String = obdManager.snapshotJson()

        @JavascriptInterface
        fun startApexVoiceListen() {
            runOnUiThread {
                if (!assistantManager.hasMicPermission()) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        REQ_MIC_PERMISSION
                    )
                    return@runOnUiThread
                }
                assistantManager.startSingleListen()
            }
        }

        @JavascriptInterface
        fun stopApexVoiceListen() {
            runOnUiThread { assistantManager.stopListen() }
        }

        @JavascriptInterface
        fun speakText(text: String) {
            assistantManager.speak(text)
        }

        @JavascriptInterface
        fun playNovaChime() {
            assistantManager.playWakeChime()
        }

        @JavascriptInterface
        fun setNovaWakeEnabled(enabled: Boolean) {
            setNovaWakePrefEnabled(enabled)
            runOnUiThread {
                if (enabled) {
                    if (!assistantManager.hasMicPermission()) {
                        pendingWakeStartAfterPermission = true
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            REQ_MIC_PERMISSION
                        )
                        return@runOnUiThread
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                            REQ_NOTIFICATION_PERMISSION
                        )
                    }
                    startNovaWakeServiceInternal()
                } else {
                    pendingWakeStartAfterPermission = false
                    stopNovaWakeServiceInternal()
                }
            }
        }

        @JavascriptInterface
        fun isNovaWakeEnabled(): Boolean = NovaWakeService.currentState == "listening" || NovaWakeService.currentState == "paused"

        @JavascriptInterface
        fun getNovaWakeStatus(): String = JSONObject().apply {
            put("state", NovaWakeService.currentState)
            put("message", NovaWakeService.currentMessage)
        }.toString()

        @JavascriptInterface
        fun resumeNovaWake() {
            if (NovaWakeService.currentState == "paused") {
                runCatching {
                    startService(Intent(context, NovaWakeService::class.java).apply {
                        action = NovaWakeService.ACTION_RESUME
                    })
                }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
                if (!tryStartIntent(intent)) {
                    tryStartIntent(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        @JavascriptInterface
        fun getTtsVoices(): String = assistantManager.getVoicesJson()

        @JavascriptInterface
        fun hasOfflineTtsVoice(): Boolean = assistantManager.hasOfflineVoice()

        @JavascriptInterface
        fun speakAnnouncement(
            text: String,
            voiceName: String,
            rate: Float,
            pitch: Float,
            volume: Float,
            skipIfAudioActive: Boolean
        ): Boolean = assistantManager.speakAnnouncement(
            text,
            voiceName,
            rate,
            pitch,
            volume,
            skipIfAudioActive
        )

        @JavascriptInterface
        fun stopSpeaking() {
            assistantManager.stopSpeaking()
        }

        @JavascriptInterface
        fun getMediaVolume(): Int {
            return try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    ?: return 50
                val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                ((cur * 100f) / max).toInt().coerceIn(0, 100)
            } catch (_: Throwable) {
                50
            }
        }

        @JavascriptInterface
        fun setMediaVolume(percent: Int) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
                val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val target = ((percent.coerceIn(0, 100) / 100f) * max).toInt().coerceIn(0, max)
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun setAssistantSpeechEnabled(enabled: Boolean) {
            assistantManager.setSpeechFeedbackEnabled(enabled)
        }

        @JavascriptInterface
        fun getAssistantCapabilities(): String = assistantManager.capabilitiesJson()

        @JavascriptInterface
        fun openLocationSettings() {
            runOnUiThread { tryStartIntent(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }

        @JavascriptInterface
        fun requestLocationPermission() {
            runOnUiThread { requestEssentialPermissions() }
        }

        @JavascriptInterface
        fun openBluetoothSettings() {
            runOnUiThread { tryStartIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }

        @JavascriptInterface
        fun openWifiSettings() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (!tryStartIntent(Intent(Settings.Panel.ACTION_WIFI))) {
                        tryStartIntent(Intent(Settings.ACTION_WIFI_SETTINGS))
                    }
                } else {
                    tryStartIntent(Intent(Settings.ACTION_WIFI_SETTINGS))
                }
            }
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun setBluetoothEnabled(enabled: Boolean): Boolean {
            val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runOnUiThread {
                    val intent = if (enabled) {
                        Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                    } else {
                        Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    }
                    if (!tryStartIntent(intent)) {
                        tryStartIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    }
                }
                return false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                runOnUiThread { tryStartIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                return false
            }
            return try {
                val ok = if (enabled) adapter.enable() else adapter.disable()
                runOnUiThread {
                    webView.postDelayed({
                        if (pageReady) pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
                    }, 450)
                }
                ok
            } catch (_: Throwable) {
                runOnUiThread { tryStartIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                false
            }
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun setWifiEnabled(enabled: Boolean): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runOnUiThread {
                    if (!tryStartIntent(Intent(Settings.Panel.ACTION_WIFI))) {
                        tryStartIntent(Intent(Settings.ACTION_WIFI_SETTINGS))
                    }
                }
                return false
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
            return try {
                val ok = wm.setWifiEnabled(enabled)
                runOnUiThread {
                    webView.postDelayed({
                        if (pageReady) pushJsonEvent("onNativeConnectivity", buildConnectivityJson())
                    }, 450)
                }
                ok
            } catch (_: Throwable) {
                runOnUiThread { tryStartIntent(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                false
            }
        }

        @JavascriptInterface
        fun openHotspotSettings() {
            runOnUiThread {
                val candidates = listOf(
                    Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
                    Intent("android.settings.TETHER_SETTINGS"),
                    Intent(Settings.ACTION_WIRELESS_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
                for (c in candidates) {
                    if (tryStartIntent(c)) return@runOnUiThread
                }
                Toast.makeText(context, "Hotspot settings unavailable", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun openPhoneDialer() {
            runOnUiThread {
                if (!tryStartIntent(Intent(Intent.ACTION_DIAL))) {
                    Toast.makeText(context, "Phone dialer unavailable", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun placeCall(number: String) {
            runOnUiThread {
                val cleaned = number.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                val uri = if (cleaned.isNotBlank()) Uri.parse("tel:$cleaned") else Uri.parse("tel:")
                if (!tryStartIntent(Intent(Intent.ACTION_DIAL, uri))) {
                    Toast.makeText(context, "Phone dialer unavailable", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openVoiceAssistant() {
            runOnUiThread {
                val candidates = listOf(Intent(Intent.ACTION_VOICE_COMMAND), Intent(Intent.ACTION_ASSIST))
                for (c in candidates) {
                    if (tryStartIntent(c)) return@runOnUiThread
                }
                Toast.makeText(context, "Voice assistant unavailable", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun openDisplaySettings() {
            runOnUiThread { tryStartIntent(Intent(Settings.ACTION_DISPLAY_SETTINGS)) }
        }

        @JavascriptInterface
        fun openHomeSettings() {
            runOnUiThread {
                if (!tryStartIntent(Intent(Settings.ACTION_HOME_SETTINGS))) {
                    tryStartIntent(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        @JavascriptInterface
        fun setBootLaunchEnabled(enabled: Boolean) {
            try {
                val component = ComponentName(context, BootReceiver::class.java)
                val next = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                context.packageManager.setComponentEnabledSetting(component, next, PackageManager.DONT_KILL_APP)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun isBootLaunchEnabled(): Boolean {
            return try {
                val component = ComponentName(context, BootReceiver::class.java)
                context.packageManager.getComponentEnabledSetting(component) !=
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } catch (_: Throwable) {
                true
            }
        }

        @JavascriptInterface
        fun setCrashRecoveryEnabled(enabled: Boolean) {
            try {
                context.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(CRASH_RECOVERY_ENABLED_KEY, enabled)
                    .apply()
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun isCrashRecoveryEnabled(): Boolean {
            return try {
                context.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(CRASH_RECOVERY_ENABLED_KEY, true)
            } catch (_: Throwable) {
                true
            }
        }

        @JavascriptInterface
        fun setScreenBrightness(level: Float): Boolean {
            val clamped = level.coerceIn(0.15f, 1.0f)
            var wroteSystem = false
            runOnUiThread {
                val lp = window.attributes
                lp.screenBrightness = clamped
                window.attributes = lp
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)) {
                try {
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        (clamped * 255).toInt().coerceIn(20, 255)
                    )
                    wroteSystem = true
                } catch (_: Throwable) {
                    wroteSystem = false
                }
            }
            return wroteSystem
        }

        @JavascriptInterface
        fun openWriteSettingsPermission() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    )
                    if (!tryStartIntent(intent)) openDisplaySettings()
                } else {
                    openDisplaySettings()
                }
            }
        }

        @JavascriptInterface
        fun toggleFloatingReturnButton(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        tryStartIntent(intent)
                        Toast.makeText(context, "Allow overlay permission to display pill", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    runCatching { context.startService(Intent(context, ReturnOverlayService::class.java)) }
                } else {
                    runCatching { context.stopService(Intent(context, ReturnOverlayService::class.java)) }
                }
            }
        }

        @JavascriptInterface
        fun openSystemSettings() {
            runOnUiThread { tryStartIntent(Intent(Settings.ACTION_SETTINGS)) }
        }

        private fun tryStartIntent(intent: Intent): Boolean {
            return try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    companion object {
        private const val ASSET_ENTRY_URL = "file:///android_asset/index.html"
        private const val BRIDGE_NAME = "AndroidBridge"
        private const val CARPLAY_RECEIVER_PKG = "com.shihab.diplay"
        private const val HUR_PRIMARY_PKG = "gb.xxy.hr"
        private const val HUR_TRIAL_PKG = "gb.xxy.trial"
        private const val AA_OFFICIAL_PKG = "com.google.android.projection.gearhead"
        private const val TELEMETRY_INTERVAL_MS = 1000L
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_FILE_CHOOSER = 1002
        private const val REQ_CRASH_RESTART = 1003
        private const val REQ_MIC_PERMISSION = 1004
        private const val REQ_NOTIFICATION_PERMISSION = 1005
        private const val CRASH_PREFS = "cockpit_recovery"
        private const val CLOCK_PREFS = "pricar_clock"
        private const val LAST_SLEEP_KEY = "last_sleep_ms"
        private const val CRASH_RECOVERY_ENABLED_KEY = "recovery_enabled"
        private const val NOVA_WAKE_ENABLED_KEY = "nova_wake_enabled"
        private const val CRASH_TIMESTAMPS_KEY = "crash_timestamps"
        private const val CRASH_WINDOW_MS = 60_000L
        private const val MAX_CRASHES_IN_WINDOW = 3
    }
}
