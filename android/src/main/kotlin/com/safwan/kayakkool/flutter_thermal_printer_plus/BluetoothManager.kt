package com.safwan.kayakkool.flutter_thermal_printer_plus

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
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

class BluetoothManager(private val context: Context) {
    private var bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var outputStream: OutputStream? = null
    @Volatile private var isConnected = false

    // Socket I/O blocks, so it must never run on the main thread (ANR).
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var isCurrentlyScanning = false // NEW: Track scanning state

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

        // Stop any existing scan first
        if (isCurrentlyScanning) {
            stopScanInternal()
        }

        isCurrentlyScanning = true // NEW: Set scanning flag

        val pairedDevices: Set<BluetoothDevice>? = bluetoothAdapter?.bondedDevices
        val devices = mutableListOf<Map<String, Any>>()

        pairedDevices?.forEach { device ->
            val deviceMap = mapOf(
                "name" to (device.name ?: "Unknown"),
                "address" to device.address,
                "type" to 0, // Bluetooth type
                "isConnected" to false
            )
            devices.add(deviceMap)
        }

        // AUTO STOP: Stop scanning after 10 seconds to prevent battery drain
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            stopScanInternal()
        }, 10000) // 10 seconds

        isCurrentlyScanning = false // Reset flag after returning results
        result.success(devices)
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

    // NEW: Internal stop scan method
    fun stopScanInternal() {
        if (isCurrentlyScanning) {
            try {
                // Stop any ongoing Bluetooth discovery
                bluetoothAdapter?.cancelDiscovery()
                isCurrentlyScanning = false
            } catch (e: Exception) {
                // Log error but don't crash
                android.util.Log.e("BluetoothManager", "Error stopping scan: ${e.message}")
            }
        }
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

                // Closing the socket from another thread aborts a stuck connect()
                val timeout = watchdog.schedule({
                    try {
                        newSocket.close()
                    } catch (e: IOException) {
                        // Ignore, connect() reports the failure
                    }
                }, CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)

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
        const val CONNECT_TIMEOUT_SECONDS = 15L
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
