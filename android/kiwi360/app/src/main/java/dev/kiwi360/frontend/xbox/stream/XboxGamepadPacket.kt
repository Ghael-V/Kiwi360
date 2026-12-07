// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** One gamepad's state, in the protocol's terms. */
data class XboxGamepadState(
    val buttons: Int = 0, // bit flags: XboxButtons
    val leftTrigger: Float = 0f, // 0..1
    val rightTrigger: Float = 0f,
    val leftX: Float = 0f, // -1..1, +1 = right
    val leftY: Float = 0f, // -1..1, +1 = up
    val rightX: Float = 0f,
    val rightY: Float = 0f,
)

/** Button bits of the gamepad report, as the protocol defines them (bit 0 is unused). */
object XboxButtons {
    const val NEXUS = 0x0002 // guide
    const val MENU = 0x0004
    const val VIEW = 0x0008
    const val A = 0x0010
    const val B = 0x0020
    const val X = 0x0040
    const val Y = 0x0080
    const val DPAD_UP = 0x0100
    const val DPAD_DOWN = 0x0200
    const val DPAD_LEFT = 0x0400
    const val DPAD_RIGHT = 0x0800
    const val LEFT_SHOULDER = 0x1000
    const val RIGHT_SHOULDER = 0x2000
    const val LEFT_THUMB = 0x4000
    const val RIGHT_THUMB = 0x8000
}

/** Report type bits of the input channel header (u16). Only the ones this client uses. */
internal object XboxReportType {
    const val GAMEPAD = 2
    const val CLIENT_METADATA = 8
    const val SERVER_METADATA = 16
    const val VIBRATION = 128
}

/**
 * Reports of the `input` channel (protocol "1.0"), little-endian.
 *
 * Header, 14 bytes: u16 report type, u32 sequence, f64 timestamp in ms.
 * Gamepad block: u8 count, then 23 bytes per pad: u8 index, u16 buttons, i16 LX, LY, RX, RY
 * (±32767, Y up), u16 LT, RT (0..65535), u32 PhysicalPhysicality = 1 (LE), u32 VirtualPhysicality = 1
 * written big-endian, as the web client does.
 */
internal object XboxGamepadPacket {
    const val HEADER_BYTES = 14
    const val PAD_BYTES = 23

    /** ClientMetadata: the first report, sequence 0, with the number of touch points. */
    fun metadata(timestampMs: Double, maxTouchPoints: Int = 0): ByteArray =
        header(HEADER_BYTES + 1, XboxReportType.CLIENT_METADATA, 0, timestampMs)
            .put(maxTouchPoints.coerceIn(0, 10).toByte()).array()

    fun size(pads: Int): Int = HEADER_BYTES + if (pads == 0) 0 else 1 + PAD_BYTES * pads

    fun encode(states: Map<Int, XboxGamepadState>, sequence: Int, timestampMs: Double): ByteArray {
        require(states.size <= 4 && states.keys.all { it in 0..3 })
        val type = if (states.isEmpty()) 0 else XboxReportType.GAMEPAD
        val out = header(size(states.size), type, sequence, timestampMs)
        if (states.isNotEmpty()) {
            out.put(states.size.toByte())
            for (index in 0..3) {
                val state = states[index] ?: continue
                // The contract's Y is already +up, which is what the wire carries.
                out.put(index.toByte()).putShort(state.buttons.toShort())
                    .putShort(axis(state.leftX)).putShort(axis(state.leftY))
                    .putShort(axis(state.rightX)).putShort(axis(state.rightY))
                    .putShort(trigger(state.leftTrigger)).putShort(trigger(state.rightTrigger))
                out.putInt(1).order(ByteOrder.BIG_ENDIAN).putInt(1).order(ByteOrder.LITTLE_ENDIAN)
            }
        }
        return out.array()
    }

    private fun header(size: Int, type: Int, sequence: Int, time: Double): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(type.toShort()).putInt(sequence).putDouble(time)

    private fun axis(value: Float): Short =
        (if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f).times(32767).roundToInt().toShort()

    private fun trigger(value: Float): Short =
        (if (value.isFinite()) value.coerceIn(0f, 1f) else 0f).times(65535).toInt().toShort()
}

/** A vibration command from the server. Motor values are percentages (0..100). */
internal data class XboxRumbleCommand(
    val player: Int,
    val strong: Int, // left, low-frequency motor
    val weak: Int, // right, high-frequency motor
    val leftTrigger: Int,
    val rightTrigger: Int,
    val durationMs: Int,
    val delayMs: Int,
    val repeat: Int,
)

/** What the server sends on `input`: ServerMetadata (its input coordinate space) and Vibration. */
internal data class XboxInputReport(
    val width: Int? = null,
    val height: Int? = null,
    val rumble: XboxRumbleCommand? = null,
) {
    companion object {
        fun parse(data: ByteBuffer): XboxInputReport? {
            val bytes = data.slice().order(ByteOrder.LITTLE_ENDIAN)
            if (bytes.remaining() < 2) return null
            val type = bytes.short.toInt() and 0xffff
            // The official receiver gives metadata priority, even with other flags set.
            var width: Int? = null
            var height: Int? = null
            if (type and XboxReportType.SERVER_METADATA != 0) {
                if (bytes.remaining() < 8) return null
                val h = bytes.int
                val w = bytes.int
                if (w !in 1..16384 || h !in 1..16384) return null
                width = w
                height = h
            }
            var rumble: XboxRumbleCommand? = null
            if (type and XboxReportType.VIBRATION != 0) {
                if (bytes.remaining() < 11) return if (width != null) XboxInputReport(width, height) else null
                val kind = bytes.get().toInt() and 255 // 0 = four-motor rumble
                val player = bytes.get().toInt() and 255
                val motors = IntArray(4) { (bytes.get().toInt() and 255).coerceAtMost(100) }
                val duration = bytes.short.toInt() and 65535
                val delay = bytes.short.toInt() and 65535
                val repeat = bytes.get().toInt() and 255
                if (kind == 0 && player in 0..3) {
                    rumble = XboxRumbleCommand(player, motors[0], motors[1], motors[2], motors[3], duration, delay, repeat)
                }
            }
            return if (width != null || type and XboxReportType.VIBRATION != 0) XboxInputReport(width, height, rumble) else null
        }
    }
}
