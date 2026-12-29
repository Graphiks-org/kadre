#!/usr/bin/env bash
# Fake-Docker orchestration test for docker/wayland-preview/run-native-suite.sh.
#
# Exercises the native Wayland suite's real orchestration without a Docker
# daemon, network, Gradle, or AppKit: fake `docker` and `sleep` executables are
# placed first in PATH, the fake docker records every argument vector in
# $DOCKER_LOG, and the assertions below read that log plus the scenario logs
# the suite writes. Verified behavior:
#
#   - all twelve scenario logs exist: conformance, wake, redraw, close, appid,
#     ssd, opt-out, creation-failure, resize, topo2, hotplug, disconnect
#   - each scenario is invoked exactly once; the nine main scenarios precede
#     topo2, topo2 precedes hotplug, hotplug precedes disconnect
#   - four uniquely named disposable containers ($PREFIX-main, -topo2, -hotplug,
#     -disconnect) are created and four `docker rm -f` calls remove them
#   - appid receives SWAYSOCK=/tmp/xdg-runtime/sway-ipc.1000.42.sock, topo2
#     receives create_output with the selected socket on its own container, and
#     disconnect records READY before its single pkill -TERM -x sway
#   - FAKE_FAIL_SCENARIO=hotplug: nonzero exit, no disconnect invocation, and
#     cleanup of every container already created
#   - FAKE_NO_READY=1: nonzero exit and zero pkill calls
#
# Fault injection lives in the fake docker (FAKE_FAIL_SCENARIO, FAKE_NO_READY);
# the fake sleep exits 0 immediately so bounded readiness polls never wait in
# real time.
#
# Usage: bash .github/scripts/test-wayland-native-suite.sh
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
SUITE="$ROOT/docker/wayland-preview/run-native-suite.sh"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin" "$TMP/dist" "$TMP/logs"

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

# RED gate: no fake Docker scenario may run before the suite script exists.
if [ ! -f "$SUITE" ]; then
  fail "native suite script is missing: $SUITE"
fi

# Dummy dist directory; the fake docker never reads its contents.
printf 'fake runtime\n' > "$TMP/dist/fake-runtime.txt"

# --- Fake executables -------------------------------------------------------

cat > "$TMP/bin/docker" <<'FAKE_DOCKER_EOF'
#!/usr/bin/env bash
# Fake docker for the run-native-suite.sh orchestration test.
#
# Appends every argument vector as one line to $DOCKER_LOG, then emulates the
# subset of the Docker CLI that docker/wayland-preview/run-native-suite.sh
# uses. No daemon, image, or network is involved.
#
# Contract with the suite under test:
#   docker run -d --name <name> <image>              -> prints a fake container ID
#   docker exec <c> cat /tmp/kadre-wayland-display    -> prints wayland-0
#   docker exec -i <c> sh -s                          -> socket-selection body on
#     stdin; prints the one fake live sway IPC socket (same answer for any
#     command vector that names the sway-ipc pattern directly)
#   docker exec <c> test -S <sock>                    -> exit 0 (live socket)
#   docker exec <c> swaymsg -s <sock> create_output   -> [{"success":true}]
#   docker exec -i <c> jq -e <filter>                 -> exit 0
#   docker exec <c> pkill -TERM -x sway               -> exit 0
#   docker exec ... /opt/java/openjdk/bin/java ... <Driver>Kt <scenario>
#     -> driver output ending in "RESULT ok"; the topology driver also prints
#     "expected=2 actual=2", the disconnect driver also prints "READY disconnect"
#     first (unless FAKE_NO_READY=1) plus "created=true lost=1" and "onExit=1"
#   docker cp <dist>/. <c>:/opt/kadre-conformance     -> exit 0
#   docker rm -f <name>...                            -> exit 0
#
# Fault injection:
#   FAKE_FAIL_SCENARIO=<name>  the Java invocation mapped to <name> prints
#                              "RESULT 1 failure(s)" and exits 1
#   FAKE_NO_READY=1            the disconnect Java invocation omits its
#                              "READY disconnect" line
set -u

: "${DOCKER_LOG:?DOCKER_LOG must be set by the test harness}"

# Every argument vector, one line per invocation.
printf '%s\n' "$*" >> "$DOCKER_LOG"

subcommand=${1:-}
if [ "$#" -gt 0 ]; then
  shift
fi

case "$subcommand" in
  run)
    # docker run -d --name <name> <image>: hand back a fake container ID.
    name=""
    previous=""
    for argument in "$@"; do
      if [ "$previous" = "--name" ]; then
        name=$argument
      fi
      case "$argument" in
        --name=*) name=${argument#--name=} ;;
      esac
      previous=$argument
    done
    if [ -n "$name" ]; then
      printf 'fake-container-id-%s\n' "$name"
    else
      printf 'fake-container-id\n'
    fi
    exit 0
    ;;
  exec)
    # Strip exec flags to reach: docker exec [flags] <container> <command...>
    while [ "$#" -gt 0 ]; do
      case "$1" in
        -e | --env)
          shift
          if [ "$#" -gt 0 ]; then
            shift
          fi
          ;;
        -*)
          shift
          ;;
        *)
          # First non-flag argument is the container; the rest is the command.
          shift
          break
          ;;
      esac
    done

    # Java scenario invocation? Find the driver main class; the argument right
    # after it is the scenario subcommand.
    scenario=""
    previous=""
    for argument in "$@"; do
      if [ -n "$previous" ]; then
        scenario="$previous $argument"
        break
      fi
      class=${argument##*.}
      case "$class" in
        WaylandConformanceDriverKt | WaylandLivenessDriverKt | WaylandDecorationDriverKt | WaylandResizeDriverKt | WaylandHotplugDriverKt)
          previous=$class
          ;;
      esac
    done
    if [ -z "$scenario" ] && [ -n "$previous" ]; then
      # Driver main class with no subcommand (conformance).
      scenario="$previous "
    fi

    name=""
    case "$scenario" in
      WaylandConformanceDriverKt*) name=conformance ;;
      "WaylandLivenessDriverKt wake") name=wake ;;
      "WaylandLivenessDriverKt redraw") name=redraw ;;
      "WaylandLivenessDriverKt close") name=close ;;
      "WaylandLivenessDriverKt appid") name=appid ;;
      "WaylandLivenessDriverKt topology") name=topo2 ;;
      "WaylandLivenessDriverKt disconnect") name=disconnect ;;
      "WaylandDecorationDriverKt ssd") name=ssd ;;
      "WaylandDecorationDriverKt opt-out") name=opt-out ;;
      "WaylandDecorationDriverKt creation-failure") name=creation-failure ;;
      "WaylandResizeDriverKt resize") name=resize ;;
      "WaylandHotplugDriverKt hotplug") name=hotplug ;;
    esac

    if [ -n "$name" ]; then
      if [ "${FAKE_FAIL_SCENARIO:-}" = "$name" ]; then
        printf 'RESULT 1 failure(s)\n'
        exit 1
      fi
      case "$name" in
        topo2)
          # The topology driver reports the observed output count.
          printf 'expected=2 actual=2\n'
          printf 'RESULT ok\n'
          ;;
        hotplug)
          printf 'PASS  fake hotplug cycle\n'
          printf 'RESULT ok\n'
          ;;
        disconnect)
          if [ "${FAKE_NO_READY:-0}" != "1" ]; then
            # Record the READY emission in DOCKER_LOG as well, so the test can
            # assert the suite issues pkill only after READY was recorded.
            printf 'FAKE-DOCKER-EVENT READY disconnect\n' >> "$DOCKER_LOG"
            printf 'READY disconnect\n'
          fi
          printf 'created=true lost=1\n'
          printf 'onExit=1\n'
          printf 'RESULT ok\n'
          ;;
        *)
          printf 'RESULT ok\n'
          ;;
      esac
      exit 0
    fi

    # Non-Java exec commands.
    command=${1:-}
    case "$command" in
      cat)
        case "${2:-}" in
          /tmp/kadre-wayland-display)
            printf 'wayland-0\n'
            ;;
          /proc/*/comm)
            printf 'sway\n'
            ;;
        esac
        exit 0
        ;;
      test)
        # test -S <socket> and friends: every liveness check passes.
        exit 0
        ;;
      swaymsg)
        for argument in "$@"; do
          if [ "$argument" = "create_output" ]; then
            printf '[{"success":true}]\n'
            exit 0
          fi
        done
        exit 0
        ;;
      jq)
        # jq -e <filter> over the captured create_output response: accept.
        exit 0
        ;;
      pkill)
        exit 0
        ;;
      sh)
        # sh -s reads the socket-selection body from stdin: answer with the
        # single fake live sway IPC socket.
        if [ "${2:-}" = "-s" ]; then
          printf '/tmp/xdg-runtime/sway-ipc.1000.42.sock\n'
        fi
        exit 0
        ;;
    esac
    # Socket discovery that names the sway-ipc pattern directly
    # (find/ls/sh -c ... sway-ipc.*.sock): same fake socket.
    for argument in "$@"; do
      case "$argument" in
        *sway-ipc*)
          printf '/tmp/xdg-runtime/sway-ipc.1000.42.sock\n'
          exit 0
          ;;
      esac
    done
    exit 0
    ;;
  cp | rm)
    # docker cp <dist>/. <container>:/opt/kadre-conformance
    # docker rm -f <name>...
    exit 0
    ;;
  *)
    # Anything else (inspect, ps, ...): succeed silently; the test asserts on
    # the recorded argument vectors.
    exit 0
    ;;
esac
FAKE_DOCKER_EOF
chmod +x "$TMP/bin/docker"

cat > "$TMP/bin/sleep" <<'FAKE_SLEEP_EOF'
#!/usr/bin/env bash
# Fake sleep: exit 0 immediately so bounded readiness polls never wait in real
# time (negative readiness tests would otherwise sleep 100 x 0.1s for real).
exit 0
FAKE_SLEEP_EOF
chmod +x "$TMP/bin/sleep"

# --- Assertion helpers ------------------------------------------------------

# First 1-based line number in file $1 containing the fixed string $2.
# Prints nothing when absent; always exits 0 so set -e cannot trip on it.
line_of() {
  awk -v pat="$2" 'index($0, pat) { print NR; exit }' "$1"
}

# Number of lines in file $1 containing the fixed string $2.
count_of() {
  awk -v pat="$2" 'index($0, pat) { n++ } END { print n + 0 }' "$1"
}

# Unique container names from `docker run --name` lines in file $1.
created_containers() {
  awk '/^run / {
    for (i = 1; i <= NF; i++) {
      if ($i == "--name") {
        print $(i + 1)
      } else if ($i ~ /^--name=/) {
        sub(/^--name=/, "", $i)
        print $i
      }
    }
  }' "$1" | sort -u
}

# Unique container names from `docker rm` lines in file $1.
removed_containers() {
  awk '/^rm / {
    for (i = 2; i <= NF; i++) {
      if ($i !~ /^-/) {
        print $i
      }
    }
  }' "$1" | sort -u
}

# --- Test 1: success run ----------------------------------------------------

printf '== success run ==\n'
DLOG="$TMP/docker-success.log"
: > "$DLOG"
if ! PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs"; then
  fail "suite exited nonzero on the success run"
fi

# All twelve scenario logs exist, compared as sets.
expected='conformance wake redraw close appid ssd opt-out creation-failure resize topo2 hotplug disconnect'
# shellcheck disable=SC2086 # intentional word splitting of the scenario list
expected_sorted=$(printf '%s\n' $expected | sort | tr '\n' ' ' | sed 's/ $//')
actual=$(find "$TMP/logs" -name '*.log' -exec basename {} .log \; | sort | tr '\n' ' ' | sed 's/ $//')
# Compare as sets here; assert execution order separately from DOCKER_LOG.
[ "$actual" = "$expected_sorted" ] \
  || fail "scenario log set mismatch: expected [$expected_sorted] got [$actual]"

# Each scenario is invoked exactly once, in the approved order.
topo2_line=$(line_of "$DLOG" 'WaylandLivenessDriverKt topology')
hotplug_line=$(line_of "$DLOG" 'WaylandHotplugDriverKt hotplug')
disconnect_line=$(line_of "$DLOG" 'WaylandLivenessDriverKt disconnect')
[ -n "$topo2_line" ] || fail "topo2 scenario was not invoked"
[ -n "$hotplug_line" ] || fail "hotplug scenario was not invoked"
[ -n "$disconnect_line" ] || fail "disconnect scenario was not invoked"

main_patterns=(
  'WaylandConformanceDriverKt'
  'WaylandLivenessDriverKt wake'
  'WaylandLivenessDriverKt redraw'
  'WaylandLivenessDriverKt close'
  'WaylandLivenessDriverKt appid'
  'WaylandDecorationDriverKt ssd'
  'WaylandDecorationDriverKt opt-out'
  'WaylandDecorationDriverKt creation-failure'
  'WaylandResizeDriverKt resize'
)
for pattern in "${main_patterns[@]}"; do
  count=$(count_of "$DLOG" "$pattern")
  [ "$count" -eq 1 ] || fail "expected exactly one [$pattern] invocation, found $count"
  line=$(line_of "$DLOG" "$pattern")
  [ "$line" -lt "$topo2_line" ] || fail "main scenario [$pattern] did not precede topo2"
done
for pattern in 'WaylandLivenessDriverKt topology' 'WaylandHotplugDriverKt hotplug' 'WaylandLivenessDriverKt disconnect'; do
  count=$(count_of "$DLOG" "$pattern")
  [ "$count" -eq 1 ] || fail "expected exactly one [$pattern] invocation, found $count"
done
[ "$topo2_line" -lt "$hotplug_line" ] || fail "topo2 did not precede hotplug"
[ "$hotplug_line" -lt "$disconnect_line" ] || fail "hotplug did not precede disconnect"

# Four uniquely named disposable containers, all removed again.
run_calls=$(awk '/^run / { n++ } END { print n + 0 }' "$DLOG")
[ "$run_calls" -eq 4 ] || fail "expected 4 docker run calls, found $run_calls"
created=$(created_containers "$DLOG")
expected_containers=$(printf '%s\n' test-native-main test-native-topo2 test-native-hotplug test-native-disconnect | sort)
[ "$created" = "$expected_containers" ] \
  || fail "container names mismatch: expected [$expected_containers] got [$created]"
rm_calls=$(awk '/^rm / && index($0, " -f ") { n++ } END { print n + 0 }' "$DLOG")
[ "$rm_calls" -eq 4 ] || fail "expected 4 docker rm -f calls, found $rm_calls"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "docker rm -f did not remove every created container: created [$created] removed [$removed]"

# The protected developer containers are never referenced. Matched as whole
# argument tokens so the legitimate /tmp/kadre-wayland-display path (and any
# name merely containing the substring) cannot false-positive.
if grep -qE '(^| )kadre-wayland(-decoration-test)?(:| |$)' "$DLOG"; then
  fail "a protected kadre-wayland container was referenced"
fi

# appid receives the selected sway IPC socket as SWAYSOCK.
appid_swaysock=$(awk 'index($0, "SWAYSOCK=/tmp/xdg-runtime/sway-ipc.1000.42.sock") && index($0, "WaylandLivenessDriverKt appid") { n++ } END { print n + 0 }' "$DLOG")
[ "$appid_swaysock" -eq 1 ] \
  || fail "appid did not receive SWAYSOCK=/tmp/xdg-runtime/sway-ipc.1000.42.sock"

# topo2 receives create_output on its own container with the selected socket.
topo2_create=$(awk 'index($0, "create_output") && index($0, "test-native-topo2") && index($0, "/tmp/xdg-runtime/sway-ipc.1000.42.sock") { n++ } END { print n + 0 }' "$DLOG")
[ "$topo2_create" -eq 1 ] \
  || fail "topo2 did not receive create_output with the selected socket on test-native-topo2"

# disconnect records READY before its single pkill -TERM -x sway.
pkill_calls=$(count_of "$DLOG" 'pkill -TERM -x sway')
[ "$pkill_calls" -eq 1 ] || fail "expected exactly one pkill -TERM -x sway, found $pkill_calls"
pkill_line=$(line_of "$DLOG" 'pkill -TERM -x sway')
ready_line=$(line_of "$DLOG" 'FAKE-DOCKER-EVENT READY disconnect')
[ -n "$ready_line" ] || fail "disconnect never recorded READY disconnect"
[ "$ready_line" -lt "$pkill_line" ] \
  || fail "pkill -TERM -x sway was issued before READY disconnect was recorded"
awk 'index($0, "pkill -TERM -x sway") && index($0, "test-native-disconnect") { found=1 } END { exit !found }' "$DLOG" \
  || fail "pkill -TERM -x sway did not target the disconnect container"
grep -qF 'READY disconnect' "$TMP/logs/disconnect.log" \
  || fail "disconnect log does not record READY disconnect"

printf 'PASS: success run\n'

# --- Test 2: FAKE_FAIL_SCENARIO=hotplug -------------------------------------

printf '== failure run: FAKE_FAIL_SCENARIO=hotplug ==\n'
DLOG="$TMP/docker-fail-hotplug.log"
: > "$DLOG"
# The log directory is deliberately not pre-created: the suite must create it.
if PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native FAKE_FAIL_SCENARIO=hotplug \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-fail-hotplug"; then
  fail "suite succeeded despite FAKE_FAIL_SCENARIO=hotplug"
fi
count=$(count_of "$DLOG" 'WaylandHotplugDriverKt hotplug')
[ "$count" -eq 1 ] || fail "hotplug scenario was not invoked in the FAKE_FAIL_SCENARIO run"
count=$(count_of "$DLOG" 'WaylandLivenessDriverKt disconnect')
[ "$count" -eq 0 ] || fail "disconnect was invoked after the hotplug failure"
created=$(created_containers "$DLOG")
[ -n "$created" ] || fail "no containers were created in the FAKE_FAIL_SCENARIO run"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "cleanup missed containers after the hotplug failure: created [$created] removed [$removed]"

printf 'PASS: FAKE_FAIL_SCENARIO=hotplug run\n'

# --- Test 3: FAKE_NO_READY=1 -------------------------------------------------

printf '== failure run: FAKE_NO_READY=1 ==\n'
DLOG="$TMP/docker-no-ready.log"
: > "$DLOG"
# The log directory is deliberately not pre-created: the suite must create it.
if PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native FAKE_NO_READY=1 \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-no-ready"; then
  fail "suite succeeded despite FAKE_NO_READY=1"
fi
count=$(count_of "$DLOG" 'WaylandLivenessDriverKt disconnect')
[ "$count" -eq 1 ] || fail "disconnect scenario was not invoked in the FAKE_NO_READY run"
count=$(count_of "$DLOG" 'pkill')
[ "$count" -eq 0 ] || fail "pkill was issued although READY disconnect never appeared"

printf 'PASS: FAKE_NO_READY=1 run\n'

printf 'PASS: all run-native-suite orchestration tests passed\n'
