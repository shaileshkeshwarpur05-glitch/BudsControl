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
        val s = device.createRfcommSocketToServiceRecord(uuid)
        try { s.connect(); socket = s } catch (t: Throwable) { runCatching { s.close() }; throw t }
    }

    @Synchronized private fun request(cmd: Int, payload: ByteArray): ByteArray {
        val s = socket ?: error("Not connected")
        s.outputStream.write(T310Protocol.frame(cmd, sequence++ and 255, payload))
        s.outputStream.flush()
        return T310Protocol.response(s.inputStream, cmd)
    }

    private fun ByteArray.ok(): ByteArray {
        check(isNotEmpty() && this[0].toInt() == 0) { "Device rejected command" }
        return this
    }

    @Synchronized fun setNoise(mode: Int) {
        require(mode in listOf(1, 2, 8))
        request(T310Protocol.SET_NOISE, byteArrayOf(1, 1, mode.toByte())).ok()
    }

    @Synchronized fun setEq(id: Int) {
        require(id in 0..3)
        request(T310Protocol.SET_EQ, byteArrayOf(id.toByte())).ok()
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

    @Synchronized fun closeQuietly() { runCatching { socket?.close() }; socket = null }
    override fun close() = closeQuietly()
}
