package com.budscontrol

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object T310Protocol {
    const val GET_FIRMWARE = 0x0105
    const val GET_BATTERY = 0x0106
    const val GET_NOISE = 0x010C
    const val GET_EQ = 0x010F
    const val SET_NOISE = 0x0404
    const val SET_EQ = 0x0406
    const val RESPONSE = 0x8000
    const val NORMAL = 1
    const val TRANSPARENCY = 2
    const val ANC = 8

    fun frame(command: Int, seq: Int, payload: ByteArray): ByteArray {
        val packet = ByteArrayOutputStream().apply {
            write(command and 255); write(command shr 8 and 255); write(seq and 255)
            write(payload.size and 255); write(payload.size shr 8 and 255); write(payload)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(0xAA); var n = packet.size + 2
            while (n >= 128) { write((n and 127) or 128); n = n ushr 7 }
            write(n); write(0); write(0); write(packet)
        }.toByteArray()
    }

    fun response(input: InputStream, command: Int): ByteArray {
        var b: Int
        do { b = input.read(); check(b >= 0) { "Bluetooth disconnected" } } while (b != 0xAA)
        var length = 0; var shift = 0
        while (true) {
            b = input.read(); check(b >= 0) { "Bluetooth disconnected" }
            length = length or ((b and 127) shl shift)
            if (b and 128 == 0) break
            shift += 7; require(shift < 28) { "Invalid frame length" }
        }
        require(length in 7..4096) { "Invalid response length" }
        val data = ByteArray(length); var off = 0
        while (off < length) {
            val count = input.read(data, off, length-off)
            check(count > 0) { "Incomplete Bluetooth response" }; off += count
        }
        val cmd = (data[2].toInt() and 255) or ((data[3].toInt() and 255) shl 8)
        check(cmd == (command or RESPONSE)) { "Unexpected response command" }
        val size = (data[5].toInt() and 255) or ((data[6].toInt() and 255) shl 8)
        require(size <= data.size - 7) { "Invalid payload size" }
        return data.copyOfRange(7, 7 + size)
    }
}
