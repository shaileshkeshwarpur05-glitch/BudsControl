package com.budscontrol

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.util.UUID

/** Experimental: open a fresh RFCOMM session for every command transaction. */
internal class T310Controller(private val device: BluetoothDevice) : Closeable {
    private val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    @Volatile private var closed = false

    @Synchronized fun connect() {
        closed = false
        val probe = device.createRfcommSocketToServiceRecord(uuid)
        try {
            probe.connect()
        } finally {
            runCatching { probe.close() }
        }
    }

    @Synchronized private fun request(cmd: Int, payload: ByteArray): ByteArray {
        check(!closed) { "Controller is closed; connect again" }
        val s: BluetoothSocket = device.createRfcommSocketToServiceRecord(uuid)
        try {
            s.connect()
            s.outputStream.write(T310Protocol.frame(cmd, 0, payload))
            s.outputStream.flush()
            return T310Protocol.response(s.inputStream, cmd)
        } catch (t: Throwable) {
            throw IllegalStateException(
                "Bluetooth transaction 0x%04X failed: %s".format(
                    cmd, t.message ?: t.javaClass.simpleName
                ), t
            )
        } finally {
            runCatching { s.close() }
        }
    }

    private fun ByteArray.ok(): ByteArray {
        check(isNotEmpty() && this[0].toInt() == 0) {
            "Earbuds rejected the command; status=" + firstOrNull()
        }
        return this
    }

    @Synchronized fun setNoise(mode: Int) {
        require(mode in listOf(1, 2, 8))
        request(T310Protocol.SET_NOISE, byteArrayOf(1, 1, mode.toByte())).ok()
    }

    @Synchronized fun setEq(id: Int) {
        require(id in 0..3)
        request(T310Protocol.SET_EQ, byteArrayOf(id.toByte())).ok()
        val actual = request(T310Protocol.GET_EQ, byteArrayOf()).ok()
            .getOrNull(1)?.toInt()?.and(255)
        check(actual == id) {
            "EQ verification failed: requested " + id + ", earbuds reported " + (actual ?: "unknown")
        }
    }

    @Synchronized fun readBattery(): String {
        val p = request(T310Protocol.GET_BATTERY, byteArrayOf()).ok()
        if (p.size < 2) return "Battery unavailable"
        val names = mapOf(1 to "Left", 2 to "Right", 3 to "Case")
        val count = p[1].toInt() and 255
        val out = mutableListOf<String>()
        var i = 2
        repeat(count) {
            if (i + 1 < p.size) {
                val kind = p[i].toInt() and 255
                val raw = p[i + 1].toInt() and 255
                out += (names[kind] ?: "Device") + ": " + (raw and 127) + "%" +
                    (if (raw and 128 != 0) " charging" else "")
            }
            i += 2
        }
        return out.joinToString(" • ").ifBlank { "Battery unavailable" }
    }

    @Synchronized fun closeQuietly() { closed = true }
    override fun close() = closeQuietly()
}
