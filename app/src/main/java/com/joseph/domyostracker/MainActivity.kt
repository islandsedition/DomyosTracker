package com.joseph.domyostracker

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelUuid
import android.provider.MediaStore
import android.view.Gravity
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Velocity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.util.*
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private val FTMS_SERVICE_UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
    private val TREADMILL_DATA_UUID = UUID.fromString("00002acd-0000-1000-8000-00805f9b34fb")
    private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val PREFS_NAME = "domyos_tracker_prefs"
    private val KEY_LAST_DEVICE_ADDR = "last_device_address"
    private val KEY_LAST_DEVICE_NAME = "last_device_name"
    private val KEY_PRIOR_MAJOR_OWNED = "prior_major_version_owned"

    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var connectBtn: Button
    private lateinit var saveBtn: Button
    private lateinit var shareCsvBtn: Button
    private lateinit var backupGuideBtn: Button
    private lateinit var versionInfoBtn: Button

    private var bluetoothGatt: BluetoothGatt? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var isScanning = false
    private val discoveredDevices = LinkedHashMap<String, BluetoothDevice>()
    private var scanDialog: AlertDialog? = null
    private var scanAdapter: ArrayAdapter<String>? = null
    private val scanLabels = mutableListOf<String>()
    private val scanAddresses = mutableListOf<String>()

    private var healthConnectClient: HealthConnectClient? = null

    private var sessionStartTime: Instant? = null
    private var currentSpeedKmh = 0.0
    private var currentInclinePercent = 0.0
    private var totalDistanceMeters = 0.0
    private var totalCaloriesKcal = 0.0
    private var elapsedSeconds = 0
    private val speedSamples = mutableListOf<SpeedRecord.Sample>()

    private val healthPermissions = setOf(
        HealthPermission.getWritePermission(ExerciseSessionRecord::class),
        HealthPermission.getWritePermission(DistanceRecord::class),
        HealthPermission.getWritePermission(SpeedRecord::class),
        HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class)
    )

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        if (granted.containsAll(healthPermissions)) {
            Toast.makeText(this, "Health Connect Linked!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Some Health Connect permissions were not granted.", Toast.LENGTH_LONG).show()
        }
    }

    private val createBackupDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { targetUri: Uri? ->
        if (targetUri == null) return@registerForActivityResult
        val sourceUri = findWorkoutCsvUri()
        if (sourceUri == null) {
            Toast.makeText(this, "No Domyos_Workouts.csv found yet to back up.", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        try {
            val bytes = contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
            if (bytes != null) {
                contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                    out.write(bytes)
                }
                Toast.makeText(this, "Backup saved to selected location.", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(3, strokeColor)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#EEF6F4"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(44, 48, 44, 48)
        }

        val heroBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#0D9488"), 36f)
            setPadding(32, 32, 32, 32)
        }

        val titleText = TextView(this).apply {
            text = "STRIDE // FTMS"
            textSize = 24f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val savedName = getSavedDeviceName()
        statusText = TextView(this).apply {
            text = if (savedName != null) "Ready · $savedName" else "Ready · Zero Cloud · Local CSV"
            textSize = 13f
            setTextColor(Color.parseColor("#CCFBF1"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#115E59"), 40f)
            setPadding(28, 12, 28, 12)
        }

        val bannerSpacer = android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, (10 * resources.displayMetrics.density).roundToInt())
        }
        heroBanner.addView(titleText)
        heroBanner.addView(bannerSpacer)
        heroBanner.addView(statusText)

        val statsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg(Color.WHITE, 36f, Color.parseColor("#99F6E4"))
            setPadding(36, 34, 36, 34)
        }

        statsText = TextView(this).apply {
            text = formatStats()
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#0F172A"))
            gravity = Gravity.START
            setLineSpacing(12f, 1.2f)
        }
        statsCard.addView(statsText)

        connectBtn = Button(this).apply {
            text = if (getSavedDeviceAddress() != null) {
                "Connect / Pick Treadmill"
            } else {
                "Scan & Connect Treadmill"
            }
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#0F766E"), 32f)
            setPadding(32, 28, 32, 28)
            setOnClickListener { checkPermissionsAndStartScan() }
        }

        saveBtn = Button(this).apply {
            text = "Finish & Save Session"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0F766E"))
            background = roundedBg(Color.parseColor("#CCFBF1"), 32f, Color.parseColor("#2DD4BF"))
            setPadding(28, 24, 28, 24)
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { finishAndSaveWorkout() }
        }

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        shareCsvBtn = Button(this).apply {
            text = "CSV"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0F766E"))
            background = roundedBg(Color.WHITE, 28f, Color.parseColor("#5EEAD4"))
            setPadding(24, 18, 24, 18)
            setOnClickListener { shareWorkoutCsv() }
        }

        backupGuideBtn = Button(this).apply {
            text = "Backup"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0F766E"))
            background = roundedBg(Color.WHITE, 28f, Color.parseColor("#5EEAD4"))
            setPadding(24, 18, 24, 18)
            setOnClickListener { showBackupGuideDialog() }
        }

        versionInfoBtn = Button(this).apply {
            text = "v1.0"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#475569"))
            background = roundedBg(Color.WHITE, 28f, Color.parseColor("#CBD5E1"))
            setPadding(24, 18, 24, 18)
            setOnClickListener { showVersionUpgradeDialog() }
        }

        val spacerSmall = { widthDp: Int, heightDp: Int ->
            android.view.View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (widthDp * resources.displayMetrics.density).roundToInt(),
                    (heightDp * resources.displayMetrics.density).roundToInt()
                )
            }
        }

        secondaryRow.addView(shareCsvBtn)
        secondaryRow.addView(spacerSmall(10, 1))
        secondaryRow.addView(backupGuideBtn)
        secondaryRow.addView(spacerSmall(10, 1))
        secondaryRow.addView(versionInfoBtn)

        root.addView(heroBanner)
        root.addView(spacerSmall(1, 18))
        root.addView(statsCard)
        root.addView(spacerSmall(1, 18))
        root.addView(connectBtn)
        root.addView(spacerSmall(1, 12))
        root.addView(saveBtn)
        root.addView(spacerSmall(1, 14))
        root.addView(secondaryRow)

        scrollView.addView(root)
        setContentView(scrollView)

        initHealthConnect()
    }

    private fun setSaveEnabledState(enabled: Boolean) {
        saveBtn.isEnabled = enabled
        saveBtn.alpha = if (enabled) 1.0f else 0.55f
    }

    override fun onDestroy() {
        stopBleScan()
        setKeepScreenOn(false)
        super.onDestroy()
    }

    private fun showVersionUpgradeDialog() {
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        val priorOwned = getPrefs().getBoolean(KEY_PRIOR_MAJOR_OWNED, true)
        val tierStatus = if (priorOwned) {
            "Eligible for ~30% prior-version major upgrade discount"
        } else {
            "Standard new-release pricing"
        }

        val message = """
            Installed Build: v$versionName (Zero-Cloud / Local-First)
            Licensing Model: One-time purchase per major release (no subscription). Future major versions can offer a ~30% discounted upgrade path for prior major-version buyers.
            Local Test Flag: $tierStatus
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Version & Major Upgrade Policy")
            .setMessage(message)
            .setPositiveButton("Toggle Test Upgrade Flag") { _, _ ->
                getPrefs().edit().putBoolean(KEY_PRIOR_MAJOR_OWNED, !priorOwned).apply()
                Toast.makeText(
                    this,
                    if (!priorOwned) "Test flag set: 30% upgrade eligible" else "Test flag set: standard pricing",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showBackupGuideDialog() {
        val guideText = """
            This app uses zero cloud servers and no subscriptions. Your CSV stays yours:

            1. Save a Copy Anywhere: Tap "Save Backup Copy Now" to write a snapshot to any local folder or cloud storage provider picker on your device.
            2. Personal Cloud / Own Server: Use your own Google Drive, Nextcloud, OneDrive, or Syncthing / NAS folder sync app to mirror your backup folder automatically.
            3. Quick Share: Use "CSV" to send the master CSV to email, chat, or a computer.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Own-Device & Own-Cloud Backup Guide")
            .setMessage(guideText)
            .setPositiveButton("Save Backup Copy Now") { _, _ ->
                if (findWorkoutCsvUri() == null) {
                    Toast.makeText(this, "Complete a workout first to create Domyos_Workouts.csv.", Toast.LENGTH_SHORT).show()
                } else {
                    val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                    createBackupDocumentLauncher.launch("Domyos_Workouts_Backup_$stamp.csv")
                }
            }
            .setNeutralButton("Share CSV") { _, _ -> shareWorkoutCsv() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun initHealthConnect() {
        val status = HealthConnectClient.getSdkStatus(this)
        if (status == HealthConnectClient.SDK_AVAILABLE) {
            healthConnectClient = HealthConnectClient.getOrCreate(this)
            lifecycleScope.launch {
                val granted = healthConnectClient?.permissionController?.getGrantedPermissions() ?: emptySet()
                if (!granted.containsAll(healthPermissions)) {
                    requestHealthPermissions.launch(healthPermissions)
                }
            }
        } else {
            statusText.text = "Health Connect unavailable · CSV active"
        }
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        runOnUiThread {
            if (keepOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun getPrefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getSavedDeviceAddress(): String? = getPrefs().getString(KEY_LAST_DEVICE_ADDR, null)

    private fun getSavedDeviceName(): String? = getPrefs().getString(KEY_LAST_DEVICE_NAME, null)

    private fun saveLastDevice(device: BluetoothDevice) {
        @SuppressLint("MissingPermission")
        val name = device.name?.takeIf { it.isNotBlank() } ?: "FTMS Treadmill"
        getPrefs().edit()
            .putString(KEY_LAST_DEVICE_ADDR, device.address)
            .putString(KEY_LAST_DEVICE_NAME, name)
            .apply()
    }

    private fun checkPermissionsAndStartScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (perms.any { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, perms, 101)
            return
        }

        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            statusText.text = "Turn on Bluetooth to connect"
            Toast.makeText(this, "Bluetooth is off", Toast.LENGTH_SHORT).show()
            return
        }

        startBleScan(adapter)
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan(adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            statusText.text = "BLE scanner unavailable"
            return
        }

        stopBleScan()
        bleScanner = scanner
        discoveredDevices.clear()
        scanLabels.clear()
        scanAddresses.clear()
        isScanning = true

        val savedAddr = getSavedDeviceAddress()
        statusText.text = "Scanning nearby FTMS treadmills..."

        val listView = ListView(this).apply {
            scanAdapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_1,
                scanLabels
            )
            this.adapter = scanAdapter
            setOnItemClickListener { _, _, position, _ ->
                if (position in scanAddresses.indices) {
                    val addr = scanAddresses[position]
                    val target = discoveredDevices[addr]
                    scanDialog?.dismiss()
                    stopBleScan()
                    if (target != null) {
                        connectToDevice(target)
                    }
                }
            }
        }

        scanDialog = AlertDialog.Builder(this)
            .setTitle("Select FTMS Treadmill")
            .setView(listView)
            .setNegativeButton("Cancel") { _, _ ->
                stopBleScan()
                statusText.text = "Scan cancelled"
            }
            .setOnDismissListener {
                if (isScanning) stopBleScan()
            }
            .create()
        scanDialog?.show()

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(FTMS_SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (isScanning) {
            try {
                bleScanner?.stopScan(scanCallback)
            } catch (_: Exception) {
            }
            isScanning = false
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val addr = device.address ?: return
            val name = device.name?.takeIf { it.isNotBlank() } ?: "FTMS Treadmill"
            val savedAddr = getSavedDeviceAddress()

            runOnUiThread {
                if (!discoveredDevices.containsKey(addr)) {
                    discoveredDevices[addr] = device
                    val tag = if (addr == savedAddr) " [Saved]" else ""
                    scanAddresses.add(addr)
                    scanLabels.add("$name ($addr)$tag")
                    scanAdapter?.notifyDataSetChanged()
                }
            }

            if (savedAddr != null && addr == savedAddr) {
                runOnUiThread { scanDialog?.dismiss() }
                stopBleScan()
                connectToDevice(device)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        val name = device.name?.takeIf { it.isNotBlank() } ?: "FTMS Treadmill"
        saveLastDevice(device)
        currentSpeedKmh = 0.0
        currentInclinePercent = 0.0
        totalDistanceMeters = 0.0
        totalCaloriesKcal = 0.0
        elapsedSeconds = 0
        speedSamples.clear()
        runOnUiThread {
            statsText.text = formatStats()
            statusText.text = "Connecting · $name"
            connectBtn.isEnabled = false
        }
        bluetoothGatt = device.connectGatt(this, false, gattCallback)
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                sessionStartTime = Instant.now()
                speedSamples.clear()
                setKeepScreenOn(true)
                runOnUiThread {
                    statusText.text = "Live · Screen awake"
                    connectBtn.isEnabled = false
                    setSaveEnabledState(true)
                }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                setKeepScreenOn(false)
                runOnUiThread {
                    statusText.text = "Disconnected"
                    connectBtn.isEnabled = true
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(FTMS_SERVICE_UUID) ?: return
            val characteristic = service.getCharacteristic(TREADMILL_DATA_UUID) ?: return
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(CCCD_UUID)
            descriptor?.let {
                it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(it)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == TREADMILL_DATA_UUID) {
                parseFtmsPacket(characteristic.value)
            }
        }
    }

    private fun parseFtmsPacket(data: ByteArray) {
        if (data.size < 4) return
        val flags = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        var offset = 2

        if ((flags and 0x01) == 0 && data.size >= offset + 2) {
            val rawSpeed = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            currentSpeedKmh = rawSpeed * 0.01
            offset += 2
            if (currentSpeedKmh > 0.0) {
                speedSamples.add(SpeedRecord.Sample(Instant.now(), Velocity.kilometersPerHour(currentSpeedKmh)))
            }
        }
        if ((flags and 0x02) != 0 && data.size >= offset + 2) offset += 2

        if ((flags and 0x04) != 0 && data.size >= offset + 3) {
            val dist = (data[offset].toInt() and 0xFF) or
                    ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    ((data[offset + 2].toInt() and 0xFF) shl 16)
            totalDistanceMeters = dist.toDouble()
            offset += 3
        }

        if ((flags and 0x08) != 0 && data.size >= offset + 4) {
            val rawIncline = ((data[offset + 1].toInt() shl 8) or (data[offset].toInt() and 0xFF)).toShort()
            currentInclinePercent = rawIncline * 0.1
            offset += 4
        }

        if ((flags and 0x10) != 0 && data.size >= offset + 4) offset += 4
        if ((flags and 0x20) != 0 && data.size >= offset + 1) offset += 1
        if ((flags and 0x40) != 0 && data.size >= offset + 1) offset += 1

        if ((flags and 0x80) != 0 && data.size >= offset + 2) {
            val kcal = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            totalCaloriesKcal = kcal.toDouble()
            offset += 5
        }

        if ((flags and 0x100) != 0 && data.size >= offset + 1) offset += 1
        if ((flags and 0x200) != 0 && data.size >= offset + 1) offset += 1

        if ((flags and 0x400) != 0 && data.size >= offset + 2) {
            elapsedSeconds = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        }

        runOnUiThread {
            statsText.text = formatStats()
        }
    }

    private fun formatStats(): String {
        val displayMeters = ((totalDistanceMeters / 10.0).roundToInt() * 10)
        val displayKm = displayMeters / 1000.0
        val mins = elapsedSeconds / 60
        val secs = elapsedSeconds % 60
        val paceText = if (currentSpeedKmh > 0.1) {
            val paceMinPerKm = 60.0 / currentSpeedKmh
            val pMins = paceMinPerKm.toInt()
            val pSecs = ((paceMinPerKm - pMins) * 60.0).roundToInt() % 60
            String.format(Locale.US, "%d:%02d /km", pMins, pSecs)
        } else {
            "--:-- /km"
        }

        return String.format(
            Locale.US,
            "SPEED     %.1f km/h\nPACE      %s\nINCLINE   %.1f%%\nDISTANCE  %d m (%.2f km)\nCALORIES  %.0f kcal\nTIME      %02d:%02d",
            currentSpeedKmh, paceText, currentInclinePercent, displayMeters, displayKm, totalCaloriesKcal, mins, secs
        )
    }

    @SuppressLint("MissingPermission")
    private fun finishAndSaveWorkout() {
        stopBleScan()
        setKeepScreenOn(false)
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null

        val start = sessionStartTime ?: Instant.now().minusSeconds(60)
        val now = Instant.now()
        val end = if (now.isAfter(start)) now else start.plusSeconds(1)
        val zone = ZoneOffset.systemDefault().rules.getOffset(start)
        val metadata = Metadata.activelyRecorded(device = Device(type = Device.TYPE_UNKNOWN))

        val csvUri = saveCsvRow(start, elapsedSeconds, totalDistanceMeters, totalCaloriesKcal, currentInclinePercent)

        val client = healthConnectClient
        if (client == null) {
            statusText.text = "CSV saved · Health Connect unavailable"
            setSaveEnabledState(false)
            connectBtn.isEnabled = true
            return
        }

        lifecycleScope.launch {
            try {
                val records = mutableListOf<Record>(
                    ExerciseSessionRecord(
                        startTime = start,
                        startZoneOffset = zone,
                        endTime = end,
                        endZoneOffset = zone,
                        metadata = metadata,
                        exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL,
                        title = "Domyos Treadmill Session"
                    )
                )
                if (totalDistanceMeters > 0.0) {
                    records.add(
                        DistanceRecord(
                            startTime = start,
                            startZoneOffset = zone,
                            endTime = end,
                            endZoneOffset = zone,
                            metadata = metadata,
                            distance = Length.meters(totalDistanceMeters)
                        )
                    )
                }
                if (totalCaloriesKcal > 0.0) {
                    records.add(
                        TotalCaloriesBurnedRecord(
                            startTime = start,
                            startZoneOffset = zone,
                            endTime = end,
                            endZoneOffset = zone,
                            metadata = metadata,
                            energy = Energy.kilocalories(totalCaloriesKcal)
                        )
                    )
                }
                if (speedSamples.isNotEmpty()) {
                    records.add(
                        SpeedRecord(
                            startTime = start,
                            startZoneOffset = zone,
                            endTime = end,
                            endZoneOffset = zone,
                            metadata = metadata,
                            samples = speedSamples
                        )
                    )
                }

                client.insertRecords(records)
                statusText.text = if (csvUri != null) {
                    "Saved · Health Connect & CSV"
                } else {
                    "Saved · Health Connect"
                }
                setSaveEnabledState(false)
                connectBtn.isEnabled = true
            } catch (e: Exception) {
                statusText.text = "CSV saved · HC error: ${e.message}"
                setSaveEnabledState(false)
                connectBtn.isEnabled = true
            }
        }
    }

    private fun saveCsvRow(
        start: Instant,
        durationSec: Int,
        distMeters: Double,
        kcal: Double,
        maxOrLastIncline: Double
    ): Uri? {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date.from(start))
        val csvLine = "$dateStr,$durationSec,${String.format(Locale.US, "%.1f", distMeters)},${String.format(Locale.US, "%.1f", kcal)},${String.format(Locale.US, "%.1f", maxOrLastIncline)}\n"

        val resolver = contentResolver
        val fileName = "Domyos_Workouts.csv"
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
        val cursor = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, arrayOf(fileName), null)

        if (cursor != null && cursor.moveToFirst()) {
            val id = cursor.getLong(0)
            cursor.close()
            val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
            val existingBytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(existingBytes)
                out.write(csvLine.toByteArray())
            }
            return uri
        } else {
            cursor?.close()
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                resolver.openOutputStream(it, "wt")?.use { out ->
                    out.write("Date,Duration_Sec,Distance_Meters,Calories_Kcal,Incline_Pct\n$csvLine".toByteArray())
                }
            }
            return uri
        }
    }

    private fun findWorkoutCsvUri(): Uri? {
        val fileName = "Domyos_Workouts.csv"
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
        val cursor = contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(fileName),
            null
        ) ?: return null

        cursor.use {
            if (it.moveToFirst()) {
                val id = it.getLong(0)
                return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
            }
        }
        return null
    }

    private fun shareWorkoutCsv() {
        val uri = findWorkoutCsvUri()
        if (uri == null) {
            Toast.makeText(this, "No Domyos_Workouts.csv found in Downloads yet.", Toast.LENGTH_SHORT).show()
            return
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "Share Domyos Workouts CSV"))
    }
}
