package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton

/**
 * The pure standard-control mapping table. Native names below are the actual GameController
 * framework element names that production resolves from the kffi `GCInput*` constants; the mapper
 * itself never sees invented literals.
 */
class AppKitGamepadMappingTest {

    private val mapping = AppKitGamepadMapping(STANDARD_NAMES)

    @Test
    fun faceButtonsMapToPositionVocabulary() {
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.SOUTH, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true)),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.EAST, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button B"), value = 1.0f, pressed = true)),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.WEST, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button X"), value = 1.0f, pressed = true)),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.NORTH, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button Y"), value = 1.0f, pressed = true)),
        )
    }

    @Test
    fun releasedFaceButtonMapsToReleasedSample() {
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.SOUTH, false))),
            mapping.map(AppKitNativeInput.Button(setOf("Button A"), value = 0.0f, pressed = false)),
        )
    }

    @Test
    fun shouldersMapToBumpers() {
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.LEFT_BUMPER, true))),
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Shoulder"), value = 1.0f, pressed = true),
            ),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.RIGHT_BUMPER, true))),
            mapping.map(
                AppKitNativeInput.Button(setOf("Right Shoulder"), value = 1.0f, pressed = true),
            ),
        )
    }

    @Test
    fun stickClicksMapToStickButtons() {
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.LEFT_STICK, true))),
            mapping.map(
                AppKitNativeInput.Button(
                    setOf("Left Thumbstick Button"),
                    value = 1.0f,
                    pressed = true,
                ),
            ),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.RIGHT_STICK, true))),
            mapping.map(
                AppKitNativeInput.Button(
                    setOf("Right Thumbstick Button"),
                    value = 1.0f,
                    pressed = true,
                ),
            ),
        )
    }

    @Test
    fun triggersMapToBothDigitalButtonAndAnalogAxis() {
        assertEquals(
            AppKitInputMapping(
                buttons = listOf(AppKitButtonSample(GamepadButton.LEFT_TRIGGER, true)),
                axes = listOf(AppKitAxisSample(GamepadAxis.LEFT_TRIGGER, 0.7f.toDouble())),
            ),
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Trigger"), value = 0.7f, pressed = true),
            ),
        )
        assertEquals(
            AppKitInputMapping(
                buttons = listOf(AppKitButtonSample(GamepadButton.RIGHT_TRIGGER, false)),
                axes = listOf(AppKitAxisSample(GamepadAxis.RIGHT_TRIGGER, 0.0)),
            ),
            mapping.map(
                AppKitNativeInput.Button(setOf("Right Trigger"), value = 0.0f, pressed = false),
            ),
        )
    }

    @Test
    fun triggerAxisIsClampedToContractRange() {
        assertEquals(
            listOf(AppKitAxisSample(GamepadAxis.LEFT_TRIGGER, 1.0)),
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Trigger"), value = 1.4f, pressed = true),
            )?.axes,
        )
        assertEquals(
            listOf(AppKitAxisSample(GamepadAxis.LEFT_TRIGGER, 0.0)),
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Trigger"), value = -0.2f, pressed = false),
            )?.axes,
        )
    }

    @Test
    fun menuOptionsHomeMapToStartSelectHome() {
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.START, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button Menu"), value = 1.0f, pressed = true)),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.SELECT, true))),
            mapping.map(
                AppKitNativeInput.Button(setOf("Button Options"), value = 1.0f, pressed = true),
            ),
        )
        assertEquals(
            AppKitInputMapping(buttons = listOf(AppKitButtonSample(GamepadButton.HOME, true))),
            mapping.map(AppKitNativeInput.Button(setOf("Button Home"), value = 1.0f, pressed = true)),
        )
    }

    @Test
    fun directionPadMapsToFourDigitalButtonsWithSignConventions() {
        assertEquals(
            dpadMapping(up = true, down = false, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = 1.0f)),
        )
        assertEquals(
            dpadMapping(up = false, down = true, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = -1.0f)),
        )
        assertEquals(
            dpadMapping(up = false, down = false, left = true, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = -1.0f, y = 0.0f)),
        )
        assertEquals(
            dpadMapping(up = false, down = false, left = false, right = true),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 1.0f, y = 0.0f)),
        )
    }

    @Test
    fun directionPadDiagonalAndNeutralStates() {
        assertEquals(
            dpadMapping(up = true, down = false, left = false, right = true),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.6f, y = 0.6f)),
        )
        assertEquals(
            dpadMapping(up = false, down = false, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = 0.0f)),
        )
    }

    @Test
    fun directionPadPressThresholdIsPointFive() {
        assertEquals(
            dpadMapping(up = true, down = false, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = 0.5f)),
        )
        assertEquals(
            dpadMapping(up = false, down = false, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = 0.49f)),
        )
        assertEquals(
            dpadMapping(up = false, down = true, left = false, right = false),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = -0.5f)),
        )
    }

    @Test
    fun thumbsticksMapToFourAxesWithYPositiveUp() {
        assertEquals(
            AppKitInputMapping(
                axes = listOf(
                    AppKitAxisSample(GamepadAxis.LEFT_STICK_X, 0.5),
                    AppKitAxisSample(GamepadAxis.LEFT_STICK_Y, -0.25),
                ),
            ),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.5f, y = -0.25f)),
        )
        assertEquals(
            AppKitInputMapping(
                axes = listOf(
                    AppKitAxisSample(GamepadAxis.RIGHT_STICK_X, -1.0),
                    AppKitAxisSample(GamepadAxis.RIGHT_STICK_Y, 1.0),
                ),
            ),
            mapping.map(AppKitNativeInput.DirectionPad(setOf("Right Thumbstick"), x = -1.0f, y = 1.0f)),
        )
    }

    @Test
    fun stickAxesAreClampedToContractRange() {
        assertEquals(
            listOf(
                AppKitAxisSample(GamepadAxis.LEFT_STICK_X, 1.0),
                AppKitAxisSample(GamepadAxis.LEFT_STICK_Y, -1.0),
            ),
            mapping.map(
                AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 1.7f, y = -1.7f),
            )?.axes,
        )
    }

    @Test
    fun neutralThumbstickMapsToNeutralAxes() {
        assertEquals(
            listOf(
                AppKitAxisSample(GamepadAxis.LEFT_STICK_X, 0.0),
                AppKitAxisSample(GamepadAxis.LEFT_STICK_Y, 0.0),
            ),
            mapping.map(
                AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.0f, y = 0.0f),
            )?.axes,
        )
    }

    @Test
    fun unknownInputsAreIgnored() {
        assertNull(mapping.map(AppKitNativeInput.Button(setOf("Mystery Button"), 1.0f, true)))
        assertNull(mapping.map(AppKitNativeInput.Axis(setOf("Mystery Axis"), 0.5f)))
        assertNull(mapping.map(AppKitNativeInput.DirectionPad(setOf("Mystery Pad"), 0.0f, 0.0f)))
        assertNull(mapping.map(AppKitNativeInput.Button(emptySet(), 1.0f, true)))
    }

    @Test
    fun otherInputsAreIgnoredEvenWithKnownNames() {
        assertNull(mapping.map(AppKitNativeInput.Other(setOf("Button A"), analog = false)))
        assertNull(mapping.map(AppKitNativeInput.Other(setOf("Left Thumbstick"), analog = true)))
    }

    @Test
    fun ambiguousInputsSpanningControlsAreIgnored() {
        assertNull(
            mapping.map(AppKitNativeInput.Button(setOf("Button A", "Button B"), 1.0f, true)),
        )
        assertNull(
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Shoulder", "Left Trigger"), 1.0f, true),
            ),
        )
    }

    @Test
    fun inputsWithAnUnknownAliasAreIgnored() {
        assertNull(
            mapping.map(AppKitNativeInput.Button(setOf("Button A", "Mystery"), 1.0f, true)),
        )
    }

    @Test
    fun kindMismatchesAreIgnored() {
        assertNull(mapping.map(AppKitNativeInput.Axis(setOf("Button A"), 1.0f)))
        assertNull(mapping.map(AppKitNativeInput.DirectionPad(setOf("Button A"), 0.0f, 1.0f)))
        assertNull(mapping.map(AppKitNativeInput.Button(setOf("Direction Pad"), 1.0f, true)))
        assertNull(mapping.map(AppKitNativeInput.Button(setOf("Left Thumbstick"), 1.0f, true)))
        assertNull(mapping.map(AppKitNativeInput.Axis(setOf("Left Trigger"), 0.5f)))
        assertNull(mapping.map(AppKitNativeInput.DirectionPad(setOf("Left Trigger"), 0.0f, 0.5f)))
    }

    @Test
    fun nonFiniteValuesAreIgnored() {
        assertNull(
            mapping.map(
                AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = Float.NaN, y = 0.0f),
            ),
        )
        assertNull(
            mapping.map(
                AppKitNativeInput.DirectionPad(
                    setOf("Left Thumbstick"),
                    x = Float.POSITIVE_INFINITY,
                    y = 0.0f,
                ),
            ),
        )
        assertNull(
            mapping.map(AppKitNativeInput.Button(setOf("Left Trigger"), value = Float.NaN, pressed = true)),
        )
        assertNull(
            mapping.map(
                AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = Float.NaN),
            ),
        )
    }

    @Test
    fun nonFiniteDigitalButtonValuesAreIgnored() {
        assertNull(mapping.map(AppKitNativeInput.Button(setOf("Button A"), value = Float.NaN, pressed = true)))
        assertNull(
            mapping.map(
                AppKitNativeInput.Button(setOf("Button A"), value = Float.POSITIVE_INFINITY, pressed = true),
            ),
        )
        assertNull(
            mapping.map(
                AppKitNativeInput.Button(setOf("Left Shoulder"), value = Float.NEGATIVE_INFINITY, pressed = false),
            ),
        )
        assertNull(
            mapping.map(AppKitNativeInput.Button(setOf("Button Home"), value = Float.NaN, pressed = false)),
        )
    }

    @Test
    fun aNameBoundToTwoControlsIsAmbiguous() {
        val colliding = AppKitGamepadMapping(
            STANDARD_NAMES + (AppKitNativeControlName.BUTTON_OPTIONS to "Button Menu"),
        )
        assertNull(colliding.map(AppKitNativeInput.Button(setOf("Button Menu"), 1.0f, true)))
    }

    private fun dpadMapping(
        up: Boolean,
        down: Boolean,
        left: Boolean,
        right: Boolean,
    ): AppKitInputMapping = AppKitInputMapping(
        buttons = listOf(
            AppKitButtonSample(GamepadButton.DPAD_UP, up),
            AppKitButtonSample(GamepadButton.DPAD_DOWN, down),
            AppKitButtonSample(GamepadButton.DPAD_LEFT, left),
            AppKitButtonSample(GamepadButton.DPAD_RIGHT, right),
        ),
    )

    private companion object {
        val STANDARD_NAMES = mapOf(
            AppKitNativeControlName.BUTTON_A to "Button A",
            AppKitNativeControlName.BUTTON_B to "Button B",
            AppKitNativeControlName.BUTTON_X to "Button X",
            AppKitNativeControlName.BUTTON_Y to "Button Y",
            AppKitNativeControlName.LEFT_SHOULDER to "Left Shoulder",
            AppKitNativeControlName.RIGHT_SHOULDER to "Right Shoulder",
            AppKitNativeControlName.LEFT_TRIGGER to "Left Trigger",
            AppKitNativeControlName.RIGHT_TRIGGER to "Right Trigger",
            AppKitNativeControlName.LEFT_THUMBSTICK to "Left Thumbstick",
            AppKitNativeControlName.RIGHT_THUMBSTICK to "Right Thumbstick",
            AppKitNativeControlName.LEFT_THUMBSTICK_BUTTON to "Left Thumbstick Button",
            AppKitNativeControlName.RIGHT_THUMBSTICK_BUTTON to "Right Thumbstick Button",
            AppKitNativeControlName.DIRECTION_PAD to "Direction Pad",
            AppKitNativeControlName.BUTTON_MENU to "Button Menu",
            AppKitNativeControlName.BUTTON_OPTIONS to "Button Options",
            AppKitNativeControlName.BUTTON_HOME to "Button Home",
        )
    }
}
