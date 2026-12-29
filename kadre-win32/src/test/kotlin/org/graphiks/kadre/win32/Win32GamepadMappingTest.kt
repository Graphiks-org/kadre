package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton

class Win32GamepadMappingTest {
    @Test
    fun fullStandardPadMapsSixteenButtonsAndSixAxesWithNeutralValues() {
        val controls = assertNotNull(Win32GamepadMapping.map(fakeWin32Gamepad()))

        assertEquals(16, controls.buttons.size)
        assertEquals(6, controls.axes.size)
        assertEquals(
            GamepadButton.entries.filterNot { it == GamepadButton.HOME }.toSet(),
            controls.buttons.keys,
        )
        assertEquals(GamepadAxis.entries.toSet(), controls.axes.keys)
        assertTrue(controls.buttons.values.all { !it })
        assertTrue(controls.axes.values.all { it == 0.0 })
        assertFalse(GamepadButton.HOME in controls.buttons)
    }

    @Test
    fun digitalButtonsUseTheStandardXInputBits() {
        val bindings = listOf(
            GamepadButton.DPAD_UP to 0x0001,
            GamepadButton.DPAD_DOWN to 0x0002,
            GamepadButton.DPAD_LEFT to 0x0004,
            GamepadButton.DPAD_RIGHT to 0x0008,
            GamepadButton.START to 0x0010,
            GamepadButton.SELECT to 0x0020,
            GamepadButton.LEFT_STICK to 0x0040,
            GamepadButton.RIGHT_STICK to 0x0080,
            GamepadButton.LEFT_BUMPER to 0x0100,
            GamepadButton.RIGHT_BUMPER to 0x0200,
            GamepadButton.SOUTH to 0x1000,
            GamepadButton.EAST to 0x2000,
            GamepadButton.WEST to 0x4000,
            GamepadButton.NORTH to 0x8000,
        )
        for ((button, mask) in bindings) {
            val controls = assertNotNull(
                Win32GamepadMapping.map(
                    fakeWin32Gamepad(state = fakeWin32State(buttons = mask)),
                ),
            )
            assertTrue(controls.buttons.getValue(button), "button=$button mask=0x${mask.toString(16)}")
        }
    }

    @Test
    fun triggerButtonsUseThePlatformThresholdWhileAxesKeepAnalogValues() {
        val controls = assertNotNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(
                    state = fakeWin32State(leftTrigger = 30, rightTrigger = 31),
                ),
            ),
        )

        assertFalse(controls.buttons.getValue(GamepadButton.LEFT_TRIGGER))
        assertTrue(controls.buttons.getValue(GamepadButton.RIGHT_TRIGGER))
        assertEquals(30 / 255.0, controls.axes.getValue(GamepadAxis.LEFT_TRIGGER), 1e-12)
        assertEquals(31 / 255.0, controls.axes.getValue(GamepadAxis.RIGHT_TRIGGER), 1e-12)

        val full = assertNotNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(state = fakeWin32State(leftTrigger = 255)),
            ),
        )
        assertTrue(full.buttons.getValue(GamepadButton.LEFT_TRIGGER))
        assertEquals(1.0, full.axes.getValue(GamepadAxis.LEFT_TRIGGER), 1e-12)
    }

    @Test
    fun stickNormalizationUsesEndpointsStrictDeadzonesAndPositiveY() {
        val controls = assertNotNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(
                    state = fakeWin32State(
                        thumbLX = 32_767,
                        thumbLY = -32_768,
                        thumbRX = 7_848,
                        thumbRY = 8_689,
                    ),
                ),
            ),
        )

        assertEquals(1.0, controls.axes.getValue(GamepadAxis.LEFT_STICK_X), 1e-12)
        assertEquals(-1.0, controls.axes.getValue(GamepadAxis.LEFT_STICK_Y), 1e-12)
        assertEquals(0.0, controls.axes.getValue(GamepadAxis.RIGHT_STICK_X), 1e-12)
        assertEquals(8_689 / 32_767.0, controls.axes.getValue(GamepadAxis.RIGHT_STICK_Y), 1e-12)

        val boundaries = assertNotNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(
                    state = fakeWin32State(
                        thumbLX = 7_849,
                        thumbLY = -7_849,
                        thumbRX = 8_688,
                        thumbRY = -8_688,
                    ),
                ),
            ),
        )
        assertEquals(7_849 / 32_767.0, boundaries.axes.getValue(GamepadAxis.LEFT_STICK_X), 1e-12)
        assertEquals(-7_849 / 32_768.0, boundaries.axes.getValue(GamepadAxis.LEFT_STICK_Y), 1e-12)
        assertEquals(0.0, boundaries.axes.getValue(GamepadAxis.RIGHT_STICK_X), 1e-12)
        assertEquals(0.0, boundaries.axes.getValue(GamepadAxis.RIGHT_STICK_Y), 1e-12)
    }

    @Test
    fun capabilitiesLimitRecognizedControlsInsteadOfInflatingCounts() {
        val controls = assertNotNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(
                    state = fakeWin32State(
                        buttons = 0xFFFF,
                        leftTrigger = 255,
                        rightTrigger = 255,
                        thumbLX = 32_767,
                        thumbLY = 32_767,
                        thumbRX = 32_767,
                        thumbRY = 32_767,
                    ),
                    capabilities = fakeWin32Capabilities(
                        buttons = 0x1000,
                        leftTrigger = 0,
                        rightTrigger = 0,
                        thumbLX = 0x7FFF,
                        thumbLY = 0,
                        thumbRX = 0,
                        thumbRY = 0,
                    ),
                ),
            ),
        )

        assertEquals(setOf(GamepadButton.SOUTH), controls.buttons.keys)
        assertEquals(setOf(GamepadAxis.LEFT_STICK_X), controls.axes.keys)
        assertTrue(controls.buttons.getValue(GamepadButton.SOUTH))
        assertEquals(1.0, controls.axes.getValue(GamepadAxis.LEFT_STICK_X), 1e-12)
    }

    @Test
    fun nonStandardOrInvalidCapabilitiesAreNotInventedAsStandardPads() {
        assertNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(capabilities = fakeWin32Capabilities(type = 0, subType = 0)),
            ),
        )
        assertNull(
            Win32GamepadMapping.map(
                fakeWin32Gamepad(capabilities = fakeWin32Capabilities(subType = 2)),
            ),
        )
    }
}
