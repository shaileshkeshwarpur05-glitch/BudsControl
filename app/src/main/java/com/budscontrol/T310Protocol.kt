package com.budscontrol

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object T310Protocol {
    const val GET_FIRMWARE = 0x0105
    const val GET_BATTERY = 0x0106
    const val GET_NOISE = 0x010C
    const val GET_EQ = 0x010F
    const val GET_FEATURES = 0x010D
    const val GET_GESTURES = 0x0108
    const val SET_GESTURES = 0x0401
    const val SET_FEATURE = 0x0403
    const val SET_NOISE = 0x0404
    const val SET_EQ = 0x0406
    const val SET_SPATIAL_SOURCE = 0x041E
    const val SET_PHONE_STATE = 0x0413
    const val GET_DUAL_DEVICES = 0x0112
    const val SET_DEVICE_ACTION = 0x040B
    const val FIND_MY_EARBUDS = 0x0400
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

    private const val RESPONSE_TIMEOUT_MS = 10_000L

    private data class Frame(
        val command: Int,
        val sequence: Int,
        val payload: ByteArray
    )

    private fun awaitAvailable(input: InputStream, deadlineNanos: Long): Int {
        while (true) {
            val available = input.available()
            if (available > 0) return available
            check(System.nanoTime() < deadlineNanos) {
                "Timed out waiting for earbuds response after ${RESPONSE_TIMEOUT_MS / 1000}s"
            }
            try {
                Thread.sleep(10)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Bluetooth response wait interrupted", interrupted)
            }
        }
    }

    private fun readByte(input: InputStream, deadlineNanos: Long): Int {
        awaitAvailable(input, deadlineNanos)
        val value = input.read()
        check(value >= 0) { "Bluetooth disconnected while reading response" }
        return value
    }

    private fun readFrame(input: InputStream, deadlineNanos: Long): Frame {
        var b: Int
        do { b = readByte(input, deadlineNanos) } while (b != 0xAA)

        var length = 0
        var shift = 0
        while (true) {
            b = readByte(input, deadlineNanos)
            length = length or ((b and 127) shl shift)
            if (b and 128 == 0) break
            shift += 7
            require(shift < 28) { "Invalid frame length varint" }
        }
        require(length in 7..4096) { "Invalid response frame length: $length" }

        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val available = awaitAvailable(input, deadlineNanos)
            val count = input.read(body, offset, minOf(length - offset, available))
            check(count > 0) { "Bluetooth disconnected during response frame" }
            offset += count
        }

        val packetOffset = if ((body[0].toInt() and 0x03) != 0) 3 else 2
        require(body.size >= packetOffset + 5) { "Response packet is too short" }
        val command = (body[packetOffset].toInt() and 255) or
            ((body[packetOffset + 1].toInt() and 255) shl 8)
        val sequence = body[packetOffset + 2].toInt() and 255
        val payloadSize = (body[packetOffset + 3].toInt() and 255) or
            ((body[packetOffset + 4].toInt() and 255) shl 8)
        require(payloadSize <= body.size - packetOffset - 5) { "Invalid response payload length" }
        return Frame(command, sequence, body.copyOfRange(packetOffset + 5, packetOffset + 5 + payloadSize))
    }

    fun response(
        input: InputStream,
        command: Int,
        expectedSequence: Int,
        onPush: (Int, ByteArray) -> Unit = { _, _ -> }
    ): ByteArray {
        val deadlineNanos = System.nanoTime() + RESPONSE_TIMEOUT_MS * 1_000_000L
        repeat(32) {
            val frame = readFrame(input, deadlineNanos)
            if (frame.command == (command or RESPONSE)) {
                check(frame.sequence == (expectedSequence and 255)) {
                    "Response sequence mismatch for 0x%04X: expected %d, received %d"
                        .format(command, expectedSequence and 255, frame.sequence)
                }
                return frame.payload
            }
            onPush(frame.command, frame.payload)
        }
        error("No matching response for command 0x%04X".format(command))
    }
}
