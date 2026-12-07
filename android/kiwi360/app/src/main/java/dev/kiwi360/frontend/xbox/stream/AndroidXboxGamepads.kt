// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Maps Android KeyEvent/MotionEvent from game controllers to XboxGamepadState, per device.
 *
 * Each physical device gets the first free slot (0..3) on its first input and keeps it until it is
 * removed ([onInputDeviceRemoved]); input from different devices is never merged. Buttons can come
 * as keys or as hat axes; both are tracked per device and combined. No deadzone is added: the left
 * stick honours the device's own flat range, everything else goes out raw.
 *
 * Main thread only.
 */
class AndroidXboxGamepads(
    private val onChange: (index: Int, state: XboxGamepadState) -> Unit,
    private val onConnected: (index: Int, connected: Boolean) -> Unit,
) {
    private val devices = mutableMapOf<Int, Int>() // deviceId -> slot
    private val states = Array(4) { XboxGamepadState() }
    private val keys = Array(4) { mutableMapOf<Pair<Int, Int>, Int>() } // (deviceId, keyCode) -> mask
    private val keyMasks = IntArray(4)
    private val hatMasks = IntArray(4)

    /** True if consumed. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        // A virtual device (id -1) counts only when it says it is a gamepad: key mappers inject so.
        if (!isController(event.source, event.device)) return false
        if (event.deviceId < 0 && !supportsGamepad(event.source)) return false
        val mask = button(event.keyCode)
        val down = event.action == KeyEvent.ACTION_DOWN
        if (mask == 0 || (!down && event.action != KeyEvent.ACTION_UP)) return false
        if (down && event.repeatCount > 0) return true
        if (down && event.isCanceled) return true
        // A release from a device without a slot must not take one.
        val slot = slot(event.deviceId, register = down) ?: return true
        val pressed = keys[slot]
        val key = event.deviceId to event.keyCode
        val changed = if (down) pressed.put(key, mask) != mask else pressed.remove(key) != null
        if (!changed) return true
        keyMasks[slot] = pressed.values.fold(0, Int::or)
        publish(slot, states[slot].copy(buttons = keyMasks[slot] or hatMasks[slot]))
        return true
    }

    /** True if consumed. */
    fun onMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.action != MotionEvent.ACTION_MOVE) return false
        if (event.deviceId < 0) return false
        val device = event.device
        fun range(axis: Int): AxisRange? = device?.getMotionRange(axis, event.source)?.let { AxisRange(it.min, it.max, it.flat) }
        fun stick(axis: Int, hardwareDeadzone: Boolean = false) =
            ControllerAxes.stick(event.getAxisValue(axis), range(axis), hardwareDeadzone)
        fun trigger(primary: Int, fallback: Int) = maxOf(
            ControllerAxes.trigger(event.getAxisValue(primary), range(primary)),
            ControllerAxes.trigger(event.getAxisValue(fallback), range(fallback)),
        )
        var hat = 0
        val hatX = stick(MotionEvent.AXIS_HAT_X)
        val hatY = stick(MotionEvent.AXIS_HAT_Y)
        if (hatY < -0.5f) hat = hat or XboxButtons.DPAD_UP
        if (hatY > 0.5f) hat = hat or XboxButtons.DPAD_DOWN
        if (hatX < -0.5f) hat = hat or XboxButtons.DPAD_LEFT
        if (hatX > 0.5f) hat = hat or XboxButtons.DPAD_RIGHT
        // Some controllers put the right stick on RX/RY instead of Z/RZ.
        val rightXAxis = if (range(MotionEvent.AXIS_Z) == null && range(MotionEvent.AXIS_RX) != null) MotionEvent.AXIS_RX else MotionEvent.AXIS_Z
        val rightYAxis = if (range(MotionEvent.AXIS_RZ) == null && range(MotionEvent.AXIS_RY) != null) MotionEvent.AXIS_RY else MotionEvent.AXIS_RZ
        val slot = slot(event.deviceId, register = true) ?: return true
        hatMasks[slot] = hat
        publish(
            slot,
            XboxGamepadState(
                buttons = keyMasks[slot] or hat,
                leftTrigger = trigger(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE),
                rightTrigger = trigger(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS),
                // Android's Y grows downwards; the protocol's grows upwards.
                leftX = stick(MotionEvent.AXIS_X, true),
                leftY = up(stick(MotionEvent.AXIS_Y, true)),
                rightX = stick(rightXAxis),
                rightY = up(stick(rightYAxis)),
            ),
        )
        return true
    }

    /** Releases every control; devices keep their slots. */
    fun reset() {
        for (slot in states.indices) {
            keys[slot].clear()
            keyMasks[slot] = 0
            hatMasks[slot] = 0
            if (slot in devices.values) publish(slot, XboxGamepadState()) else states[slot] = XboxGamepadState()
        }
    }

    /** From an InputManager.InputDeviceListener: frees the device's slot. */
    fun onInputDeviceRemoved(deviceId: Int) {
        val slot = devices.remove(deviceId) ?: return
        resetSlot(slot)
        onConnected(slot, false)
    }

    /** The Android device id in [index], for rumble. */
    fun deviceIdFor(index: Int): Int? = devices.entries.firstOrNull { it.value == index }?.key

    private fun slot(deviceId: Int, register: Boolean): Int? {
        devices[deviceId]?.let { return it }
        if (!register) return null
        val free = (0 until 4).firstOrNull { it !in devices.values } ?: return null
        devices[deviceId] = free
        // An unassigned slot may hold stale state from a previous device.
        resetSlot(free)
        onConnected(free, true)
        return free
    }

    private fun resetSlot(slot: Int) {
        states[slot] = XboxGamepadState()
        keys[slot].clear()
        keyMasks[slot] = 0
        hatMasks[slot] = 0
    }

    private fun publish(slot: Int, state: XboxGamepadState) {
        if (states[slot] == state) return
        states[slot] = state
        onChange(slot, state)
    }

    private class AxisRange(val min: Float, val max: Float, val flat: Float)

    /** Axis ranges as InputDevice reports them; flat is ignored for the right stick and triggers. */
    private object ControllerAxes {
        fun stick(raw: Float, range: AxisRange?, useHardwareDeadzone: Boolean): Float {
            if (!raw.isFinite()) return 0f
            val min = range?.min ?: -1f
            val max = range?.max ?: 1f
            if (!min.isFinite() || !max.isFinite() || min >= max) return raw.coerceIn(-1f, 1f)
            val center = if (min < 0 && max > 0) 0f else (min + max) / 2
            if (useHardwareDeadzone && kotlin.math.abs(raw - center) <= (range?.flat ?: 0f).coerceAtLeast(0f)) return 0f
            val span = if (raw >= center) max - center else center - min
            // "+ 0f" turns -0f into 0f.
            return if (span > 0) ((raw - center) / span).coerceIn(-1f, 1f) + 0f else 0f
        }

        fun trigger(raw: Float, range: AxisRange?): Float {
            if (!raw.isFinite()) return 0f
            val min = range?.min ?: 0f
            val max = range?.max ?: 1f
            if (!min.isFinite() || !max.isFinite() || min >= max) return raw.coerceIn(0f, 1f)
            return ((raw - min) / (max - min)).coerceIn(0f, 1f)
        }
    }

    private companion object {
        /** Negates without producing -0f, which would make equal states compare different. */
        fun up(value: Float): Float = if (value == 0f) 0f else -value

        fun supportsGamepad(source: Int): Boolean =
            source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK

        fun isController(source: Int, device: InputDevice?): Boolean =
            supportsGamepad(source) || (device != null && !device.isVirtual && supportsGamepad(device.sources))

        fun button(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_MODE -> XboxButtons.NEXUS
            KeyEvent.KEYCODE_BUTTON_START -> XboxButtons.MENU
            KeyEvent.KEYCODE_BUTTON_SELECT -> XboxButtons.VIEW
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> XboxButtons.A
            KeyEvent.KEYCODE_BUTTON_B -> XboxButtons.B
            KeyEvent.KEYCODE_BUTTON_X -> XboxButtons.X
            KeyEvent.KEYCODE_BUTTON_Y -> XboxButtons.Y
            KeyEvent.KEYCODE_DPAD_UP -> XboxButtons.DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> XboxButtons.DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> XboxButtons.DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> XboxButtons.DPAD_RIGHT
            KeyEvent.KEYCODE_BUTTON_L1 -> XboxButtons.LEFT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_R1 -> XboxButtons.RIGHT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_THUMBL -> XboxButtons.LEFT_THUMB
            KeyEvent.KEYCODE_BUTTON_THUMBR -> XboxButtons.RIGHT_THUMB
            else -> 0
        }
    }
}
