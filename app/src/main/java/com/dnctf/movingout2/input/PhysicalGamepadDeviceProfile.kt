package com.dnctf.movingout2.input

import android.view.InputDevice
import android.view.MotionEvent

/** Device-specific axis layout resolved from advertised motion ranges (no value-based fallback). */
data class PhysicalGamepadAxisLayout(
    val leftX: Int = MotionEvent.AXIS_X,
    val leftY: Int = MotionEvent.AXIS_Y,
    val rightX: Int = MotionEvent.AXIS_RX,
    val rightY: Int = MotionEvent.AXIS_RY,
    val leftTrigger: Int = MotionEvent.AXIS_LTRIGGER,
    val rightTrigger: Int = MotionEvent.AXIS_RTRIGGER,
    val hatX: Int = MotionEvent.AXIS_HAT_X,
    val hatY: Int = MotionEvent.AXIS_HAT_Y
) {
    companion object {
        fun resolve(axes: Set<Int>): PhysicalGamepadAxisLayout {
            // Select a complete stick pair when available. Avoid mixing RX with RZ
            // (or Z with RY) on partially advertised/vendor-specific devices.
            val standardRight = MotionEvent.AXIS_RX in axes && MotionEvent.AXIS_RY in axes
            val legacyRight = MotionEvent.AXIS_Z in axes && MotionEvent.AXIS_RZ in axes
            // Prefer a complete advertised pair. If neither pair is complete, or metadata is
            // unavailable, keep Android's standard RX/RY mapping rather than guessing Z/RZ.
            val useLegacy = !standardRight && legacyRight
            val rightX = if (useLegacy) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX
            val rightY = if (useLegacy) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY

            // Trigger axes are independent controls, unlike a 2D stick pair. Resolve
            // each side independently so hybrid vendor layouts (LTRIGGER + GAS, etc.)
            // do not silently drop an advertised trigger.
            val leftTrigger = when {
                MotionEvent.AXIS_LTRIGGER in axes -> MotionEvent.AXIS_LTRIGGER
                MotionEvent.AXIS_BRAKE in axes -> MotionEvent.AXIS_BRAKE
                else -> MotionEvent.AXIS_LTRIGGER
            }
            val rightTrigger = when {
                MotionEvent.AXIS_RTRIGGER in axes -> MotionEvent.AXIS_RTRIGGER
                MotionEvent.AXIS_GAS in axes -> MotionEvent.AXIS_GAS
                else -> MotionEvent.AXIS_RTRIGGER
            }

            return PhysicalGamepadAxisLayout(
                rightX = rightX,
                rightY = rightY,
                leftTrigger = leftTrigger,
                rightTrigger = rightTrigger
            )
        }
        fun fromDevice(device: InputDevice): PhysicalGamepadDeviceProfile {
            val axes = device.motionRanges.map { it.axis }.toSet()
            return PhysicalGamepadDeviceProfile(device.id, device.name, device.descriptor, resolve(axes))
        }
    }
}

/**
 * Matches complete Android input sources rather than shared source-class bits.
 * A keyboard also carries SOURCE_CLASS_BUTTON, so a non-zero bitwise intersection
 * with SOURCE_GAMEPAD is not sufficient to identify a game controller. D-pad-only devices are
 * also accepted using their complete SOURCE_DPAD mask.
 */
internal fun isGameControllerSource(sources: Int): Boolean =
    (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
        (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
        (sources and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD

data class PhysicalGamepadDeviceProfile(
    val deviceId: Int,
    val name: String,
    val descriptor: String,
    val axes: PhysicalGamepadAxisLayout
)
