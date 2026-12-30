package com.cockpit.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional Bluetooth serial adapter reader for vehicle diagnostics.
 */
class Obd2Manager(
    private val context: Context,
    private val onUpdate: (String) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val activeLoop = AtomicBoolean(false)

    @Volatile private var rfcommSocket: BluetoothSocket? = null
    @Volatile private var statusCode: String = "disconnected"
    @Volatile private var statusText: String = "Not connected"
    @Volatile private var adapterLabel: String = ""

    @Volatile private var engineRpm: Int? = null
    @Volatile private var roadSpeedKmh: Int? = null
    @Volatile private var coolantTempC: Int? = null
    @Volatile private var throttlePercent: Int? = null
    @Volatile private var batteryVolts: Double? = null

    private fun canUseBluetooth(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun listPairedAdaptersJson(): String {
        val list = JSONArray()
        if (!canUseBluetooth()) return list.toString()
        runCatching {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val bonded = manager?.adapter?.bondedDevices.orEmpty()
            bonded.sortedBy { it.name.orEmpty() }.forEach { device ->
                list.put(
                    JSONObject().apply {
                        put("name", device.name ?: "Paired Bluetooth Device")
                        put("address", device.address.orEmpty())
                    }
                )
            }
        }
        return list.toString()
    }

    @SuppressLint("MissingPermission")
    fun connect(macAddress: String) {
        val trimmed = macAddress.trim()
        if (trimmed.isEmpty()) {
            updateStatus("error", "Choose a paired Bluetooth adapter")
            return
        }
        if (!canUseBluetooth()) {
            updateStatus("error", "Bluetooth Connect permission is required")
            return
        }

        disconnect()
        updateStatus("connecting", "Opening serial link...")

        worker.execute {
            try {
                val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = manager?.adapter ?: error("Bluetooth adapter unavailable")
                val remote = adapter.getRemoteDevice(trimmed)
                adapterLabel = remote.name ?: "OBD Adapter"
                adapter.cancelDiscovery()

                val sock = remote.createRfcommSocketToServiceRecord(SERIAL_PROFILE_UUID)
                sock.connect()
                rfcommSocket = sock

                val inStream = sock.inputStream
                val outStream = sock.outputStream

                exchange(outStream, inStream, "ATZ")
                Thread.sleep(300L)
                for (setup in listOf("ATE0", "ATL0", "ATS0", "ATSP0")) {
                    exchange(outStream, inStream, setup)
                }

                activeLoop.set(true)
                updateStatus("connected", "Connected to $adapterLabel")

                while (activeLoop.get() && rfcommSocket?.isConnected == true) {
                    engineRpm = decodeTwoBytePid(exchange(outStream, inStream, "010C"), "410C") { a, b ->
                        ((a shl 8) + b) / 4
                    }
                    roadSpeedKmh = decodeSingleBytePid(exchange(outStream, inStream, "010D"), "410D") { a -> a }
                    coolantTempC = decodeSingleBytePid(exchange(outStream, inStream, "0105"), "4105") { a -> a - 40 }
                    throttlePercent = decodeSingleBytePid(exchange(outStream, inStream, "0111"), "4111") { a ->
                        (a * 100) / 255
                    }
                    batteryVolts = parseVolts(exchange(outStream, inStream, "ATRV"))
                    onUpdate(snapshotJson())
                    Thread.sleep(950L)
                }
            } catch (err: Throwable) {
                activeLoop.set(false)
                closeQuietly()
                resetReadings()
                updateStatus("error", err.message?.take(64) ?: "Adapter connection failed")
            }
        }
    }

    fun disconnect() {
        activeLoop.set(false)
        closeQuietly()
        resetReadings()
        adapterLabel = ""
        updateStatus("disconnected", "Not connected")
    }

    fun release() {
        disconnect()
        worker.shutdownNow()
    }

    private fun updateStatus(code: String, text: String) {
        statusCode = code
        statusText = text
        onUpdate(snapshotJson())
    }

    private fun resetReadings() {
        engineRpm = null
        roadSpeedKmh = null
        coolantTempC = null
        throttlePercent = null
        batteryVolts = null
    }

    private fun closeQuietly() {
        runCatching { rfcommSocket?.close() }
        rfcommSocket = null
    }

    private fun exchange(out: OutputStream, input: InputStream, command: String): String {
        out.write("$command\r".toByteArray(Charsets.US_ASCII))
        out.flush()
        val buffer = StringBuilder()
        val deadline = System.currentTimeMillis() + 900L
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val byteVal = input.read()
                if (byteVal < 0) break
                val ch = byteVal.toChar()
                if (ch == '>') break
                buffer.append(ch)
            } else {
                Thread.sleep(15L)
            }
        }
        return buffer.toString().filterNot { it.isWhitespace() }.uppercase()
    }

    private fun decodeSingleBytePid(frame: String, header: String, convert: (Int) -> Int): Int? {
        val pos = frame.indexOf(header)
        if (pos < 0 || frame.length < pos + header.length + 2) return null
        val v = frame.substring(pos + header.length, pos + header.length + 2).toIntOrNull(16) ?: return null
        return convert(v)
    }

    private fun decodeTwoBytePid(frame: String, header: String, convert: (Int, Int) -> Int): Int? {
        val pos = frame.indexOf(header)
        if (pos < 0 || frame.length < pos + header.length + 4) return null
        val start = pos + header.length
        val a = frame.substring(start, start + 2).toIntOrNull(16) ?: return null
        val b = frame.substring(start + 2, start + 4).toIntOrNull(16) ?: return null
        return convert(a, b)
    }

    private fun parseVolts(frame: String): Double? {
        val matched = Regex("(\\d{1,2}(?:\\.\\d)?)").find(frame) ?: return null
        return matched.groupValues[1].toDoubleOrNull()
    }

    fun snapshotJson(): String {
        return JSONObject().apply {
            put("state", statusCode)
            put("message", statusText)
            put("deviceName", adapterLabel)
            put("rpm", engineRpm ?: JSONObject.NULL)
            put("speedKmh", roadSpeedKmh ?: JSONObject.NULL)
            put("coolantC", coolantTempC ?: JSONObject.NULL)
            put("throttlePct", throttlePercent ?: JSONObject.NULL)
            put("voltageV", batteryVolts ?: JSONObject.NULL)
        }.toString()
    }

    companion object {
        private val SERIAL_PROFILE_UUID: UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
