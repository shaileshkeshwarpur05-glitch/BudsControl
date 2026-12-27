package com.budscontrol

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.util.UUID

internal class T310Controller(private val device: BluetoothDevice) : Closeable {
    private val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var socket: BluetoothSocket? = null
    private var sequence = 0
    @Volatile private var pendingFitResult: FitResult? = null

    data class FitResult(val left: Int, val right: Int)
    data class GestureBinding(val dev: Int, val button: Int, val act: Int, val func: Int)

    fun isConnected(): Boolean = socket?.isConnected == true

    @Synchronized fun connect() {
        check(socket == null) { "Already connected; disconnect before reconnecting" }
        runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
        var lastError: Throwable? = null
        // Try the standard authenticated RFCOMM channel first. If the peer rejects
        // that channel, make one clean insecure RFCOMM attempt as a fallback.
        val socketFactories = listOf(
            { device.createRfcommSocketToServiceRecord(uuid) },
            { device.createInsecureRfcommSocketToServiceRecord(uuid) }
        )
        for (factory in socketFactories) {
            val candidate = factory()
            try {
                candidate.connect()
                socket = candidate
                sequence = 0
                return
            } catch (t: Throwable) {
                lastError = t
                runCatching { candidate.close() }
                try {
                    Thread.sleep(400)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException("Bluetooth reconnect interrupted", interrupted)
                }
            }
        }
        throw IllegalStateException(
            "Could not open an RFCOMM connection to the earbuds: ${lastError?.message ?: "unknown error"}",
            lastError
        )
    }

    @Synchronized private fun request(cmd: Int, payload: ByteArray): ByteArray {
        val s = socket ?: error("Not connected")
        return try {
            check(s.isConnected) { "Bluetooth socket is no longer connected" }
            val requestSequence = sequence and 255
            sequence = (sequence + 1) and 255
            s.outputStream.write(T310Protocol.frame(cmd, requestSequence, payload))
            s.outputStream.flush()
            T310Protocol.response(s.inputStream, cmd) { pushedCommand, pushedPayload ->
                if (pushedCommand == 0x0204 && pushedPayload.size >= 5 && (pushedPayload[0].toInt() and 255) == 0x04) {
                    var left: Int? = null
                    var right: Int? = null
                    var i = 1
                    while (i + 1 < pushedPayload.size) {
                        when (pushedPayload[i].toInt() and 255) {
                            1 -> left = pushedPayload[i + 1].toInt() and 255
                            2 -> right = pushedPayload[i + 1].toInt() and 255
                        }
                        i += 2
                    }
                    if (left != null && right != null) pendingFitResult = FitResult(left, right)
                }
            }
        } catch (t: Throwable) {
            closeQuietly()
            throw IllegalStateException(
                "Bluetooth command 0x%04X failed: %s. Reconnect the earbuds.".format(
                    cmd, t.message ?: t.javaClass.simpleName
                ), t
            )
        }
    }

    private fun ByteArray.ok(): ByteArray {
        check(isNotEmpty() && this[0].toInt() == 0) {
            "Earbuds rejected the command (status ${firstOrNull()})"
        }
        return this
    }

    @Synchronized fun readGestureTable(): List<GestureBinding> {
        val response = request(T310Protocol.GET_GESTURES, byteArrayOf()).ok()
        require(response.size >= 2) { "Short gesture-table response" }
        val count = response[1].toInt() and 255
        require(response.size >= 2 + count * 4) { "Malformed gesture-table response" }
        return (0 until count).map { index ->
            val offset = 2 + index * 4
            GestureBinding(response[offset].toInt() and 255, response[offset + 1].toInt() and 255,
                response[offset + 2].toInt() and 255, response[offset + 3].toInt() and 255)
        }
    }

    @Synchronized fun setGestureFunction(dev: Int, act: Int, func: Int): List<GestureBinding> {
        require(dev in 1..2 && act in 2..3) { "Only left/right double-tap and triple-tap are customizable here" }
        val current = readGestureTable()
        val matches = current.filter { it.dev == dev && it.button == 1 && it.act == act }
        val updated = if (matches.isEmpty()) current + GestureBinding(dev, 1, act, func)
            else current.map { if (it.dev == dev && it.button == 1 && it.act == act) it.copy(func = func) else it }
        val entries = updated.flatMap { listOf(it.dev.toByte(), it.button.toByte(), it.act.toByte(), it.func.toByte()) }.toByteArray()
        request(T310Protocol.SET_GESTURES, byteArrayOf(updated.size.toByte()) + entries).ok()
        val verified = readGestureTable()
        val actual = verified.filter { it.dev == dev && it.button == 1 && it.act == act }
        check(actual.isNotEmpty() && actual.all { it.func == func }) {
            "Gesture verification failed: earbuds did not report the requested assignment"
        }
        return verified
    }

    @Synchronized fun getNoise(): Int {
        val response = request(T310Protocol.GET_NOISE, byteArrayOf(1, 1)).ok()
        return (response.getOrNull(3) ?: response.lastOrNull()
            ?: error("Earbuds returned an empty noise-mode response")).toInt() and 255
    }

    @Synchronized fun setAncLevel(level: String): String {
        val slot = when (level) {
            "Mild" -> 2
            "Max" -> 3
            "Moderate" -> 4
            else -> error("Unknown ANC level")
        }
        val mask = 1 shl slot
        val expectedReport = when (level) {
            "Mild" -> 0x04
            "Max" -> 0x08
            "Moderate" -> 0x10
            else -> error("Unknown ANC level")
        }
        request(T310Protocol.SET_NOISE, byteArrayOf(1, 1, mask.toByte())).ok()
        val actual = getNoise()
        check(actual == expectedReport) {
            "ANC level verification failed: requested $level (0x%02X), earbuds reported 0x%02X"
                .format(expectedReport, actual)
        }
        return level
    }

    @Synchronized fun setNoise(mode: Int): String {
        require(mode in listOf(1, 2, 8))
        request(T310Protocol.SET_NOISE, byteArrayOf(1, 1, mode.toByte())).ok()
        val actual = getNoise()
        check(actual == mode) {
            "Mode verification failed: requested $mode, earbuds reported $actual"
        }
        return when (actual) {
            T310Protocol.NORMAL -> "Off"
            T310Protocol.TRANSPARENCY -> "Transparency"
            T310Protocol.ANC -> "ANC"
            else -> "Unknown mode $actual"
        }
    }

    @Synchronized fun readCurrentEq(): Int {
        val response = request(T310Protocol.GET_EQ, byteArrayOf()).ok()
        return response.getOrNull(1)?.toInt()?.and(255)
            ?: error("Earbuds returned an empty EQ response")
    }

    @Synchronized fun readFeatureStates(): Map<Int, Boolean> {
        // T310 model profile: game, voice enhancement, dual connection,
        // spatial audio and bass engine status IDs.
        val ids = byteArrayOf(0x06, 0x09, 0x11, 0x1A, 0x1B, 0x1D)
        val payload = byteArrayOf(ids.size.toByte()) + ids
        val response = request(T310Protocol.GET_FEATURES, payload).ok()
        check(response.size >= 2) { "Short feature-state response" }
        val count = response[1].toInt() and 255
        val states = mutableMapOf<Int, Boolean>()
        var offset = 2
        repeat(count) {
            if (offset + 1 < response.size) {
                val id = response[offset].toInt() and 255
                val value = response[offset + 1].toInt() and 255
                states[id] = value != 0
            }
            offset += 2
        }
        return states
    }

    @Synchronized fun setFeature(id: Int, enabled: Boolean): Map<Int, Boolean> {
        require(id in listOf(0x06, 0x09, 0x1A, 0x1B, 0x1D))
        request(T310Protocol.SET_FEATURE, byteArrayOf(id.toByte(), if (enabled) 1 else 0)).ok()
        val states = readFeatureStates()
        check(states[id] == enabled) {
            "Feature $id verification failed: requested $enabled, earbuds reported ${states[id]}"
        }
        return states
    }

    @Synchronized fun readSpatialMode(): Int = if (readFeatureStates()[0x1B] == true) 1 else 0

    @Synchronized fun setSpatialAudio(enabled: Boolean): Int {
        // T310 uses the reported 0x1B spatial switch, not the spatial-by-type 0x0422 path.
        val states = setFeature(0x1B, enabled)
        val actual = if (states[0x1B] == true) 1 else 0
        check(actual == if (enabled) 1 else 0) {
            "Spatial Audio verification failed: requested $enabled, earbuds reported $actual"
        }
        return actual
    }

    @Synchronized fun setDualDevice(enabled: Boolean): Map<Int, Boolean> {
        request(T310Protocol.SET_FEATURE, byteArrayOf(0x11, if (enabled) 1 else 0)).ok()
        Thread.sleep(250)
        val states = readFeatureStates()
        check(states[0x11] == enabled) {
            "Dual Device verification failed: requested $enabled, earbuds reported ${states[0x11]}"
        }
        Thread.sleep(250)
        request(T310Protocol.SET_PHONE_STATE, byteArrayOf(0x08, 0x00, if (enabled) 0 else 1)).ok()
        return states
    }

    data class LinkedDevice(val mac: String, val name: String, val connected: Boolean)

    @Synchronized fun readLinkedDevices(): List<LinkedDevice> {
        // 0x8112: <count><reversed MAC:6><state><flags><nameLength><UTF-8 name>...
        val p = request(T310Protocol.GET_DUAL_DEVICES, byteArrayOf()).ok()
        require(p.isNotEmpty()) { "Short dual-device list response" }
        val count = p[0].toInt() and 255
        var i = 1
        val devices = mutableListOf<LinkedDevice>()
        repeat(count) {
            require(i + 7 <= p.size) { "Malformed dual-device entry header" }
            val macBytes = p.copyOfRange(i, i + 6).reversedArray()
            val entryLength = p[i + 6].toInt() and 255
            require(entryLength >= 3 && i + 7 + entryLength <= p.size) {
                "Malformed dual-device entry length"
            }
            val state = p[i + 7].toInt() and 255
            val nameLength = p[i + 9].toInt() and 255
            require(nameLength <= entryLength - 3 && i + 10 + nameLength <= p.size) {
                "Malformed dual-device name length"
            }
            val rawName = String(p, i + 10, nameLength, Charsets.UTF_8).trim()
            val mac = macBytes.joinToString(":") { b -> "%02X".format(b.toInt() and 255) }
            val name = rawName.ifBlank { "Device ${mac.takeLast(5)}" }
            devices += LinkedDevice(mac, name, state == 2)
            i += 7 + entryLength
        }
        return devices
    }

    @Synchronized fun actOnLinkedDevice(mac: String, action: Int): List<LinkedDevice> {
        require(action in 0..2)
        val bytes = mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
        require(bytes.size == 6) { "Invalid Bluetooth address" }
        // T310 profile advertises realme Link's 0x040B device-action path.
        request(T310Protocol.SET_DEVICE_ACTION, byteArrayOf(1) + bytes.reversedArray() + byteArrayOf(action.toByte())).ok()
        return readLinkedDevices()
    }

    @Synchronized fun setEq(id: Int) {
        val presetId = when (id) { 0 -> 103; 1 -> 101; 2 -> 104; 3 -> 102; else -> error("Unknown EQ preset") }
        request(T310Protocol.SET_EQ, byteArrayOf(presetId.toByte())).ok()
        val actual = request(T310Protocol.GET_EQ, byteArrayOf()).ok()
            .getOrNull(1)?.toInt()?.and(255)
        check(actual == presetId) {
            "EQ verification failed: requested preset $presetId, earbuds reported ${actual ?: "unknown"}"
        }
    }

    @Synchronized fun setFindMyEarbuds(ringing: Boolean) {
        request(T310Protocol.FIND_MY_EARBUDS, byteArrayOf(if (ringing) 1 else 0)).ok()
    }

    @Synchronized fun startFitTest() {
        pendingFitResult = null
        request(0x0405, byteArrayOf(1)).ok()
    }

    /** Polls the RFCOMM stream via a harmless battery read so queued 0x0204 pushes are dispatched. */
    @Synchronized fun pollFitTest(): FitResult? {
        request(T310Protocol.GET_BATTERY, byteArrayOf()).ok()
        return pendingFitResult
    }

    @Synchronized fun stopFitTest() {
        request(0x0405, byteArrayOf(0)).ok()
    }

    @Synchronized fun readBattery(): String {
        val p = request(T310Protocol.GET_BATTERY, byteArrayOf()).ok()
        if (p.size < 2) return "Battery unavailable"
        val names = mapOf(1 to "Left", 2 to "Right", 3 to "Case")
        val count = p[1].toInt() and 255
        val out = mutableListOf<String>(); var i = 2
        repeat(count) {
            if (i + 1 < p.size) {
                val kind = p[i].toInt() and 255; val raw = p[i+1].toInt() and 255
                out += "${names[kind] ?: "Device"}: ${raw and 127}%${if (raw and 128 != 0) " charging" else ""}"
            }
            i += 2
        }
        return out.joinToString(" • ").ifBlank { "Battery unavailable" }
    }

    @Synchronized fun closeQuietly() {
        runCatching { socket?.close() }
        socket = null
    }

    override fun close() = closeQuietly()
}
