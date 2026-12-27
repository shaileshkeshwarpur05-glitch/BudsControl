package com.budscontrol

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.util.UUID

internal class T310Controller(private val device: BluetoothDevice) : Closeable {
    private val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var socket: BluetoothSocket? = null
    private var sequence = 0

    @Synchronized fun connect() {
        check(socket == null) { "Already connected; disconnect before reconnecting" }
        val s = device.createRfcommSocketToServiceRecord(uuid)
        try {
            s.connect()
            socket = s
            sequence = 0
        } catch (t: Throwable) {
            runCatching { s.close() }
            throw t
        }
    }

    @Synchronized private fun request(cmd: Int, payload: ByteArray): ByteArray {
        val s = socket ?: error("Not connected")
        return try {
            s.outputStream.write(T310Protocol.frame(cmd, sequence++ and 255, payload))
            s.outputStream.flush()
            T310Protocol.response(s.inputStream, cmd)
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
        val ids = byteArrayOf(0x05, 0x06, 0x08, 0x09, 0x11, 0x1A, 0x1B, 0x1D)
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
        require(id in listOf(0x06, 0x08, 0x09, 0x11, 0x1A, 0x1B, 0x1D))
        request(T310Protocol.SET_FEATURE, byteArrayOf(id.toByte(), if (enabled) 1 else 0)).ok()
        val states = readFeatureStates()
        check(states[id] == enabled) {
            "Feature $id verification failed: requested $enabled, earbuds reported ${states[id]}"
        }
        return states
    }

    @Synchronized fun setEq(id: Int) {
        require(id in 0..3)
        request(T310Protocol.SET_EQ, byteArrayOf(id.toByte())).ok()
        val actual = request(T310Protocol.GET_EQ, byteArrayOf()).ok()
            .getOrNull(1)?.toInt()?.and(255)
        check(actual == id) {
            "EQ verification failed: requested $id, earbuds reported ${actual ?: "unknown"}"
        }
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
