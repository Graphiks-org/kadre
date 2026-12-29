#!/usr/bin/env bash
# capture-native-diagnostics.sh — opt-in failure diagnostics for the native
# Wayland suite (run-native-suite.sh).
#
# Invoked by the suite's EXIT trap when KADRE_NATIVE_DIAGNOSTICS is exactly 1
# and the suite is exiting nonzero, BEFORE any `docker rm -f` cleanup:
#
#   bash capture-native-diagnostics.sh <log-dir> <prefix> <container>...
#
# Writes one host-side file per registered disposable container:
# <log-dir>/diagnostic-<suffix>.log, where <suffix> is the container name with
# the "<prefix>-" prefix stripped (main, topo2, hotplug, disconnect). Only the
# containers passed as arguments are inspected; the protected kadre-wayland
# and kadre-wayland-decoration-test containers are never named.
#
# Fail-safe by construction: no `set -e`, every capture step tolerates
# failure, and the helper always exits 0 — a missing file, a failed
# `docker exec`, or a failed probe must not stop later captures, prevent
# container removal, or replace the suite's original exit status.
#
# Per-container capture order (the native probe runs last so it cannot erase
# earlier evidence):
#   1. container name and `docker logs` output
#   2. raw value from /tmp/kadre-wayland-display, runtime-directory listing
#      with file types, and the find -name 'wayland-[0-9]*' selection result
#   3. /tmp/kadre-sway.log, /tmp/kadre-wayvnc.log, process list, and
#      ldconfig -p entries for Wayland/xkbcommon
#   4. SHA-256 hashes of top-level distribution jars when
#      /opt/kadre-conformance exists
#   5. the WaylandNativeProbe native probe, copied in and run with the same
#      XDG_RUNTIME_DIR and WAYLAND_DISPLAY as the scenario client

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PROBE_SOURCE="$ROOT/docker/wayland-preview/WaylandNativeProbe.java"

LOG_DIR=${1:?log directory required}
PREFIX=${2:?container name prefix required}
shift 2

for container in "$@"; do
  # Never name or inspect the protected developer containers.
  case "$container" in
    kadre-wayland | kadre-wayland-decoration-test) continue ;;
  esac
  suffix=${container#"$PREFIX"-}
  log="$LOG_DIR/diagnostic-$suffix.log"
  {
    printf '=== container ===\n'
    printf '%s\n' "$container"
    printf '=== docker logs ===\n'
    docker logs "$container" 2>&1
    printf '=== display ===\n'
    docker exec "$container" cat /tmp/kadre-wayland-display 2>&1
    printf '=== runtime dir ===\n'
    docker exec "$container" ls -la /tmp/xdg-runtime 2>&1
    printf '=== wayland socket selection ===\n'
    docker exec "$container" find /tmp/xdg-runtime -maxdepth 1 -name 'wayland-[0-9]*' -print 2>&1
    printf '=== sway log ===\n'
    docker exec "$container" cat /tmp/kadre-sway.log 2>&1
    printf '=== wayvnc log ===\n'
    docker exec "$container" cat /tmp/kadre-wayvnc.log 2>&1
    printf '=== processes ===\n'
    docker exec "$container" ps -ef 2>&1
    printf '=== wayland libraries ===\n'
    docker exec "$container" sh -c 'ldconfig -p 2>&1 | grep -E "wayland|xkbcommon"' 2>&1
    printf '=== distribution jar hashes ===\n'
    if docker exec "$container" test -d /opt/kadre-conformance 2>/dev/null; then
      docker exec "$container" sh -c 'sha256sum /opt/kadre-conformance/*.jar 2>&1' 2>&1
    else
      printf '/opt/kadre-conformance missing\n'
    fi
    printf '=== native probe ===\n'
    display=$(docker exec "$container" cat /tmp/kadre-wayland-display 2>/dev/null)
    docker cp "$PROBE_SOURCE" "$container":/tmp/WaylandNativeProbe.java 2>&1
    docker exec -e XDG_RUNTIME_DIR=/tmp/xdg-runtime -e WAYLAND_DISPLAY="$display" \
      "$container" /opt/java/openjdk/bin/java --enable-native-access=ALL-UNNAMED \
      /tmp/WaylandNativeProbe.java 2>&1
    printf 'probe_exit=%s\n' "$?"
  } > "$log" 2>&1
done

exit 0
