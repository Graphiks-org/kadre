import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;

public class WaylandNativeProbe {
    public static void main(String[] args) {
        String display = System.getenv("WAYLAND_DISPLAY");
        System.out.println("WAYLAND_DISPLAY=<" + display + ">");
        Path socket = Path.of("/tmp/xdg-runtime", display == null ? "null" : display);
        System.out.println("socket=" + socket + " exists=" + Files.exists(socket));
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socket));
            System.out.println("unix_connect=ok");
        } catch (Throwable throwable) {
            System.out.println("unix_connect=error");
            throwable.printStackTrace(System.out);
        }
        try {
            SymbolLookup lookup = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global());
            System.out.println("library_lookup=ok");
            var connectSymbol = lookup.find("wl_display_connect");
            System.out.println("find_connect=" + connectSymbol);
            if (connectSymbol.isPresent()) {
                MethodHandle connect = Linker.nativeLinker().downcallHandle(
                    connectSymbol.get(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
                );
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment name = display == null ? MemorySegment.NULL : arena.allocateFrom(display);
                    MemorySegment result = (MemorySegment) connect.invoke(name);
                    System.out.println("wl_display_connect_null=" + result.equals(MemorySegment.NULL));
                    if (!result.equals(MemorySegment.NULL)) {
                        MethodHandle disconnect = Linker.nativeLinker().downcallHandle(
                            lookup.find("wl_display_disconnect").orElseThrow(),
                            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
                        );
                        disconnect.invoke(result);
                    }
                }
            }
        } catch (Throwable throwable) {
            System.out.println("native_probe=error");
            throwable.printStackTrace(System.out);
        }
    }
}
