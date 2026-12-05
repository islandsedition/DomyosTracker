package com.joseph.domyostracker

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelUuid
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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

    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var connectBtn: Button
    private lateinit var saveBtn: Button

    private var bluetoothGatt: BluetoothGatt? = null
    private var healthConnectClient: HealthConnectClient? = null

    private var sessionStartTime: Instant? = null
    private var currentSpeedKmh = 0.0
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
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        statusText = TextView(this).apply {
            text = "Status: Ready to Connect"
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }

        statsText = TextView(this).apply {
            text = "Speed: 0.0 km/h\nDistance: 0 m (0.00 km)\nCalories: 0 kcal\nTime: 00:00"
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }

        connectBtn = Button(this).apply {
            text = "1. Connect to Domyos Treadmill"
            setOnClickListener { checkPermissionsAndScan() }
        }

        saveBtn = Button(this).apply {
            text = "2. Finish & Save to Health Connect + CSV"
            isEnabled = false
            setOnClickListener { finishAndSaveWorkout() }
        }

        layout.addView(statusText)
        layout.addView(statsText)
        layout.addView(connectBtn)
        layout.addView(saveBtn)
        setContentView(layout)

        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            healthConnectClient = HealthConnectClient.getOrCreate(this)
            lifecycleScope.launch {
                val granted = healthConnectClient?.permissionController?.getGrantedPermissions() ?: emptySet()
                if (!granted.containsAll(healthPermissions)) {
                    requestHealthPermissions.launch(healthPermissions)
                }
            }
        }
    }

    private fun checkPermissionsAndScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (perms.any { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, perms, 101)
            return
        }
        startBleScan()
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = bluetoothManager.adapter?.bluetoothLeScanner ?: return

        statusText.text = "Scanning for Domyos treadmill..."
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(FTMS_SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

        scanner.startScan(listOf(filter), settings, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val deviceName = result.device.name ?: ""
                if (deviceName.contains("DOMYOS", ignoreCase = true) || result.scanRecord?.serviceUuids?.contains(ParcelUuid(FTMS_SERVICE_UUID)) == true) {
                    scanner.stopScan(this)
                    runOnUiThread { statusText.text = "Connecting to ${deviceName.ifEmpty { "Treadmill" }}..." }
                    bluetoothGatt = result.device.connectGatt(this@MainActivity, false, gattCallback)
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                sessionStartTime = Instant.now()
                speedSamples.clear()
                runOnUiThread {
                    statusText.text = "Connected! Start walking/running."
                    connectBtn.isEnabled = false
                    saveBtn.isEnabled = true
                }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runOnUiThread {
                    statusText.text = "Disconnected."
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
            if (currentSpeedKmh > 0) {
                speedSamples.add(SpeedRecord.Sample(Instant.now(), Velocity.kilometersPerHour(currentSpeedKmh)))
            }
        }
        if ((flags and 0x02) != 0) offset += 2
        if ((flags and 0x04) != 0 && data.size >= offset + 3) {
            val dist = (data[offset].toInt() and 0xFF) or
                    ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    ((data[offset + 2].toInt() and 0xFF) shl 16)
            totalDistanceMeters = dist.toDouble()
            offset += 3
        }
        if ((flags and 0x08) != 0) offset += 4
        if ((flags and 0x10) != 0) offset += 4
        if ((flags and 0x20) != 0) offset += 2
        if ((flags and 0x40) != 0) offset += 2
        if ((flags and 0x80) != 0 && data.size >= offset + 2) {
            val kcal = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            totalCaloriesKcal = kcal.toDouble()
            offset += 5
        }
        if ((flags and 0x100) != 0) offset += 1
        if ((flags and 0x200) != 0) offset += 1
        if ((flags and 0x400) != 0 && data.size >= offset + 2) {
            elapsedSeconds = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        }

        // Round distance to nearest 10m increment to match RUN100 console behavior
        val displayMeters = ((totalDistanceMeters / 10.0).roundToInt() * 10)
        val displayKm = displayMeters / 1000.0
        val mins = elapsedSeconds / 60
        val secs = elapsedSeconds % 60

        runOnUiThread {
            statsText.text = String.format(
                Locale.US,
                "Speed: %.1f km/h\nDistance: %d m (%.2f km)\nCalories: %.0f kcal\nTime: %02d:%02d",
                currentSpeedKmh, displayMeters, displayKm, totalCaloriesKcal, mins, secs
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun finishAndSaveWorkout() {
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null

        val start = sessionStartTime ?: Instant.now().minusSeconds(60)
        val now = Instant.now()
        val end = if (now.isAfter(start)) now else start.plusSeconds(1)
        val zone = ZoneOffset.systemDefault().rules.getOffset(start)
        val metadata = Metadata.activelyRecorded(device = Device(type = Device.TYPE_UNKNOWN))

        saveCsvRow(start, elapsedSeconds, totalDistanceMeters, totalCaloriesKcal)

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
                if (totalDistanceMeters > 0) {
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
                if (totalCaloriesKcal > 0) {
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

                healthConnectClient?.insertRecords(records)
                statusText.text = "Saved to Health Connect & Downloads CSV!"
                saveBtn.isEnabled = false
                connectBtn.isEnabled = true
            } catch (e: Exception) {
                statusText.text = "CSV Saved! Health Connect error: ${e.message}"
            }
        }
    }

    private fun saveCsvRow(start: Instant, durationSec: Int, distMeters: Double, kcal: Double) {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date.from(start))
        val csvLine = "$dateStr,$durationSec,${String.format(Locale.US, "%.1f", distMeters)},${String.format(Locale.US, "%.1f", kcal)}\n"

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
                    out.write("Date,Duration_Sec,Distance_Meters,Calories_Kcal\n$csvLine".toByteArray())
                }
            }
        }
    }
}
