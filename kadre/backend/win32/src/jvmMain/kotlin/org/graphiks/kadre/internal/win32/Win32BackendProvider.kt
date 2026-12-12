package org.graphiks.kadre.internal.win32

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.graphiks.kadre.application.ActivationState
import org.graphiks.kadre.application.LifecycleState
import org.graphiks.kadre.application.SessionPhase
import org.graphiks.kadre.application.SessionOutcome
import org.graphiks.kadre.application.SessionStopReason
import org.graphiks.kadre.application.VisibilityState
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResourceKind
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.internal.runtime.RuntimeProcessController
import org.graphiks.kadre.internal.runtime.RuntimeBootRequest
import org.graphiks.kadre.internal.runtime.RuntimeFailureReporter
import org.graphiks.kadre.internal.runtime.RuntimeSessionComponents
import org.graphiks.kadre.internal.runtime.DisplayPort
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kadre.internal.runtime.RuntimeSessionStopHandler
import org.graphiks.kadre.internal.runtime.desktop.DesktopBackendKind
import org.graphiks.kadre.internal.runtime.desktop.DesktopBackendProvider
import org.graphiks.kadre.internal.runtime.desktop.DesktopRunRequest

/**
 * Session standalone (tranche 1) : la pompe tourne sur le thread appelant
 * (D1) ; la règle du dernier conteneur vient du contrôleur de process (une
 * session sans fenêtre ne s'arrête pas faute de conteneur).
 */
public class Win32BackendProvider private constructor(
    private val availability: () -> Boolean,
    private val portFactory: () -> Win32NativeHostPort,
    private val loopStarted: ((Win32MessagePump) -> Unit)?,
    private val displayPortFactory: (() -> DisplayPort?)?,
) : DesktopBackendProvider {
    public constructor() : this(
        ::isWindows,
        { KffiWin32HostPort() },
        null,
        { Win32DisplayPort { Win32Displays.snapshot() } },
    )

    override val backend: DesktopBackendKind = DesktopBackendKind.Win32

    /** Discovery never touches the generated init: exact availability, zero native load. */
    override fun isAvailable(): Boolean = availability()

    override fun run(request: DesktopRunRequest): KadreResult<SessionOutcome> {
        if (!availability()) {
            return KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.HostAttach))
        }
        if (!Win32HostLease.acquire()) {
            return KadreResult.Failure(KadreFailure.AlreadyInUse(KadreResourceKind.Host))
        }
        try {
            val session = try {
                Win32HostSession.start(portFactory())
            } catch (start: Win32SessionStartException) {
                return KadreResult.Failure(KadreFailure.PlatformFailure(KadrePlatform.Win32, "start", start.reason))
            } catch (unexpected: Exception) {
                return KadreResult.Failure(KadreFailure.PlatformFailure(KadrePlatform.Win32, "start", "start-unexpected"))
            }
            val nativePort = session.port
            try {
                return runSession(request, session)
            } finally {
                try { session.teardown() }
                finally { nativePort.close() }
            }
        } finally {
            Win32HostLease.release()
        }
    }

    private fun runSession(
        request: DesktopRunRequest,
        session: Win32HostSession,
    ): KadreResult<SessionOutcome> {
        var ownedDriver: Win32WindowRuntimeDriver? = null
        try {
            val nativeFailure = AtomicReference<Throwable?>(null)
            val driver = Win32WindowRuntimeDriverFactory.create(
                port = session.port,
                resources = request.policy.resources,
                // No driver-side last-window wiring: the controller's last-container rule
                // alone owns the Completed outcome, then the stop handler stops the pump.
                // A pump-side stop here would race terminate(SystemTermination) against
                // the controller watcher's Completed and make the outcome interleaving-
                // dependent (same determinism as AppKit, which wires nothing here).
                onLastWindowClosed = null,
                failureReporter = RuntimeFailureReporter { failure ->
                    nativeFailure.compareAndSet(null, failure)
                    session.pump.requestStop()
                },
            ).also { ownedDriver = it }
            val displayPortRef = java.util.concurrent.atomic.AtomicReference<Win32DisplayPort?>(null)
            driver.attachDisplayRescan { displayPortRef.get()?.onDisplayChanged() }
            val controller = RuntimeProcessController.withComponents(
                platform = KadrePlatform.Win32,
                componentsFactory = { _, _ ->
                    val displayPort = (displayPortFactory?.invoke() ?: Win32DisplayPort(
                        inventoryProvider = { Win32Displays.snapshot() },
                    )) as Win32DisplayPort
                    displayPortRef.set(displayPort)
                    RuntimeSessionComponents(
                        windows = driver.manager,
                        displayPort = displayPort,
                    )
                },
                initialLifecycleState = LifecycleState(
                    SessionPhase.Running,
                    VisibilityState.Background,
                    ActivationState.Inactive,
                ),
                sessionStopHandler = RuntimeSessionStopHandler { _ ->
                    session.pump.requestStop()
                    null
                },
            )
            val booted = controller.boot(
                RuntimeBootRequest(
                    platform = KadrePlatform.Win32,
                    applicationFactory = request.applicationFactory,
                    policy = request.policy,
                    firstWindow = request.firstWindow,
                    mainDispatcher = request.mainDispatcher,
                ),
            )
            if (booted is KadreResult.Failure) {
                return booted
            }
            val kadreSession = (booted as KadreResult.Success).value
            loopStarted?.invoke(session.pump)
            var outcome: SessionOutcome? = null
            while (outcome == null) {
                val step = try { session.pump.runOnce() }
                catch (failure: Exception) { nativeFailure.compareAndSet(null, failure); PumpStep.Stopped }
                catch (failure: LinkageError) { nativeFailure.compareAndSet(null, failure); PumpStep.Stopped }
                outcome = when (step) {
                    PumpStep.Dispatched, PumpStep.Rearm -> null
                    PumpStep.Stopped -> {
                        if (nativeFailure.get() != null) {
                            controller.fail(KadreFailure.PlatformFailure(KadrePlatform.Win32, "input", "native-input-failed"))
                        } else controller.terminate(SessionStopReason.SystemTermination)
                        session.port.stopWorkerCommands()
                        runBlocking { kadreSession.awaitTermination() }
                    }
                    PumpStep.PumpFailed -> {
                        controller.fail(
                            KadreFailure.PlatformFailure(
                                KadrePlatform.Win32,
                                "pump",
                                "get-message-failed",
                            ),
                        )
                        session.port.stopWorkerCommands()
                        runBlocking { kadreSession.awaitTermination() }
                    }
                }
            }
            return KadreResult.Success(outcome)
        } finally {
            session.port.stopWorkerCommands()
            ownedDriver?.close()
        }
    }

    public companion object {
        internal fun forTesting(
            availability: () -> Boolean = ::isWindows,
            portFactory: () -> Win32NativeHostPort = { KffiWin32HostPort() },
            loopStarted: ((Win32MessagePump) -> Unit)? = null,
            displayPortFactory: (() -> DisplayPort?)? = null,
        ): Win32BackendProvider = Win32BackendProvider(availability, portFactory, loopStarted, displayPortFactory)

        internal fun isWindows(): Boolean =
            System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)
    }
}
