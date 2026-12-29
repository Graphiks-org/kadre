#!/usr/bin/env bash
# run-native-suite.sh — run the twelve-scenario native Wayland conformance
# suite against disposable Docker containers.
#
# Usage: bash docker/wayland-preview/run-native-suite.sh <dist-dir> <image> <log-dir>
#
#   <dist-dir>  built conformance distribution, copied into every container at
#               /opt/kadre-conformance
#   <image>     Wayland preview image; its entrypoint brings up the headless
#               sway session and publishes /tmp/kadre-wayland-display
#   <log-dir>   created by this script; receives one <scenario>.log per
#               scenario (host-side redirection) plus topo2-create.json, the
#               captured create_output response
#
# Optional environment:
#   KADRE_NATIVE_PREFIX  container name prefix (default kadre-wayland-native-$$)
#   KADRE_NATIVE_DIAGNOSTICS  when exactly 1, capture per-container failure
#               diagnostics (diagnostic-<suffix>.log in the log directory) for
#               every registered container before cleanup on any nonzero exit,
#               including failures that bypass die(); unset or any other value
#               leaves the default path unchanged
#
# Each scenario group gets its own disposable container, referenced by its
# exact name $PREFIX-main, $PREFIX-topo2, $PREFIX-hotplug, $PREFIX-disconnect
# (never by returned container IDs). Every registered container is removed
# with its own `docker rm -f` call on exit, on success and on failure alike.
# The script exits 0 only when all twelve scenarios pass; any failure aborts
# through die() and still cleans up every container created so far.
#
# Scenario order (fixed): conformance, wake, redraw, close, appid, ssd,
# opt-out, creation-failure, resize on the main container, then topo2,
# hotplug, and disconnect — each on a fresh container, disconnect last and
# gated on its READY line before the single `pkill -TERM -x sway`.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)

PREFIX=${KADRE_NATIVE_PREFIX:-kadre-wayland-native-$$}
RUN="$ROOT/docker/wayland-preview/run-test-main.sh"
CAPTURE="$ROOT/docker/wayland-preview/capture-native-diagnostics.sh"
CONTAINERS=()
BACKGROUND_PID=''
NEW_CONTAINER=''

die() {
  printf 'run-native-suite: error: %s\n' "$*" >&2
  exit 1
}

cleanup() {
  # Capture the original exit status first: everything below must preserve it.
  local status=$?
  # Terminate the background disconnect client when one is still registered.
  if [ -n "$BACKGROUND_PID" ]; then
    kill "$BACKGROUND_PID" 2>/dev/null || true
  fi
  # Opt-in failure diagnostics (KADRE_NATIVE_DIAGNOSTICS exactly 1): on any
  # nonzero exit — including failures that bypass die() — capture diagnostics
  # for every registered disposable container BEFORE any `docker rm -f`. The
  # helper is fail-safe and guarded, so the original exit status survives.
  if [ "$status" -ne 0 ] && [ "${KADRE_NATIVE_DIAGNOSTICS:-}" = "1" ] && [ "${#CONTAINERS[@]}" -gt 0 ]; then
    bash "$CAPTURE" "$LOG_DIR" "$PREFIX" "${CONTAINERS[@]}" || true
  fi
  # Remove every registered container — one `docker rm -f` per container —
  # with errors suppressed so the original exit status survives.
  if [ "${#CONTAINERS[@]}" -gt 0 ]; then
    local container
    for container in "${CONTAINERS[@]}"; do
      docker rm -f "$container" >/dev/null 2>&1 || true
    done
  fi
  return "$status"
}
trap cleanup EXIT

# --- Arguments ---------------------------------------------------------------

if [ "$#" -ne 3 ]; then
  die "usage: run-native-suite.sh <dist-dir> <image> <log-dir>"
fi
DIST=$1
IMAGE=$2
LOG_DIR=$3
[ -d "$DIST" ] || die "dist directory not found: $DIST"
[ -n "$IMAGE" ] || die "image must not be empty"
[ -x "$RUN" ] || die "scenario runner not executable: $RUN"
mkdir -p "$LOG_DIR"

# --- Lifecycle helpers -------------------------------------------------------

wait_ready() {
  # Bounded wait for the container's sway session to publish its display.
  local container=$1
  local attempt
  for ((attempt = 0; attempt < 100; attempt++)); do
    if docker exec "$container" cat /tmp/kadre-wayland-display >/dev/null 2>&1; then
      return 0
    fi
    sleep 0.1
  done
  die "container $container never published /tmp/kadre-wayland-display"
}

copy_dist() {
  # Seed container $1 with the conformance distribution.
  local container=$1
  if ! docker cp "$DIST"/. "$container":/opt/kadre-conformance; then
    die "docker cp failed for $container"
  fi
}

new_container() {
  # Create the disposable container for scenario group $1 (main, topo2,
  # hotplug, disconnect), register it for cleanup, wait for its display, and
  # seed it with the distribution. The exact container name is returned in
  # NEW_CONTAINER; callers must not capture this function with command
  # substitution, or the cleanup registration would be lost in a subshell.
  local suffix=$1
  local name="$PREFIX-$suffix"
  if ! docker run -d --name "$name" "$IMAGE" >/dev/null; then
    die "docker run failed for $name"
  fi
  CONTAINERS+=("$name")
  wait_ready "$name"
  copy_dist "$name"
  NEW_CONTAINER=$name
}

select_socket() {
  # Print the single live sway IPC socket inside container $1. The selection
  # body runs inside the container (sh -s, body on stdin) and keeps a
  # candidate only when all of these hold: the file name is
  # sway-ipc.<uid>.<pid>.sock with numeric uid and pid, the path is a Unix
  # socket, /proc/<pid> is live, and /proc/<pid>/comm is "sway". Exactly one
  # candidate must survive, otherwise the body exits nonzero.
  local container=$1
  docker exec -i -e XDG_RUNTIME_DIR=/tmp/xdg-runtime "$container" sh -s <<'SOCKET_BODY_EOF'
set -eu
runtime_dir=${XDG_RUNTIME_DIR:-/tmp/xdg-runtime}
count=0
found=
for sock in "$runtime_dir"/sway-ipc.*.sock; do
  [ -e "$sock" ] || continue
  name=${sock##*/}
  rest=${name#sway-ipc.}
  sock_uid=${rest%%.*}
  rest=${rest#*.}
  sock_pid=${rest%.sock}
  case $sock_uid in
    ''|*[!0-9]*) continue ;;
  esac
  case $sock_pid in
    ''|*[!0-9]*) continue ;;
  esac
  [ -S "$sock" ] || continue
  [ -d "/proc/$sock_pid" ] || continue
  [ "$(cat "/proc/$sock_pid/comm" 2>/dev/null)" = sway ] || continue
  found=$sock
  count=$((count + 1))
done
[ "$count" -eq 1 ] || exit 1
printf '%s\n' "$found"
SOCKET_BODY_EOF
}

run_scenario() {
  local name=$1
  local log="$LOG_DIR/$name.log"
  local rc
  shift
  if "$@" >"$log" 2>&1; then rc=0; else rc=$?; fi
  [ "$rc" -eq 0 ] || die "$name exit=$rc"
  [ "$(awk 'NF { last=$0 } END { print last }' "$log")" = 'RESULT ok' ] || die "$name missing RESULT ok"
}

# --- Main container: nine scenarios ------------------------------------------

printf '== main container: nine scenarios ==\n'
new_container main
MAIN=$NEW_CONTAINER

run_scenario conformance "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandConformanceDriverKt
run_scenario wake "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandLivenessDriverKt wake
run_scenario redraw "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandLivenessDriverKt redraw
run_scenario close "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandLivenessDriverKt close

# appid talks to sway over its IPC socket, so it bypasses run-test-main.sh
# and receives the selected socket directly as SWAYSOCK.
if ! socket=$(select_socket "$MAIN"); then
  die "appid: expected exactly one live sway IPC socket in $MAIN"
fi
if ! display=$(docker exec "$MAIN" cat /tmp/kadre-wayland-display); then
  die "appid: cannot read /tmp/kadre-wayland-display from $MAIN"
fi
run_scenario appid docker exec \
  -e XDG_RUNTIME_DIR=/tmp/xdg-runtime \
  -e WAYLAND_DISPLAY="$display" \
  -e SWAYSOCK="$socket" \
  "$MAIN" \
  /opt/java/openjdk/bin/java \
  --enable-native-access=ALL-UNNAMED \
  -cp '/opt/kadre-conformance:/opt/kadre-conformance/*' \
  org.graphiks.kadre.wayland.WaylandLivenessDriverKt appid

run_scenario ssd "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandDecorationDriverKt ssd /tmp/ssd-before.png /tmp/ssd-after.png
run_scenario opt-out "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandDecorationDriverKt opt-out
run_scenario creation-failure "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandDecorationDriverKt creation-failure
run_scenario resize "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandResizeDriverKt resize /tmp/resize-after.png

# --- topo2: fresh container, second output via sway IPC -----------------------

printf '== topo2 container: create_output + topology 2 ==\n'
new_container topo2
TOPO2=$NEW_CONTAINER
if ! socket=$(select_socket "$TOPO2"); then
  die "topo2: expected exactly one live sway IPC socket in $TOPO2"
fi
if ! docker exec "$TOPO2" swaymsg -s "$socket" create_output >"$LOG_DIR/topo2-create.json"; then
  die "topo2: swaymsg create_output failed"
fi
if ! docker exec -i "$TOPO2" jq -e 'type == "array" and length == 1 and .[0].success == true' <"$LOG_DIR/topo2-create.json"; then
  die "topo2: create_output response failed validation"
fi
run_scenario topo2 "$RUN" "$TOPO2" org.graphiks.kadre.wayland.WaylandLivenessDriverKt topology 2
grep -q 'expected=2 actual=2' "$LOG_DIR/topo2.log" \
  || die "topo2: missing expected=2 actual=2"

# --- hotplug: fresh container -------------------------------------------------

printf '== hotplug container: hotplug cycle ==\n'
new_container hotplug
HOTPLUG=$NEW_CONTAINER
run_scenario hotplug "$RUN" "$HOTPLUG" org.graphiks.kadre.wayland.WaylandHotplugDriverKt hotplug
if grep -q '^FAIL' "$LOG_DIR/hotplug.log"; then
  die "hotplug: log contains a FAIL line"
fi
grep -q '^PASS' "$LOG_DIR/hotplug.log" || die "hotplug: missing PASS line"

# --- disconnect: fresh container, READY-gated, last ---------------------------

printf '== disconnect container: READY-gated sway kill ==\n'
new_container disconnect
DISCONNECT=$NEW_CONTAINER

"$RUN" "$DISCONNECT" org.graphiks.kadre.wayland.WaylandLivenessDriverKt disconnect \
  >"$LOG_DIR/disconnect.log" 2>&1 &
BACKGROUND_PID=$!

# Bounded READY poll: at most 100 iterations with sleep 0.1.
ready=0
for ((attempt = 0; attempt < 100; attempt++)); do
  if grep -q 'READY disconnect' "$LOG_DIR/disconnect.log" 2>/dev/null; then
    ready=1
    break
  fi
  sleep 0.1
done
if [ "$ready" -ne 1 ]; then
  # No READY: terminate and reap the background client, then fail. No pkill.
  kill "$BACKGROUND_PID" 2>/dev/null || true
  wait "$BACKGROUND_PID" 2>/dev/null || true
  BACKGROUND_PID=''
  die "disconnect: client never reported READY disconnect"
fi

# Exactly one sway kill, issued only after READY was observed.
if ! docker exec "$DISCONNECT" pkill -TERM -x sway; then
  die "disconnect: pkill -TERM -x sway failed"
fi

if wait "$BACKGROUND_PID"; then rc=0; else rc=$?; fi
BACKGROUND_PID=''
[ "$rc" -eq 0 ] || die "disconnect exit=$rc"
grep -q 'created=true' "$LOG_DIR/disconnect.log" || die "disconnect: missing created=true"
grep -q 'lost=1' "$LOG_DIR/disconnect.log" || die "disconnect: missing lost=1"
grep -q 'onExit=1' "$LOG_DIR/disconnect.log" || die "disconnect: missing onExit=1"
[ "$(awk 'NF { last=$0 } END { print last }' "$LOG_DIR/disconnect.log")" = 'RESULT ok' ] \
  || die "disconnect missing RESULT ok"

printf 'PASS: all twelve native Wayland scenarios passed\n'
