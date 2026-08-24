package com.hermes.phonefinder

import android.Manifest
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hermes.phonefinder.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var bondedDevices: List<BluetoothDevice> = emptyList()

    private val debugHandler = Handler(Looper.getMainLooper())
    private val debugRunnable = object : Runnable {
        override fun run() {
            binding.tvDebug.text = RssiService.debugInfo
            debugHandler.postDelayed(this, 1000)
        }
    }

    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            populateDeviceSpinner()
            updateBluetoothStatus()
            startFinderService()
        } else {
            Toast.makeText(this,
                "Bluetooth and Location permissions are required - the phone won't be findable without them",
                Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnStart.setOnClickListener {
            if (hasAllPermissions()) {
                startFinderService()
            } else {
                permissionLauncher.launch(requiredPermissions)
            }
        }

        binding.btnStop.setOnClickListener {
            stopFinderService()
        }

        binding.btnBatteryOpt.setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        // Populate device list and check Bluetooth status
        if (hasAllPermissions()) {
            populateDeviceSpinner()
            updateBluetoothStatus()
        }

        // Auto-start the service if permissions are already granted
        if (hasAllPermissions()) {
            startFinderService()
        }

        // Start debug info updates
        debugHandler.post(debugRunnable)
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus()
        updateBluetoothStatus()
        if (hasAllPermissions()) {
            populateDeviceSpinner()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        debugHandler.removeCallbacks(debugRunnable)
    }

    private fun populateDeviceSpinner() {
        val prefs = getSharedPreferences(RssiService.PREFS_NAME, Context.MODE_PRIVATE)
        val savedMac = prefs.getString(RssiService.KEY_PEBBLE_MAC, "auto")

        try {
            val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = bluetoothManager.adapter
            bondedDevices = adapter?.bondedDevices?.toList()?.sortedBy { it.name ?: "" } ?: emptyList()

            val deviceNames = mutableListOf("Auto-detect (search for 'Pebble')")
            val deviceMacs = mutableListOf("auto")

            for (device in bondedDevices) {
                try {
                    val name = device.name ?: "Unknown"
                    val addr = device.address
                    val type = when (device.bluetoothClass?.majorDeviceClass) {
                        BluetoothClass.Device.Major.WEARABLE -> " [Watch]"
                        BluetoothClass.Device.Major.AUDIO_VIDEO -> " [Audio]"
                        BluetoothClass.Device.Major.PHONE -> " [Phone]"
                        BluetoothClass.Device.Major.COMPUTER -> " [Computer]"
                        else -> ""
                    }
                    deviceNames.add("$name$type\n  $addr")
                    deviceMacs.add(addr)
                } catch (e: SecurityException) {}
            }

            val adapter_spinner = ArrayAdapter(this, android.R.layout.simple_spinner_item, deviceNames)
            adapter_spinner.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            binding.spinnerDevice.adapter = adapter_spinner

            // Select saved device if it exists
            val savedIndex = deviceMacs.indexOf(savedMac)
            if (savedIndex >= 0) {
                binding.spinnerDevice.setSelection(savedIndex)
            }

            // Save selection on change
            binding.spinnerDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val selectedMac = deviceMacs[position]
                    getSharedPreferences(RssiService.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(RssiService.KEY_PEBBLE_MAC, selectedMac)
                        .apply()
                    
                    if (selectedMac != "auto") {
                        Toast.makeText(this@MainActivity,
                            "Saved: ${deviceNames[position].substringBefore("\n")}",
                            Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        } catch (e: SecurityException) {
            binding.tvDebug.text = "Cannot access Bluetooth devices - grant permissions"
        }
    }

    private fun startFinderService() {
        // Check Bluetooth is enabled
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Please enable Bluetooth first", Toast.LENGTH_LONG).show()
            return
        }

        val intent = Intent(this, RssiService::class.java).apply {
            action = RssiService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        updateServiceStatus()
        Toast.makeText(this, "Phone Finder started - check your Pebble!", Toast.LENGTH_SHORT).show()
    }

    private fun stopFinderService() {
        val intent = Intent(this, RssiService::class.java).apply {
            action = RssiService.ACTION_STOP
        }
        startService(intent)
        updateServiceStatus()
    }

    private fun updateServiceStatus() {
        if (RssiService.isRunning) {
            binding.tvStatus.text = "ACTIVE - Pebble app running"
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
            binding.btnStart.isEnabled = false
            binding.btnStop.isEnabled = true
        } else {
            binding.tvStatus.text = "Stopped"
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, android.R.color.darker_gray))
            binding.btnStart.isEnabled = true
            binding.btnStop.isEnabled = false
        }
    }

    private fun updateBluetoothStatus() {
        // On Android 12+, accessing Bluetooth APIs requires BLUETOOTH_CONNECT
        // permission. Check before accessing to avoid SecurityException crash.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            binding.tvBluetooth.text = "Bluetooth: Grant permissions to check"
            return
        }
        try {
            val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = bluetoothManager.adapter
            if (adapter == null) {
                binding.tvBluetooth.text = "Bluetooth not supported"
            } else if (adapter.isEnabled) {
                val bondedCount = adapter.bondedDevices?.size ?: 0
                val hasPebble = adapter.bondedDevices?.any {
                    it.name?.contains("Pebble", ignoreCase = true) == true
                }
                binding.tvBluetooth.text = if (hasPebble == true) {
                    "Bluetooth: ON - Pebble paired ($bondedCount devices)"
                } else {
                    "Bluetooth: ON - $bondedCount devices paired"
                }
            } else {
                binding.tvBluetooth.text = "Bluetooth: OFF"
            }
        } catch (e: SecurityException) {
            binding.tvBluetooth.text = "Bluetooth: Permission needed"
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
