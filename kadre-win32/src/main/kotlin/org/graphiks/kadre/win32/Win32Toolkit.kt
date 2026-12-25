package org.graphiks.kadre.win32

import org.graphiks.kadre.Capability
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.PlatformName

/**
 * Win32 desktop toolkit.
 *
 * The toolkit currently owns the native message loop. Window creation, displays, input and
 * fullscreen are not implemented, so their capabilities are not advertised.
 */
public class Win32Toolkit : DesktopToolkit {
    override val platform: PlatformName get() = PlatformName.WINDOWS

    override fun supports(capability: Capability): Boolean = capability in SUPPORTED_CAPABILITIES

    override fun createEventLoop(config: EventLoopConfig): EventLoop {
        require(!config.anyThread) {
            "Win32 event loops are confined to their creating thread; EventLoopConfig.anyThread=true is unsupported"
        }
        return Win32EventLoop(ownerThread = Thread.currentThread())
    }

    private companion object {
        val SUPPORTED_CAPABILITIES: Set<Capability> = emptySet()
    }
}
