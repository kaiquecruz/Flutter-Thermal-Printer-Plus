package com.safwan.kayakkool.flutter_thermal_printer_plus

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import io.flutter.plugin.common.MethodChannel.Result
import java.io.IOException
import java.io.OutputStream
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class BluetoothManager(
    private val context: Context,
    // Called on the main thread whenever the list of a running scan changes
    private val onDevicesFound: (List<Map<String, Any>>) -> Unit = {}
) {
    private var bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var outputStream: OutputStream? = null
    @Volatile private var isConnected = false

    // Socket I/O blocks, so it must never run on the main thread (ANR).
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    // Scan state, only touched on the main thread
    private var isCurrentlyScanning = false
    private var scanResult: Result? = null
    private var scanReceiver: BroadcastReceiver? = null
    private var discoveryStarted = false
    private val foundDevices = LinkedHashMap<String, BluetoothDevice>()
    private val scanTimeout = Runnable { stopScanInternal() }

    fun scanDevices(result: Result) {
        if (bluetoothAdapter == null) {
            result.error("BLUETOOTH_NOT_AVAILABLE", "Bluetooth not available", null)
            return
        }

        if (!bluetoothAdapter!!.isEnabled) {
            result.error("BLUETOOTH_DISABLED", "Bluetooth is disabled", null)
            return
        }

        if (!hasConnectPermission()) {
            result.error("PERMISSION_DENIED", "Bluetooth permission denied", null)
            return
        }

        // Stop any existing scan first (it replies with what it has found so far)
        stopScanInternal()

        // Already paired devices come first, then the ones discovered nearby
        foundDevices.clear()
        bluetoothAdapter?.bondedDevices?.forEach { foundDevices[it.address] = it }

        scanResult = result
        isCurrentlyScanning = true
        discoveryStarted = false

        // Show the paired devices right away, discovery takes several seconds
        onDevicesFound(foundDevicesAsMaps())

        try {
            registerScanReceiver()
            if (hasScanPermission() && bluetoothAdapter!!.startDiscovery()) {
                mainHandler.postDelayed(scanTimeout, SCAN_TIMEOUT_MILLIS)
                return
            }
            android.util.Log.w("BluetoothManager", "Discovery not started, returning paired devices only")
        } catch (e: Exception) {
            android.util.Log.e("BluetoothManager", "Error starting scan: ${e.message}")
        }
        stopScanInternal()
    }

    private fun registerScanReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED -> {
                        @Suppress("DEPRECATION")
                        val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        // Printing uses classic Bluetooth (SPP), so LE-only devices can't be used
                        if (device != null && device.type != BluetoothDevice.DEVICE_TYPE_LE) {
                            foundDevices[device.address] = device
                            onDevicesFound(foundDevicesAsMaps())
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_STARTED -> discoveryStarted = true
                    // A late "finished" from a previous, cancelled scan must not end this one
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (discoveryStarted) stopScanInternal()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        // These are protected broadcasts: only the system can send them
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        scanReceiver = receiver
    }

    // NEW: Stop scanning method
    fun stopScan(result: Result) {
        try {
            stopScanInternal()
            result.success(true)
        } catch (e: Exception) {
            result.error("STOP_SCAN_FAILED", "Failed to stop scan: ${e.message}", null)
        }
    }

    // Ends the scan, if any, and delivers the devices found so far
    fun stopScanInternal() {
        if (!isCurrentlyScanning) return
        isCurrentlyScanning = false
        mainHandler.removeCallbacks(scanTimeout)

        try {
            scanReceiver?.let { context.unregisterReceiver(it) }
        } catch (e: IllegalArgumentException) {
            // Receiver was not registered
        }
        scanReceiver = null

        try {
            if (hasScanPermission()) bluetoothAdapter?.cancelDiscovery()
        } catch (e: SecurityException) {
            android.util.Log.e("BluetoothManager", "Error stopping scan: ${e.message}")
        }

        scanResult?.success(foundDevicesAsMaps())
        scanResult = null
    }

    private fun foundDevicesAsMaps(): List<Map<String, Any>> = try {
        foundDevices.values.map { device ->
            mapOf(
                "name" to (device.name ?: "Unknown"),
                "address" to device.address,
                "type" to 0, // Bluetooth type
                "isConnected" to false
            )
        }
    } catch (e: SecurityException) {
        android.util.Log.e("BluetoothManager", "Error reading devices: ${e.message}")
        emptyList()
    }

    // NEW: Check if scanning
    fun isScanning(): Boolean {
        return isCurrentlyScanning
    }

    fun connect(address: String, result: Result) {
        // Stop scanning before connecting
        if (isCurrentlyScanning) {
            stopScanInternal()
        }

        if (!hasConnectPermission()) {
            result.error("PERMISSION_DENIED", "Bluetooth permission denied", null)
            return
        }

        runIo(result) {
            // Printers usually accept a single connection: release the old one first
            closeSocket()

            try {
                val device = bluetoothAdapter?.getRemoteDevice(address)
                    ?: throw IOException("Bluetooth not available")
                val newSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                socket = newSocket

                // Connecting to an unpaired device shows the PIN dialog, so allow time to type it
                val timeoutSeconds = if (device.bondState == BluetoothDevice.BOND_BONDED)
                    CONNECT_TIMEOUT_SECONDS else PAIRING_TIMEOUT_SECONDS

                // Closing the socket from another thread aborts a stuck connect()
                val timeout = watchdog.schedule({
                    try {
                        newSocket.close()
                    } catch (e: IOException) {
                        // Ignore, connect() reports the failure
                    }
                }, timeoutSeconds, TimeUnit.SECONDS)

                try {
                    newSocket.connect()
                } finally {
                    if (!timeout.cancel(false)) throw IOException("Connection timed out")
                }

                outputStream = newSocket.outputStream
                isConnected = true
                reply { result.success(true) }
            } catch (e: Exception) {
                closeSocket()
                reply { result.error("CONNECTION_FAILED", "Failed to connect: ${e.message}", null) }
            }
        }
    }

    fun disconnect(result: Result) {
        runIo(result) {
            closeSocket()
            reply { result.success(true) }
        }
    }

    fun print(bytes: List<Int>, result: Result) {
        runIo(result) {
            val stream = outputStream
            if (!isConnected || stream == null) {
                reply { result.error("NOT_CONNECTED", "Printer not connected", null) }
                return@runIo
            }

            try {
                stream.write(bytes.map { it.toByte() }.toByteArray())
                stream.flush()
                reply { result.success(true) }
            } catch (e: IOException) {
                reply { result.error("PRINT_FAILED", "Failed to print: ${e.message}", null) }
            }
        }
    }

    // BLUETOOTH_CONNECT only exists on Android 12+; older versions always report it as denied
    private fun hasConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun hasScanPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun runIo(result: Result, block: () -> Unit) {
        try {
            ioExecutor.execute(block)
        } catch (e: RejectedExecutionException) {
            result.error("PLUGIN_DETACHED", "Plugin is no longer attached", null)
        }
    }

    // Flutter results must be delivered on the main thread
    private fun reply(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun closeSocket() {
        isConnected = false
        outputStream = null
        try {
            socket?.close()
        } catch (e: IOException) {
            // Ignore close errors
        }
        socket = null
    }

    fun isConnected(): Boolean {
        return isConnected && socket?.isConnected == true && bluetoothAdapter?.isEnabled == true
    }

    fun cleanup() {
        // Stop scanning first
        stopScanInternal()

        // Pending connects are bounded by the watchdog, so this always gets to run
        ioExecutor.execute {
            closeSocket()
            watchdog.shutdown()
        }
        ioExecutor.shutdown()
    }

    private companion object {
        const val SCAN_TIMEOUT_MILLIS = 12000L
        const val CONNECT_TIMEOUT_SECONDS = 15L
        const val PAIRING_TIMEOUT_SECONDS = 60L
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
