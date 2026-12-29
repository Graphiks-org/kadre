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
#   - KADRE_NATIVE_DIAGNOSTICS=1 with a first-scenario failure: the same
#     nonzero exit as the default-off failure, diagnostic-main.log carrying
#     every required capture marker, the native probe copied in and run with
#     the scenario client environment, every capture call recorded before the
#     first docker rm -f, and cleanup of the registered container
#   - KADRE_NATIVE_DIAGNOSTICS unset or any other value: no capture calls and
#     no diagnostic logs; 0 leaves the fake-Docker call sequence byte-identical
#     to unset; 1 with a zero suite exit captures nothing
#   - FAKE_PROBE_EXIT=7 during capture: every registered container is still
#     captured with probe_exit=7 recorded, the original exit status survives,
#     and cleanup still removes every container
#   - FAKE_DISPLAY_UNREADY=1 with FAKE_SLEEP_EXIT=42: the display-file cat
#     fails, so the unguarded `sleep 0.1` in wait_ready is reached on its first
#     attempt after the container is registered; the fake sleep exits 42 and
#     set -e exits the shell with that status WITHOUT die() (die() would exit 1
#     and print "run-native-suite: error:"). With KADRE_NATIVE_DIAGNOSTICS=1
#     the diagnostics are still captured before rm -f and the original status
#     42 survives; unset, nothing is captured and the status is still 42
#
# Fault injection lives in the fake docker (FAKE_FAIL_SCENARIO, FAKE_NO_READY,
# FAKE_PROBE_EXIT, FAKE_DISPLAY_UNREADY) and the fake sleep (FAKE_SLEEP_EXIT);
# the fake sleep exits 0 immediately unless FAKE_SLEEP_EXIT is set, so bounded
# readiness polls never wait in real time.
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
#   docker exec <c> cat /tmp/kadre-wayland-display    -> prints wayland-0, or
#     exits 1 with a cat error when FAKE_DISPLAY_UNREADY=1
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
#   docker logs <c>                                   -> FAKE-CONTAINER-LOGS <c>
#   docker exec <c> cat /tmp/kadre-sway.log           -> FAKE-SWAY-LOG
#   docker exec <c> cat /tmp/kadre-wayvnc.log         -> FAKE-WAYVNC-LOG
#   docker exec <c> ls -la /tmp/xdg-runtime           -> listing whose leading
#     mode character is the file type (sockets srwxr-xr-x)
#   docker exec <c> find ... -name 'wayland-[0-9]*'   -> fake selection result
#   docker exec <c> ps -ef                            -> fake process list
#   docker exec <c> sh -c 'ldconfig -p | grep ...'    -> fake wayland/xkbcommon
#     ldconfig entries
#   docker exec <c> sh -c 'sha256sum .../*.jar'       -> fake jar hash line
#   docker exec ... java ... /tmp/WaylandNativeProbe.java
#     -> fake probe output (WAYLAND_DISPLAY=<wayland-0>, unix_connect=ok,
#     library_lookup=ok, wl_display_connect_null=false), exit FAKE_PROBE_EXIT
#
# Fault injection:
#   FAKE_FAIL_SCENARIO=<name>  the Java invocation mapped to <name> prints
#                              "RESULT 1 failure(s)" and exits 1
#   FAKE_NO_READY=1            the disconnect Java invocation omits its
#                              "READY disconnect" line
#   FAKE_PROBE_EXIT=<n>        the native probe invocation prints its output
#                              and exits <n> (default 0)
#   FAKE_DISPLAY_UNREADY=1     the display-file cat fails with a cat error, so
#                              wait_ready's unguarded sleep is reached (drives
#                              a set -e exit that bypasses die() when combined
#                              with FAKE_SLEEP_EXIT)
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

    # Native probe invocation (diagnostics capture path): java with the probe
    # source file. Prints the fake probe output; FAKE_PROBE_EXIT injects a
    # probe failure so the test can prove the capture helper is fail-safe.
    for argument in "$@"; do
      case "$argument" in
        *WaylandNativeProbe*)
          printf 'WAYLAND_DISPLAY=<wayland-0>\n'
          printf 'socket=/tmp/xdg-runtime/wayland-0 exists=true\n'
          printf 'unix_connect=ok\n'
          printf 'library_lookup=ok\n'
          printf 'wl_display_connect_null=false\n'
          exit "${FAKE_PROBE_EXIT:-0}"
          ;;
      esac
    done

    # Non-Java exec commands.
    command=${1:-}
    case "$command" in
      cat)
        case "${2:-}" in
          /tmp/kadre-wayland-display)
            if [ "${FAKE_DISPLAY_UNREADY:-0}" = "1" ]; then
              printf 'cat: /tmp/kadre-wayland-display: No such file or directory\n' >&2
              exit 1
            fi
            printf 'wayland-0\n'
            ;;
          /proc/*/comm)
            printf 'sway\n'
            ;;
          /tmp/kadre-sway.log)
            printf 'FAKE-SWAY-LOG\n'
            ;;
          /tmp/kadre-wayvnc.log)
            printf 'FAKE-WAYVNC-LOG\n'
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
          exit 0
        fi
        # sh -c '<script>' (diagnostics capture): mirror the identifiable
        # output of the script's key command.
        for argument in "$@"; do
          case "$argument" in
            *ldconfig*)
              printf '\tlibwayland-client.so.0 (libc6,x86-64) => /lib/x86_64-linux-gnu/libwayland-client.so.0\n'
              printf '\tlibxkbcommon.so.0 (libc6,x86-64) => /lib/x86_64-linux-gnu/libxkbcommon.so.0\n'
              exit 0
              ;;
            *sha256sum*)
              printf '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  /opt/kadre-conformance/fake-dist.jar\n'
              exit 0
              ;;
          esac
        done
        exit 0
        ;;
      ls | find | ps)
        # Diagnostics capture commands (ls -la /tmp/xdg-runtime, find ... -name
        # 'wayland-[0-9]*', ps -ef). An invocation that names the sway-ipc
        # pattern keeps the pre-existing socket-discovery answer below.
        case " $* " in
          *sway-ipc*) ;;
          *)
            case "$command" in
              ls)
                # Leading mode character is the file type (d, s, -).
                printf 'total 12\n'
                printf 'drwx------ 2 root root 4096 Jan  1 00:00 .\n'
                printf 'drwxrwxrwt 1 root root 4096 Jan  1 00:00 ..\n'
                printf 'srwxr-xr-x 1 root root    0 Jan  1 00:00 sway-ipc.1000.42.sock\n'
                printf 'srwxr-xr-x 1 root root    0 Jan  1 00:00 wayland-0\n'
                printf '%s\n' '-rw-r----- 1 root root    0 Jan  1 00:00 wayland-0.lock'
                exit 0
                ;;
              find)
                printf '/tmp/xdg-runtime/wayland-0\n'
                printf '/tmp/xdg-runtime/wayland-0.lock\n'
                exit 0
                ;;
              ps)
                printf 'UID          PID    PPID  C STIME TTY          TIME CMD\n'
                printf 'root           1       0  0 00:00 ?        00:00:00 sleep infinity\n'
                printf 'root          15       1  0 00:00 ?        00:00:00 sway --config /etc/kadre/sway.conf\n'
                exit 0
                ;;
            esac
            ;;
        esac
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
  logs)
    # docker logs <container> (diagnostics capture): fake container log output.
    printf 'FAKE-CONTAINER-LOGS %s\n' "${1:-}"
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
# FAKE_SLEEP_EXIT=<n> makes it exit <n> instead, so a test can drive an
# unguarded sleep in the suite (wait_ready, or the disconnect READY poll) into
# a set -e exit that bypasses die().
exit "${FAKE_SLEEP_EXIT:-0}"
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

# Number of lines in file $1 that only the diagnostics capture path can
# produce (docker logs, the native probe, and the capture-only exec commands).
# Always exits 0 so set -e cannot trip on it.
capture_calls() {
  awk '/^logs / || /WaylandNativeProbe/ || /kadre-sway\.log/ || /kadre-wayvnc\.log/ || /ldconfig/ || /sha256sum/ || /wayland-\[0-9\]/ { n++ } END { print n + 0 }' "$1"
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

# Default-off: the diagnostics capture path must not run.
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "diagnostics capture ran although KADRE_NATIVE_DIAGNOSTICS is unset"
[ -z "$(find "$TMP/logs" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic log files exist although KADRE_NATIVE_DIAGNOSTICS is unset"

printf 'PASS: success run\n'

# --- Test 2: FAKE_FAIL_SCENARIO=hotplug -------------------------------------

printf '== failure run: FAKE_FAIL_SCENARIO=hotplug ==\n'
DLOG="$TMP/docker-fail-hotplug.log"
: > "$DLOG"
# The log directory is deliberately not pre-created: the suite must create it.
hotplug_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native FAKE_FAIL_SCENARIO=hotplug \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-fail-hotplug" || hotplug_rc=$?
[ "$hotplug_rc" -ne 0 ] || fail "suite succeeded despite FAKE_FAIL_SCENARIO=hotplug"
count=$(count_of "$DLOG" 'WaylandHotplugDriverKt hotplug')
[ "$count" -eq 1 ] || fail "hotplug scenario was not invoked in the FAKE_FAIL_SCENARIO run"
count=$(count_of "$DLOG" 'WaylandLivenessDriverKt disconnect')
[ "$count" -eq 0 ] || fail "disconnect was invoked after the hotplug failure"
created=$(created_containers "$DLOG")
[ -n "$created" ] || fail "no containers were created in the FAKE_FAIL_SCENARIO run"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "cleanup missed containers after the hotplug failure: created [$created] removed [$removed]"

# Default-off: the diagnostics capture path must not run.
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "diagnostics capture ran although KADRE_NATIVE_DIAGNOSTICS is unset"
[ -z "$(find "$TMP/logs-fail-hotplug" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic log files exist although KADRE_NATIVE_DIAGNOSTICS is unset"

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

# Default-off: the diagnostics capture path must not run.
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "diagnostics capture ran although KADRE_NATIVE_DIAGNOSTICS is unset"
[ -z "$(find "$TMP/logs-no-ready" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic log files exist although KADRE_NATIVE_DIAGNOSTICS is unset"

printf 'PASS: FAKE_NO_READY=1 run\n'

# --- Test 4: non-die() failure (set -e via the unguarded sleep in wait_ready) -

printf '== non-die failure: FAKE_DISPLAY_UNREADY=1 FAKE_SLEEP_EXIT=42 ==\n'

# The fake docker refuses the display file (FAKE_DISPLAY_UNREADY=1), so
# wait_ready's unguarded `sleep 0.1` is reached on its first attempt AFTER the
# container is registered; the fake sleep exits 42 (FAKE_SLEEP_EXIT=42) and
# set -e exits the shell with that status WITHOUT die() — die() would exit 1
# and print "run-native-suite: error:". 42 (not 1) makes the status itself
# prove both that die() was bypassed and that the original status survives
# cleanup. See followup-waitready-premise-check.txt: without the display
# fault the fake cat succeeds and wait_ready's sleep is never reached.

# Baseline: the same non-die failure with diagnostics left unset.
DLOG="$TMP/docker-nondie-baseline.log"
: > "$DLOG"
nondie_base_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  FAKE_DISPLAY_UNREADY=1 FAKE_SLEEP_EXIT=42 \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-nondie-baseline" \
  2>"$TMP/nondie-baseline.stderr" || nondie_base_rc=$?
[ "$nondie_base_rc" -eq 42 ] \
  || fail "non-die baseline exit was $nondie_base_rc, expected the fake sleep status 42"
if grep -qF 'run-native-suite: error:' "$TMP/nondie-baseline.stderr"; then
  fail "non-die baseline failure was routed through die()"
fi
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "non-die baseline invoked the capture path although KADRE_NATIVE_DIAGNOSTICS is unset"
[ -z "$(find "$TMP/logs-nondie-baseline" -name 'diagnostic-*.log' -print)" ] \
  || fail "non-die baseline wrote diagnostic logs although KADRE_NATIVE_DIAGNOSTICS is unset"

# Opt-in: the same non-die failure must still capture before cleanup and keep 42.
DLOG="$TMP/docker-nondie.log"
: > "$DLOG"
NONDIE_LOGS="$TMP/logs-nondie"
nondie_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  KADRE_NATIVE_DIAGNOSTICS=1 FAKE_DISPLAY_UNREADY=1 FAKE_SLEEP_EXIT=42 \
  bash "$SUITE" "$TMP/dist" fake-image "$NONDIE_LOGS" \
  2>"$TMP/nondie.stderr" || nondie_rc=$?
[ "$nondie_rc" -eq 42 ] \
  || fail "non-die opt-in exit was $nondie_rc, expected the original status 42"
[ "$nondie_rc" -eq "$nondie_base_rc" ] \
  || fail "diagnostics changed the non-die exit status: baseline=$nondie_base_rc opt-in=$nondie_rc"
if grep -qF 'run-native-suite: error:' "$TMP/nondie.stderr"; then
  fail "non-die opt-in failure was routed through die()"
fi

# Capture happened for the registered container, before any docker rm -f.
[ -f "$NONDIE_LOGS/diagnostic-main.log" ] \
  || fail "diagnostic-main.log was not written after the non-die failure"
for absent in topo2 hotplug disconnect; do
  [ ! -e "$NONDIE_LOGS/diagnostic-$absent.log" ] \
    || fail "diagnostic-$absent.log exists although that container was never registered"
done
# The display read failed during capture (the fault is still active), yet the
# later captures — the native probe last — still ran: fail-safe by construction.
grep -qF 'No such file or directory' "$NONDIE_LOGS/diagnostic-main.log" \
  || fail "non-die diagnostic-main.log does not show the failed display read"
grep -qF '=== native probe ===' "$NONDIE_LOGS/diagnostic-main.log" \
  || fail "non-die diagnostic-main.log is missing the native probe section"
grep -qF 'probe_exit=0' "$NONDIE_LOGS/diagnostic-main.log" \
  || fail "non-die diagnostic-main.log is missing probe_exit=0 (a failed display read must not stop later captures)"
created=$(created_containers "$DLOG")
[ "$created" = "test-native-main" ] \
  || fail "unexpected containers in the non-die run: [$created]"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "cleanup missed containers in the non-die run: created [$created] removed [$removed]"
count=$(count_of "$DLOG" 'WaylandNativeProbe')
[ "$count" -eq 2 ] \
  || fail "expected one probe cp and one probe exec in the non-die run, found $count WaylandNativeProbe lines"
first_rm=$(line_of "$DLOG" 'rm -f')
[ -n "$first_rm" ] || fail "no docker rm -f recorded in the non-die run"
late_capture=$(awk -v rm="$first_rm" '
  /^logs / || /WaylandNativeProbe/ || /kadre-sway\.log/ || /kadre-wayvnc\.log/ || /ldconfig/ || /sha256sum/ || /wayland-\[0-9\]/ {
    if (NR >= rm) n++
  }
  END { print n + 0 }' "$DLOG")
[ "$late_capture" -eq 0 ] \
  || fail "diagnostic capture ran at or after the first docker rm -f in the non-die run"

printf 'PASS: non-die() failure run\n'

# --- Test 5: KADRE_NATIVE_DIAGNOSTICS=1 with a first-scenario failure --------

printf '== diagnostics run: KADRE_NATIVE_DIAGNOSTICS=1 FAKE_FAIL_SCENARIO=conformance ==\n'

# Baseline: the same failure with diagnostics left unset.
DLOG="$TMP/docker-diag-baseline.log"
: > "$DLOG"
baseline_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native FAKE_FAIL_SCENARIO=conformance \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-diag-baseline" || baseline_rc=$?
[ "$baseline_rc" -ne 0 ] || fail "baseline run succeeded despite FAKE_FAIL_SCENARIO=conformance"
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "baseline run invoked the capture path although KADRE_NATIVE_DIAGNOSTICS is unset"

DLOG="$TMP/docker-diagnostics.log"
: > "$DLOG"
DIAG_LOGS="$TMP/logs-diagnostics"
diag_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  KADRE_NATIVE_DIAGNOSTICS=1 FAKE_FAIL_SCENARIO=conformance \
  bash "$SUITE" "$TMP/dist" fake-image "$DIAG_LOGS" || diag_rc=$?
[ "$diag_rc" -ne 0 ] || fail "suite succeeded despite FAKE_FAIL_SCENARIO=conformance with diagnostics enabled"
[ "$diag_rc" -eq "$baseline_rc" ] \
  || fail "diagnostics changed the suite exit status: baseline=$baseline_rc diagnostics=$diag_rc"

# Only the registered container (main) is captured, and cleanup still runs.
[ -f "$DIAG_LOGS/diagnostic-main.log" ] || fail "diagnostic-main.log was not written"
for absent in topo2 hotplug disconnect; do
  [ ! -e "$DIAG_LOGS/diagnostic-$absent.log" ] \
    || fail "diagnostic-$absent.log exists although that container was never registered"
done
created=$(created_containers "$DLOG")
[ "$created" = "test-native-main" ] \
  || fail "unexpected containers in the diagnostics run: [$created]"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "cleanup missed containers in the diagnostics run: created [$created] removed [$removed]"

# The diagnostic log carries every required capture marker.
DIAG="$DIAG_LOGS/diagnostic-main.log"
for marker in \
  '=== container ===' \
  'test-native-main' \
  '=== docker logs ===' \
  'FAKE-CONTAINER-LOGS test-native-main' \
  '=== display ===' \
  '=== runtime dir ===' \
  'srwxr-xr-x' \
  '=== wayland socket selection ===' \
  '/tmp/xdg-runtime/wayland-0' \
  '=== sway log ===' \
  'FAKE-SWAY-LOG' \
  '=== wayvnc log ===' \
  'FAKE-WAYVNC-LOG' \
  '=== processes ===' \
  'sway --config /etc/kadre/sway.conf' \
  '=== wayland libraries ===' \
  'libwayland-client.so.0' \
  'libxkbcommon.so.0' \
  '=== distribution jar hashes ===' \
  'fake-dist.jar' \
  '=== native probe ===' \
  'WAYLAND_DISPLAY=<wayland-0>' \
  'unix_connect=ok' \
  'wl_display_connect_null=false' \
  'probe_exit=0'; do
  grep -qF "$marker" "$DIAG" || fail "diagnostic-main.log is missing marker: $marker"
done
# The jar hash section carries a real SHA-256 hex digest.
grep -qE '[0-9a-f]{64}  /opt/kadre-conformance/' "$DIAG" \
  || fail "diagnostic-main.log jar hash section has no SHA-256 digest"
# The native probe section is last, so it cannot erase earlier evidence.
probe_section=$(line_of "$DIAG" '=== native probe ===')
[ -n "$probe_section" ] || fail "diagnostic-main.log has no native probe section"
sections_after_probe=$(awk -v p="$probe_section" '/^=== / && NR > p { n++ } END { print n + 0 }' "$DIAG")
[ "$sections_after_probe" -eq 0 ] \
  || fail "a capture section follows the native probe section in diagnostic-main.log"
# The display section specifically carries the raw display-file value.
awk '/^=== display ===$/{f=1;next} /^=== /{f=0} f && index($0,"wayland-0"){found=1} END{exit !found}' "$DIAG" \
  || fail "diagnostic-main.log display section does not contain wayland-0"

# The native probe is copied into the container and run with the same
# XDG_RUNTIME_DIR and WAYLAND_DISPLAY as the scenario client.
count=$(count_of "$DLOG" 'WaylandNativeProbe')
[ "$count" -eq 2 ] \
  || fail "expected exactly one probe cp and one probe exec, found $count WaylandNativeProbe lines"
awk '$1 == "cp" && index($0, "docker/wayland-preview/WaylandNativeProbe.java") && index($0, "test-native-main:/tmp/WaylandNativeProbe.java") { found=1 } END { exit !found }' "$DLOG" \
  || fail "probe source was not copied into test-native-main"
awk '$1 == "exec" && index($0, "WaylandNativeProbe") && index($0, "test-native-main") && index($0, "XDG_RUNTIME_DIR=/tmp/xdg-runtime") && index($0, "WAYLAND_DISPLAY=wayland-0") { found=1 } END { exit !found }' "$DLOG" \
  || fail "probe did not run on test-native-main with the scenario client environment"

# Proof from DOCKER_LOG: every capture call precedes the first docker rm -f.
first_rm=$(line_of "$DLOG" 'rm -f')
[ -n "$first_rm" ] || fail "no docker rm -f recorded in the diagnostics run"
late_capture=$(awk -v rm="$first_rm" '
  /^logs / || /WaylandNativeProbe/ || /kadre-sway\.log/ || /kadre-wayvnc\.log/ || /ldconfig/ || /sha256sum/ || /wayland-\[0-9\]/ {
    if (NR >= rm) n++
  }
  END { print n + 0 }' "$DLOG")
[ "$late_capture" -eq 0 ] \
  || fail "diagnostic capture ran at or after the first docker rm -f"
early_capture=$(awk -v rm="$first_rm" '
  /^logs / || /WaylandNativeProbe/ { if (NR < rm) n++ }
  END { print n + 0 }' "$DLOG")
[ "$early_capture" -gt 0 ] \
  || fail "no diagnostic capture was recorded before the first docker rm -f"

# The protected developer containers are never referenced.
if grep -qE '(^| )kadre-wayland(-decoration-test)?(:| |$)' "$DLOG"; then
  fail "a protected kadre-wayland container was referenced"
fi

printf 'PASS: KADRE_NATIVE_DIAGNOSTICS=1 failure run\n'

# --- Test 6: diagnostics gating (unset, other value, opt-in success) ----------

printf '== diagnostics gating: unset vs other value vs opt-in success ==\n'

# (i) Unset + failure: no capture; reference exit status and call sequence.
DLOG="$TMP/docker-gate-unset.log"
: > "$DLOG"
unset_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native FAKE_FAIL_SCENARIO=conformance \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-gate-unset" || unset_rc=$?
[ "$unset_rc" -ne 0 ] || fail "gate run (unset) succeeded despite FAKE_FAIL_SCENARIO=conformance"
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "capture path ran with KADRE_NATIVE_DIAGNOSTICS unset"
[ -z "$(find "$TMP/logs-gate-unset" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic logs written with KADRE_NATIVE_DIAGNOSTICS unset"

# (ii) Any other value (0) + failure: same status, byte-identical call sequence.
DLOG="$TMP/docker-gate-zero.log"
: > "$DLOG"
zero_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  KADRE_NATIVE_DIAGNOSTICS=0 FAKE_FAIL_SCENARIO=conformance \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-gate-zero" || zero_rc=$?
[ "$zero_rc" -eq "$unset_rc" ] \
  || fail "KADRE_NATIVE_DIAGNOSTICS=0 changed the exit status: unset=$unset_rc zero=$zero_rc"
cmp -s "$TMP/docker-gate-unset.log" "$DLOG" \
  || fail "KADRE_NATIVE_DIAGNOSTICS=0 changed the fake-Docker call sequence"
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "capture path ran with KADRE_NATIVE_DIAGNOSTICS=0"
[ -z "$(find "$TMP/logs-gate-zero" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic logs written with KADRE_NATIVE_DIAGNOSTICS=0"

# (iii) Opt-in with a zero suite exit: no capture.
DLOG="$TMP/docker-gate-success.log"
: > "$DLOG"
success_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native KADRE_NATIVE_DIAGNOSTICS=1 \
  bash "$SUITE" "$TMP/dist" fake-image "$TMP/logs-gate-success" || success_rc=$?
[ "$success_rc" -eq 0 ] || fail "opt-in success run exited $success_rc"
[ "$(capture_calls "$DLOG")" -eq 0 ] \
  || fail "capture path ran on a zero suite exit status"
[ -z "$(find "$TMP/logs-gate-success" -name 'diagnostic-*.log' -print)" ] \
  || fail "diagnostic logs written on a zero suite exit status"

printf 'PASS: diagnostics gating\n'

# --- Test 7: diagnostics are fail-safe when the probe itself fails -----------

printf '== diagnostics fail-safety: FAKE_PROBE_EXIT=7 FAKE_FAIL_SCENARIO=hotplug ==\n'
DLOG="$TMP/docker-diag-probe-fail.log"
: > "$DLOG"
SAFE_LOGS="$TMP/logs-diag-probe-fail"
safe_rc=0
PATH="$TMP/bin:$PATH" DOCKER_LOG="$DLOG" KADRE_NATIVE_PREFIX=test-native \
  KADRE_NATIVE_DIAGNOSTICS=1 FAKE_FAIL_SCENARIO=hotplug FAKE_PROBE_EXIT=7 \
  bash "$SUITE" "$TMP/dist" fake-image "$SAFE_LOGS" || safe_rc=$?
[ "$safe_rc" -ne 0 ] || fail "suite succeeded despite FAKE_FAIL_SCENARIO=hotplug"
# hotplug_rc is the default-off exit status captured in test 2 above.
[ "$safe_rc" -eq "$hotplug_rc" ] \
  || fail "probe failure replaced the suite exit status: default-off=$hotplug_rc diagnostics=$safe_rc"

# Every registered container is still captured despite the failing probe, and
# the failure is recorded without erasing the earlier sections.
for suffix in main topo2 hotplug; do
  [ -f "$SAFE_LOGS/diagnostic-$suffix.log" ] \
    || fail "diagnostic-$suffix.log missing; a failed probe must not stop later captures"
  grep -qF 'probe_exit=7' "$SAFE_LOGS/diagnostic-$suffix.log" \
    || fail "diagnostic-$suffix.log does not record probe_exit=7"
  grep -qF 'FAKE-SWAY-LOG' "$SAFE_LOGS/diagnostic-$suffix.log" \
    || fail "diagnostic-$suffix.log lost earlier captures after the probe failure"
  grep -qF 'WAYLAND_DISPLAY=<wayland-0>' "$SAFE_LOGS/diagnostic-$suffix.log" \
    || fail "diagnostic-$suffix.log is missing the probe output"
done
[ ! -e "$SAFE_LOGS/diagnostic-disconnect.log" ] \
  || fail "diagnostic-disconnect.log exists although disconnect was never registered"

# Cleanup still removes every registered container, and capture still precedes it.
created=$(created_containers "$DLOG")
expected_created=$(printf '%s\n' test-native-main test-native-topo2 test-native-hotplug | sort)
[ "$created" = "$expected_created" ] \
  || fail "unexpected containers in the fail-safety run: [$created]"
removed=$(removed_containers "$DLOG")
[ "$removed" = "$created" ] \
  || fail "probe failure prevented cleanup: created [$created] removed [$removed]"
count=$(count_of "$DLOG" 'WaylandNativeProbe')
[ "$count" -eq 6 ] \
  || fail "expected probe cp+exec on each of the 3 containers, found $count WaylandNativeProbe lines"
first_rm=$(line_of "$DLOG" 'rm -f')
[ -n "$first_rm" ] || fail "no docker rm -f recorded in the fail-safety run"
late_capture=$(awk -v rm="$first_rm" '
  /^logs / || /WaylandNativeProbe/ || /kadre-sway\.log/ || /kadre-wayvnc\.log/ || /ldconfig/ || /sha256sum/ || /wayland-\[0-9\]/ {
    if (NR >= rm) n++
  }
  END { print n + 0 }' "$DLOG")
[ "$late_capture" -eq 0 ] \
  || fail "diagnostic capture ran at or after the first docker rm -f in the fail-safety run"

printf 'PASS: diagnostics fail-safety run\n'

printf 'PASS: all run-native-suite orchestration tests passed\n'
