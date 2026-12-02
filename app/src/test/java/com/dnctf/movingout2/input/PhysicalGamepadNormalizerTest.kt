package com.dnctf.movingout2.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class PhysicalGamepadNormalizerTest {
    @Test fun nonFiniteDeadzoneUsesSafeDefault() {
        val expected = PhysicalGamepadNormalizer.normalizeStick(.5f, .1f, .12f)
        val actual = PhysicalGamepadNormalizer.normalizeStick(.5f, .1f, Float.NaN)
        assertEquals(expected.x, actual.x, 0f)
        assertEquals(expected.y, actual.y, 0f)
    }

    @Test fun stickUsesRadialDeadzoneAndClampsMagnitude() {
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeStick(.05f, .05f).x, .00001f)
        assertEquals(1f, PhysicalGamepadNormalizer.normalizeStick(2f, 0f).x, .00001f)
        val diagonal = PhysicalGamepadNormalizer.normalizeStick(1f, 1f)
        assertEquals(0.7071067f, diagonal.x, .0001f)
        assertEquals(0.7071067f, diagonal.y, .0001f)
    }
    @Test fun triggerRangesAndNonFiniteSamplesAreSafe() {
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeTrigger(-1f), 0f)
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeTrigger(0f), 0f)
        assertEquals(.5f, PhysicalGamepadNormalizer.normalizeTriggerInRange(0f, -1f, 1f), 0f)
        assertEquals(.5f, PhysicalGamepadNormalizer.normalizeTrigger(.5f), 0f)
        assertEquals(1f, PhysicalGamepadNormalizer.normalizeTrigger(1f), 0f)
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeTrigger(Float.NaN), 0f)
        assertEquals(1f, PhysicalGamepadNormalizer.normalizeTrigger(2f), 0f)
    }
    @Test fun hatProducesIndependentDirections() {
        assertEquals(setOf(ControllerButton.LEFT, ControllerButton.UP), PhysicalGamepadNormalizer.hatButtons(-1f, -1f))
        assertTrue(PhysicalGamepadNormalizer.hatButtons(0f, 0f).isEmpty())
    }
    @Test fun nonFiniteHatAxesAreNeutral() {
        assertTrue(PhysicalGamepadNormalizer.hatButtons(Float.NaN, Float.POSITIVE_INFINITY).isEmpty())
        assertTrue(PhysicalGamepadNormalizer.hatButtons(Float.NEGATIVE_INFINITY, Float.NaN).isEmpty())
    }
    @Test fun advertisedAxisRangesNormalizeCenteredValuesAndAsymmetricEndpoints() {
        assertEquals(-1f, PhysicalGamepadNormalizer.normalizeAxisInRange(-32768f, -32768f, 32767f), 0f)
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeAxisInRange(0f, -32768f, 32767f), 0f)
        assertEquals(1f, PhysicalGamepadNormalizer.normalizeAxisInRange(32767f, -32768f, 32767f), 0f)
        assertEquals(-1f, PhysicalGamepadNormalizer.normalizeAxisInRange(0f, 0f, 255f), 0f)
        assertEquals(1f, PhysicalGamepadNormalizer.normalizeAxisInRange(255f, 0f, 255f), 0f)
        assertEquals(0f, PhysicalGamepadNormalizer.normalizeAxisInRange(Float.NaN, -1f, 1f), 0f)
    }
    @Test fun axisLayoutUsesAdvertisedAxesAndFallbacks() {
        val standard = PhysicalGamepadAxisLayout.resolve(setOf(MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER))
        assertEquals(MotionEvent.AXIS_RX, standard.rightX); assertEquals(MotionEvent.AXIS_RY, standard.rightY)
        assertEquals(MotionEvent.AXIS_LTRIGGER, standard.leftTrigger); assertEquals(MotionEvent.AXIS_RTRIGGER, standard.rightTrigger)
        val fallback = PhysicalGamepadAxisLayout.resolve(setOf(MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS))
        assertEquals(MotionEvent.AXIS_Z, fallback.rightX); assertEquals(MotionEvent.AXIS_RZ, fallback.rightY)
        assertEquals(MotionEvent.AXIS_BRAKE, fallback.leftTrigger); assertEquals(MotionEvent.AXIS_GAS, fallback.rightTrigger)
    }
    @Test fun missingMotionRangeMetadataDefaultsToAndroidStandardRightStickPair() {
        val layout = PhysicalGamepadAxisLayout.resolve(emptySet())
        assertEquals(MotionEvent.AXIS_RX, layout.rightX)
        assertEquals(MotionEvent.AXIS_RY, layout.rightY)
        assertEquals(MotionEvent.AXIS_LTRIGGER, layout.leftTrigger)
        assertEquals(MotionEvent.AXIS_RTRIGGER, layout.rightTrigger)
    }

    @Test fun completeStandardPairWinsWhenBothLayoutsAreAdvertised() {
        val layout = PhysicalGamepadAxisLayout.resolve(
            setOf(MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)
        )
        assertEquals(MotionEvent.AXIS_RX, layout.rightX)
        assertEquals(MotionEvent.AXIS_RY, layout.rightY)
    }

    @Test fun unadvertisedTriggersDefaultToAndroidStandardAxesWhenOtherAxesExist() {
        val layout = PhysicalGamepadAxisLayout.resolve(
            setOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        )
        assertEquals(MotionEvent.AXIS_LTRIGGER, layout.leftTrigger)
        assertEquals(MotionEvent.AXIS_RTRIGGER, layout.rightTrigger)
    }

    @Test fun hybridTriggerAxesAreResolvedIndependently() {
        val leftStandardRightLegacy = PhysicalGamepadAxisLayout.resolve(
            setOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_GAS)
        )
        assertEquals(MotionEvent.AXIS_LTRIGGER, leftStandardRightLegacy.leftTrigger)
        assertEquals(MotionEvent.AXIS_GAS, leftStandardRightLegacy.rightTrigger)

        val leftLegacyRightStandard = PhysicalGamepadAxisLayout.resolve(
            setOf(MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_RTRIGGER)
        )
        assertEquals(MotionEvent.AXIS_BRAKE, leftLegacyRightStandard.leftTrigger)
        assertEquals(MotionEvent.AXIS_RTRIGGER, leftLegacyRightStandard.rightTrigger)
    }
    @Test fun incompleteRightStickAxesNeverMixStandardAndLegacyPairs() {
        val rxAndRz = PhysicalGamepadAxisLayout.resolve(setOf(MotionEvent.AXIS_RX, MotionEvent.AXIS_RZ))
        assertEquals(MotionEvent.AXIS_RX, rxAndRz.rightX)
        assertEquals(MotionEvent.AXIS_RY, rxAndRz.rightY)
        val zAndRy = PhysicalGamepadAxisLayout.resolve(setOf(MotionEvent.AXIS_Z, MotionEvent.AXIS_RY))
        assertEquals(MotionEvent.AXIS_RX, zAndRy.rightX)
        assertEquals(MotionEvent.AXIS_RY, zAndRy.rightY)
        val legacyPair = PhysicalGamepadAxisLayout.resolve(setOf(MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ))
        assertEquals(MotionEvent.AXIS_Z, legacyPair.rightX)
        assertEquals(MotionEvent.AXIS_RZ, legacyPair.rightY)
    }
    @Test fun vendorHatRangesAreNormalizedBeforeDirectionMapping() {
        val normalizedRight = PhysicalGamepadNormalizer.normalizeAxisInRange(1f, 0f, 1f)
        val normalizedUp = PhysicalGamepadNormalizer.normalizeAxisInRange(0f, 0f, 1f)
        assertEquals(
            setOf(ControllerButton.RIGHT, ControllerButton.UP),
            PhysicalGamepadNormalizer.hatButtons(normalizedRight, normalizedUp)
        )
    }
    @Test fun sourceMatcherRejectsKeyboardAndTouchButAcceptsGamepadAndJoystick() {
        // SOURCE_KEYBOARD shares SOURCE_CLASS_BUTTON with SOURCE_GAMEPAD.
        // The complete source mask must be matched to avoid false discovery.
        assertFalse(isGameControllerSource(InputDevice.SOURCE_KEYBOARD))
        assertFalse(isGameControllerSource(InputDevice.SOURCE_TOUCHSCREEN))
        assertTrue(isGameControllerSource(InputDevice.SOURCE_GAMEPAD))
        assertTrue(isGameControllerSource(InputDevice.SOURCE_JOYSTICK))
        assertTrue(isGameControllerSource(InputDevice.SOURCE_DPAD))
        assertTrue(isGameControllerSource(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK))
    }

    @Test fun standardAndroidButtonsMapToCanonicalButtons() {
        assertEquals(ControllerButton.A, GamepadKeyMapping.mapKeyCode(KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(ControllerButton.RB, GamepadKeyMapping.mapKeyCode(KeyEvent.KEYCODE_BUTTON_R1))
        assertEquals(ControllerButton.UP, GamepadKeyMapping.mapKeyCode(KeyEvent.KEYCODE_DPAD_UP))
        assertNull(GamepadKeyMapping.mapKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
    }
    @Test fun resetClearsAllAxesAndButtons() {
        val n = PhysicalGamepadNormalizer()
        n.update(1f, 0f, 0f, -1f, 1f, .8f, setOf(ControllerButton.A))
        val s = n.reset()
        assertEquals(0f, s.lx, 0f); assertEquals(0f, s.ry, 0f)
        assertEquals(0f, s.lt, 0f); assertTrue(s.buttons.isEmpty())
    }
}
