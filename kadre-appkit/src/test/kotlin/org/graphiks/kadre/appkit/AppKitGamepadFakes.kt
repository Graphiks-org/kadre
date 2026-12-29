package org.graphiks.kadre.appkit

/**
 * Shared fake-native gamepad fixtures for the AppKit gamepad tests.
 *
 * The fakes model kffi accurately: controllers already connected when the session opens are NOT
 * delivered as lifecycle callbacks — they are enumerated through [AppKitGamepadNativeSession.controllers]
 * — and only live notifications arrive as callbacks. No native GameController call happens anywhere.
 */
internal class FakeGamepadOpener(
    var observationAvailable: Boolean = true,
    var initialGamepads: List<AppKitNativeGamepad> = emptyList(),
    val journal: MutableList<String> = mutableListOf(),
) : AppKitGamepadNativeOpener {
    var openCalls = 0
    var lifecycleCallbacks = 0
    val sessions = mutableListOf<FakeGamepadSession>()

    // Failure injection for the manager's failure-isolation tests; null means no failure.
    var controllersFailure: Throwable? = null
    var observeFailure: Throwable? = null
    var sessionCloseFailure: Throwable? = null

    override fun open(onLifecycle: (AppKitNativeLifecycle) -> Unit): AppKitGamepadNativeSession {
        openCalls++
        val session = FakeGamepadSession(
            onLifecycle = { event ->
                lifecycleCallbacks++
                onLifecycle(event)
            },
            observationAvailable = observationAvailable,
            initialGamepads = initialGamepads,
            journal = journal,
            controllersFailure = { controllersFailure },
            observeFailure = { observeFailure },
            closeFailure = { sessionCloseFailure },
        )
        sessions += session
        return session
    }
}

internal class FakeGamepadSession(
    private val onLifecycle: (AppKitNativeLifecycle) -> Unit,
    private val observationAvailable: Boolean,
    private val initialGamepads: List<AppKitNativeGamepad>,
    val journal: MutableList<String>,
    private val controllersFailure: () -> Throwable? = { null },
    private val observeFailure: () -> Throwable? = { null },
    private val closeFailure: () -> Throwable? = { null },
) : AppKitGamepadNativeSession {
    val observations = mutableMapOf<AppKitGamepadNativeId, FakeGamepadObservation>()
    var observeCalls = 0
    var closed = false

    override fun controllers(): List<AppKitNativeGamepad> {
        controllersFailure()?.let { throw it }
        return initialGamepads
    }

    override fun observeInput(
        id: AppKitGamepadNativeId,
        onInput: (AppKitNativeInputEvent) -> Unit,
    ): AppKitNativeInputObservation? {
        observeCalls++
        observeFailure()?.let { throw it }
        if (!observationAvailable) return null
        val observation = FakeGamepadObservation(id, onInput, journal)
        observations[id] = observation
        return observation
    }

    override fun close() {
        closed = true
        journal += "session-close"
        closeFailure()?.let { throw it }
    }

    fun connect(gamepad: AppKitNativeGamepad) {
        onLifecycle(AppKitNativeLifecycle.Connected(gamepad))
    }

    fun disconnect(id: AppKitGamepadNativeId) {
        onLifecycle(AppKitNativeLifecycle.Disconnected(id))
    }
}

internal class FakeGamepadObservation(
    private val id: AppKitGamepadNativeId,
    private val onInput: (AppKitNativeInputEvent) -> Unit,
    private val journal: MutableList<String>,
) : AppKitNativeInputObservation {
    var closed = false
    var closeFailure: Throwable? = null

    /** Simulates a callback already admitted natively; may run even after [close]. */
    fun emit(input: AppKitNativeInput) {
        onInput(AppKitNativeInputEvent(id, input))
    }

    override fun close() {
        closed = true
        journal += "observation-close"
        closeFailure?.let { throw it }
    }
}

internal fun fakeNativeId(key: Any): AppKitGamepadNativeId = AppKitGamepadNativeId(key)

/** A fully mapped standard pad: 17 recognized buttons and 6 recognized axes, all neutral. */
internal fun fullStandardFakePad(
    id: AppKitGamepadNativeId,
    name: String? = "Fake Pad",
): AppKitNativeGamepad = AppKitNativeGamepad(
    id = id,
    descriptor = AppKitNativeGamepadDescriptor(
        vendorName = name,
        profile = AppKitNativeGamepadProfile.STANDARD,
    ),
    initialInputs = listOf(
        AppKitNativeInput.Button(setOf("Button A"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Button B"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Button X"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Button Y"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Left Shoulder"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Right Shoulder"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Left Trigger"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Right Trigger"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Left Thumbstick Button"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Right Thumbstick Button"), value = 0.0f, pressed = false),
        AppKitNativeInput.DirectionPad(setOf("Direction Pad"), x = 0.0f, y = 0.0f),
        AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.0f, y = 0.0f),
        AppKitNativeInput.DirectionPad(setOf("Right Thumbstick"), x = 0.0f, y = 0.0f),
        AppKitNativeInput.Button(setOf("Button Menu"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Button Options"), value = 0.0f, pressed = false),
        AppKitNativeInput.Button(setOf("Button Home"), value = 0.0f, pressed = false),
    ),
)

/**
 * The actual GameController element names, as production resolves them from the kffi `GCInput*`
 * constants; fakes substitute these documented values through the manager's names provider.
 */
internal val STANDARD_GAMEPAD_NAMES: Map<AppKitNativeControlName, String> = mapOf(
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
