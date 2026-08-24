package com.hermes.phonefinder

import android.app.*
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.*
import android.media.RingtoneManager
import android.net.Uri
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import com.getpebble.android.kit.PebbleKit
import com.getpebble.android.kit.util.PebbleDictionary
import java.util.UUID

class RssiService : Service() {

    companion object {
        private const val TAG = "PhoneFinder"
        private const val CHANNEL_ID = "phone_finder_service"
        private const val NOTIFICATION_ID = 1
        private const val PEBBLE_APP_UUID = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"

        const val PREFS_NAME = "phone_finder"
        const val KEY_PEBBLE_MAC = "pebble_mac"

        private const val KEY_RSSI = 0
        private const val KEY_STRENGTH = 1
        private const val KEY_STATUS = 2
        private const val KEY_DIRECTION = 3

        private const val STATUS_DISCONNECTED = 0
        private const val STATUS_SEARCHING = 1
        private const val STATUS_FOUND = 2

        private const val SEND_INTERVAL = 1000L
        private const val RSSI_MIN = -100
        private const val RSSI_MAX = -40

        // Test mode: send fake data for first N seconds to verify communication
        private const val TEST_MODE_DURATION_MS = 30000L

        const val ACTION_FIND_PHONE = "com.hermes.phonefinder.FIND_PHONE"
        const val ACTION_START = "com.hermes.phonefinder.START"
        const val ACTION_STOP = "com.hermes.phonefinder.STOP"

        var isRunning = false
            private set

        // Debug info accessible from MainActivity
        var debugInfo: String = "Service not started"
            private set
    }

    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null

    private var pebbleAddress: String? = null
    private var pebbleName: String = "?"
    private var lastRssi: Int = RSSI_MIN
    private var prevRssi: Int = RSSI_MIN
    private var lastSeenTime: Long = 0
    private var scanCount: Int = 0
    private var gattState: String = "Not started"

    private var sendHandler: Handler? = null
    private var sendRunnable: Runnable? = null

    private var pebbleDataReceiver: PebbleKit.PebbleDataReceiver? = null
    private var ringtone: android.media.Ringtone? = null

    private var bluetoothGatt: BluetoothGatt? = null
    private var gattRssiTimer: Runnable? = null
    private var gattRetryCount: Int = 0

    private var serviceStartTime: Long = 0
    private var pebbleKitConnected: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
        bleScanner = bluetoothAdapter?.bluetoothLeScanner

        serviceStartTime = System.currentTimeMillis()

        // Log all bonded devices so we can see if Pebble is there
        logAllBondedDevices()

        // Try to find Pebble address
        findPebbleAddress()

        // Register Pebble data receiver (for "find phone" button)
        registerPebbleReceiver()

        sendHandler = Handler(Looper.getMainLooper())

        updateDebugInfo()
    }

    private fun getManualMac(): String? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mac = prefs.getString(KEY_PEBBLE_MAC, null)
        return if (mac != null && mac.isNotEmpty() && mac != "auto") mac else null
    }

    private fun logAllBondedDevices() {
        try {
            val devices = bluetoothAdapter?.bondedDevices ?: return
            Log.i(TAG, "=== BONDED DEVICES (${devices.size}) ===")
            for (device in devices) {
                try {
                    val name = device.name ?: "(null)"
                    val addr = device.address
                    val type = when (device.bluetoothClass?.majorDeviceClass) {
                        BluetoothClass.Device.Major.COMPUTER -> "COMPUTER"
                        BluetoothClass.Device.Major.PHONE -> "PHONE"
                        BluetoothClass.Device.Major.AUDIO_VIDEO -> "AUDIO_VIDEO"
                        BluetoothClass.Device.Major.WEARABLE -> "WEARABLE"
                        else -> "OTHER(${device.bluetoothClass?.majorDeviceClass})"
                    }
                    Log.i(TAG, "  Bonded: $name [$addr] type=$type")
                } catch (e: SecurityException) {
                    Log.w(TAG, "  SecurityException reading bonded device: ${e.message}")
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Cannot access bonded devices: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopScanning()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                isRunning = false
                debugInfo = "Service stopped"
                return START_NOT_STICKY
            }
            ACTION_FIND_PHONE -> {
                playRingtone()
            }
        }

        if (!isRunning) {
            isRunning = true
            startForeground(NOTIFICATION_ID, createNotification("Starting..."))
            startScanning()
            startSendingLoop()

            // Start the Pebble app on the watch
            try {
                val uuid = UUID.fromString(PEBBLE_APP_UUID)
                PebbleKit.startAppOnPebble(this, uuid)
                Log.i(TAG, ">>> Started Pebble app on watch")
            } catch (e: Exception) {
                Log.e(TAG, ">>> Failed to start Pebble app: ${e.message}")
            }

            // Check if Pebble is connected
            try {
                pebbleKitConnected = PebbleKit.isWatchConnected(this)
                Log.i(TAG, ">>> PebbleKit.isWatchConnected = $pebbleKitConnected")
                if (pebbleKitConnected) {
                    val watchInfo = PebbleKit.getWatchFWVersion(this)
                    Log.i(TAG, ">>> Watch firmware: ${watchInfo?.tag}")
                }
            } catch (e: Exception) {
                Log.e(TAG, ">>> PebbleKit check failed: ${e.message}")
            }
        }

        return START_STICKY
    }

    private fun findPebbleAddress() {
        // 1. Check manual MAC from SharedPreferences first
        val manualMac = getManualMac()
        if (manualMac != null) {
            pebbleAddress = manualMac
            pebbleName = "Manual"
            Log.i(TAG, ">>> Using manual Pebble MAC: $pebbleAddress")
            return
        }

        // 2. Search bonded devices for "Pebble" in name
        try {
            bluetoothAdapter?.bondedDevices?.forEach { device ->
                try {
                    val name = device.name ?: ""
                    Log.d(TAG, "Checking bonded device: $name (${device.address})")
                    if (name.contains("Pebble", ignoreCase = true)) {
                        pebbleAddress = device.address
                        pebbleName = name
                        Log.i(TAG, ">>> Found Pebble in bonded devices: $name ($pebbleAddress)")
                        return
                    }
                } catch (e: SecurityException) {
                    Log.w(TAG, "SecurityException reading bonded device: ${e.message}")
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Cannot access bonded devices: ${e.message}")
        }

        // 3. Check connected devices across all profiles
        val profiles = intArrayOf(
            BluetoothProfile.GATT,
            BluetoothProfile.GATT_SERVER,
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP
        )
        for (profile in profiles) {
            try {
                bluetoothManager?.getConnectedDevices(profile)?.forEach { device ->
                    try {
                        val name = device.name ?: ""
                        if (name.contains("Pebble", ignoreCase = true)) {
                            pebbleAddress = device.address
                            pebbleName = name
                            Log.i(TAG, ">>> Found Pebble via profile $profile: $name ($pebbleAddress)")
                            return
                        }
                    } catch (e: SecurityException) {}
                }
            } catch (e: SecurityException) {}
        }

        Log.w(TAG, ">>> Pebble NOT found in bonded or connected devices")
        Log.w(TAG, ">>> Select your Pebble manually in the app (Settings -> Bluetooth -> paired devices)")
    }

    // ---- BLE Scanning ----

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = try { device?.name ?: "" } catch (e: SecurityException) { "" }
            val addr = device?.address ?: ""
            val rssi = result.rssi

            scanCount++

            // Log ALL scan results every 10 results for debugging
            if (scanCount % 10 == 0 || scanCount <= 5) {
                Log.i(TAG, ">>> BLE scan #$scanCount: $name [$addr] RSSI: $rssi")
            }

            val isPebble = pebbleAddress?.let { it.equals(addr, ignoreCase = true) } == true ||
                           name.contains("Pebble", ignoreCase = true)

            if (isPebble) {
                prevRssi = lastRssi
                lastRssi = rssi
                lastSeenTime = System.currentTimeMillis()

                if (pebbleAddress == null) {
                    pebbleAddress = addr
                    pebbleName = name
                    Log.i(TAG, ">>> Found Pebble via BLE scan: $name ($addr) RSSI: $rssi")
                    // Now start GATT reader for continuous RSSI
                    startGattRssiReader()
                }
                updateDebugInfo()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, ">>> BLE scan failed: error $errorCode")
            gattState = "BLE scan failed: $errorCode"
            when (errorCode) {
                1 -> Log.e(TAG, "  ALREADY_STARTED")
                2 -> Log.e(TAG, "  APP_REGISTRATION_FAILED")
                3 -> Log.e(TAG, "  INTERNAL_ERROR")
                4 -> Log.e(TAG, "  FEATURE_UNSUPPORTED")
                5 -> Log.e(TAG, "  OUT_OF_HARDWARE_RESOURCES")
            }
            updateDebugInfo()
        }
    }

    private fun startScanning() {
        // Try BLE scan (no filters - scan everything)
        if (bleScanner != null) {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setReportDelay(0)
                .build()

            try {
                bleScanner?.startScan(emptyList<ScanFilter>(), settings, scanCallback)
                Log.i(TAG, ">>> BLE scan started")
            } catch (e: SecurityException) {
                Log.e(TAG, ">>> BLE scan permission denied: ${e.message}")
                gattState = "BLE scan permission denied"
            } catch (e: Exception) {
                Log.e(TAG, ">>> BLE scan failed: ${e.message}")
                gattState = "BLE scan failed: ${e.message}"
            }
        } else {
            Log.w(TAG, ">>> BluetoothLeScanner not available")
            gattState = "No BLE scanner"
        }

        // Try GATT connection for RSSI reading (more reliable for connected devices)
        startGattRssiReader()
    }

    // ---- GATT RSSI Reader ----

    private val gattCallback = object : android.bluetooth.BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                gattState = "GATT connected, discovering services"
                Log.i(TAG, ">>> GATT connected to ${gatt.device?.address}, discovering services")
                gatt.discoverServices()
            } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                gattState = "GATT disconnected (status=$status), retry in 3s"
                Log.w(TAG, ">>> GATT disconnected (status=$status), retry in 3s")
                try { gatt.close() } catch (e: Exception) {}
                bluetoothGatt = null
                gattRetryCount++
                // Retry after 3 seconds
                sendHandler?.postDelayed({ startGattRssiReader() }, 3000)
            }
            updateDebugInfo()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            Log.i(TAG, ">>> Services discovered (status=$status), starting RSSI reads")
            gattState = "GATT ready, reading RSSI"
            gattRetryCount = 0
            gattRssiLoop(gatt)
            updateDebugInfo()
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                prevRssi = lastRssi
                lastRssi = rssi
                lastSeenTime = System.currentTimeMillis()
                gattState = "GATT active, RSSI=$rssi"
                Log.i(TAG, ">>> GATT RSSI: $rssi dBm (strength=${rssiToStrength(rssi)})")
            } else {
                Log.w(TAG, ">>> GATT readRemoteRssi failed: status=$status")
                gattState = "RSSI read failed: $status"
            }
            updateDebugInfo()
        }
    }

    private fun startGattRssiReader() {
        val addr = pebbleAddress
        if (addr == null) {
            Log.w(TAG, ">>> Cannot start GATT reader - no Pebble address (select device in app)")
            gattState = "No Pebble MAC - select in app"
            updateDebugInfo()
            return
        }

        // Close any existing GATT connection
        bluetoothGatt?.let {
            try { it.disconnect() } catch (e: Exception) {}
            try { it.close() } catch (e: Exception) {}
        }
        bluetoothGatt = null

        // Cancel any pending GATT retry timeout
        sendHandler?.removeCallbacks(gattTimeoutRunnable)

        try {
            val device = bluetoothAdapter?.getRemoteDevice(addr)
            if (device == null) {
                Log.e(TAG, ">>> Cannot get remote device for $addr")
                gattState = "Cannot get device for $addr"
                updateDebugInfo()
                return
            }

            // Use autoConnect=false for direct connection (faster, with timeout)
            bluetoothGatt = device.connectGatt(
                this,
                false,  // direct connect — don't wait forever
                gattCallback,
                BluetoothDevice.TRANSPORT_LE  // force LE transport for Pebble
            )

            gattRetryCount++
            gattState = "GATT connecting (attempt $gattRetryCount)..."
            Log.i(TAG, ">>> Attempting direct GATT connection to $addr (autoConnect=false, TRANSPORT_LE)")

            // 10-second timeout — if GATT doesn't connect, give up and rely on BLE scan
            sendHandler?.postDelayed(gattTimeoutRunnable, 10000)
        } catch (e: SecurityException) {
            Log.e(TAG, ">>> GATT connect permission denied: ${e.message}")
            gattState = "GATT permission denied"
        } catch (e: Exception) {
            Log.e(TAG, ">>> GATT connect failed: ${e.message}")
            gattState = "GATT connect failed: ${e.message}"
        }
        updateDebugInfo()
    }

    private val gattTimeoutRunnable = Runnable {
        if (bluetoothGatt != null && gattState.startsWith("GATT connecting")) {
            Log.w(TAG, ">>> GATT connection timed out after 10s, will retry via BLE scan")
            gattState = "GATT timeout, using BLE scan"
            try { bluetoothGatt?.disconnect() } catch (e: Exception) {}
            try { bluetoothGatt?.close() } catch (e: Exception) {}
            bluetoothGatt = null
            updateDebugInfo()
        }
    }
    private fun gattRssiLoop(gatt: BluetoothGatt) {
        gattRssiTimer = object : Runnable {
            override fun run() {
                try {
                    gatt.readRemoteRssi()
                } catch (e: SecurityException) {
                    Log.w(TAG, ">>> GATT readRssi permission denied: ${e.message}")
                    gattState = "RSSI read permission denied"
                } catch (e: Exception) {
                    Log.w(TAG, ">>> GATT readRssi exception: ${e.message}")
                    gattState = "RSSI read exception"
                }
                sendHandler?.postDelayed(this, 1000)
            }
        }
        sendHandler?.post(gattRssiTimer!!)
    }

    private fun stopScanning() {
        try {
            bleScanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "Stop scan permission denied: ${e.message}")
        }

        gattRssiTimer?.let { sendHandler?.removeCallbacks(it) }
        bluetoothGatt?.let {
            try { it.disconnect() } catch (e: Exception) {}
            try { it.close() } catch (e: Exception) {}
        }
        bluetoothGatt = null
    }

    // ---- Sending data to Pebble ----

    private fun startSendingLoop() {
        // Send immediately, then every second
        sendRunnable = object : Runnable {
            override fun run() {
                sendDataToPebble()
                sendHandler?.postDelayed(this, SEND_INTERVAL)
            }
        }
        sendHandler?.post(sendRunnable!!)
    }

    private fun sendDataToPebble() {
        val now = System.currentTimeMillis()
        val elapsed = now - serviceStartTime
        val isTestMode = elapsed < TEST_MODE_DURATION_MS

        val dict = PebbleDictionary()

        if (isTestMode) {
            // TEST MODE: Send incrementing strength to verify communication works
            val testStrength = ((elapsed / 200) % 100).toInt()  // 0-99 cycling
            val testRssi = RSSI_MIN + (testStrength * 60 / 100)

            dict.addInt16(KEY_RSSI, testRssi.toShort())
            dict.addInt16(KEY_STRENGTH, testStrength.toShort())
            dict.addInt16(KEY_STATUS, STATUS_FOUND.toShort())
            dict.addInt16(KEY_DIRECTION, 1.toShort())

            val secondsLeft = ((TEST_MODE_DURATION_MS - elapsed) / 1000).toInt()
            updateNotification("TEST: $testStrength/100 (${secondsLeft}s left)")

            if (elapsed < 2000) {
                Log.i(TAG, ">>> TEST MODE: sending strength=$testStrength to watch")
            }
        } else {
            val timeSinceLastSeen = now - lastSeenTime

            if (timeSinceLastSeen > 5000 || lastRssi <= RSSI_MIN) {
                // No RSSI data available
                dict.addInt16(KEY_RSSI, RSSI_MIN.toShort())
                dict.addInt16(KEY_STRENGTH, 0.toShort())
                dict.addInt16(KEY_STATUS, STATUS_SEARCHING.toShort())
                dict.addInt16(KEY_DIRECTION, 0.toShort())

                updateNotification("Searching... (no RSSI)")
            } else {
                val strength = rssiToStrength(lastRssi)
                val direction = when {
                    lastRssi > prevRssi + 2 -> 1
                    lastRssi < prevRssi - 2 -> -1
                    else -> 0
                }

                dict.addInt16(KEY_RSSI, lastRssi.toShort())
                dict.addInt16(KEY_STRENGTH, strength.toShort())
                dict.addInt16(KEY_STATUS, STATUS_FOUND.toShort())
                dict.addInt16(KEY_DIRECTION, direction.toShort())

                val statusText = when {
                    strength >= 80 -> "BURNING HOT"
                    strength >= 60 -> "HOT"
                    strength >= 40 -> "WARM"
                    strength >= 20 -> "COLD"
                    else -> "FREEZING"
                }
                updateNotification("$statusText (${lastRssi}dBm, $strength/100)")
            }
        }

        try {
            val uuid = UUID.fromString(PEBBLE_APP_UUID)
            PebbleKit.sendDataToPebble(this, uuid, dict)
        } catch (e: Exception) {
            Log.e(TAG, ">>> Failed to send to Pebble: ${e.message}")
        }

        updateDebugInfo()
    }

    private fun rssiToStrength(rssi: Int): Int {
        if (rssi <= RSSI_MIN) return 0
        if (rssi >= RSSI_MAX) return 100
        return ((rssi - RSSI_MIN) * 100) / (RSSI_MAX - RSSI_MIN)
    }

    // ---- Debug info ----

    private fun updateDebugInfo() {
        val now = System.currentTimeMillis()
        val elapsed = now - serviceStartTime
        val timeSinceSeen = if (lastSeenTime > 0) (now - lastSeenTime) / 1000 else -1
        val testModeActive = elapsed < TEST_MODE_DURATION_MS
        val secondsLeft = if (testModeActive) ((TEST_MODE_DURATION_MS - elapsed) / 1000).toInt() else 0

        debugInfo = buildString {
            append("PebbleKit: ${if (pebbleKitConnected) "CONNECTED" else "NOT connected"}\n")
            append("Device: $pebbleName\n")
            append("MAC: ${pebbleAddress ?: "(not found)"}\n")
            append("GATT: $gattState\n")
            append("RSSI: ${if (lastRssi > RSSI_MIN) "$lastRssi dBm" else "no data"}\n")
            append("Strength: ${rssiToStrength(lastRssi)}/100\n")
            append("Last seen: ${if (timeSinceSeen >= 0) "${timeSinceSeen}s ago" else "never"}\n")
            append("BLE scans: $scanCount\n")
            append("GATT retries: $gattRetryCount\n")
            if (testModeActive) {
                append("TEST MODE: ${secondsLeft}s left")
            } else {
                append("Running: ${elapsed / 1000}s")
            }
        }
    }

    // ---- Pebble receiver (find phone button) ----

    private fun registerPebbleReceiver() {
        try {
            val uuid = UUID.fromString(PEBBLE_APP_UUID)
            pebbleDataReceiver = object : PebbleKit.PebbleDataReceiver(uuid) {
                override fun receiveData(context: Context?,
                                         transactionId: Int,
                                         data: PebbleDictionary?) {
                    PebbleKit.sendAckToPebble(context, transactionId)
                    Log.i(TAG, ">>> Received button press from Pebble - ringing phone!")
                    playRingtone()
                }
            }
            PebbleKit.registerReceivedDataHandler(this, pebbleDataReceiver)
            Log.i(TAG, ">>> Pebble data receiver registered")
        } catch (e: Exception) {
            Log.e(TAG, ">>> Failed to register Pebble receiver: ${e.message}")
        }
    }

    // ---- Ringtone ----

    private fun playRingtone() {
        try {
            val alarmUri: Uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

            ringtone = RingtoneManager.getRingtone(this, alarmUri)
            ringtone?.audioAttributes = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone?.play()

            sendHandler?.postDelayed({ ringtone?.stop() }, 15000)

            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val pattern = longArrayOf(0, 500, 200, 500, 200, 500)
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to play ringtone: ${e.message}")
        }
    }

    // ---- Notifications ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Phone Finder Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Continuously sends signal strength to Pebble watch"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        val stopIntent = Intent(this, RssiService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Phone Finder")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, createNotification(text))
    }

    // ---- Lifecycle ----

    override fun onDestroy() {
        super.onDestroy()
        stopScanning()
        sendHandler?.removeCallbacks(sendRunnable!!)
        gattRssiTimer?.let { sendHandler?.removeCallbacks(it) }
        bluetoothGatt?.let {
            try { it.disconnect() } catch (e: Exception) {}
            try { it.close() } catch (e: Exception) {}
        }
        ringtone?.stop()

        try {
            pebbleDataReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {}

        try {
            val uuid = UUID.fromString(PEBBLE_APP_UUID)
            PebbleKit.closeAppOnPebble(this, uuid)
        } catch (e: Exception) {}

        isRunning = false
        debugInfo = "Service destroyed"
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
