#!/usr/bin/env bash
# test-wayland-session.sh — real-sway integration test for the Wayland socket
# selection in docker/wayland-preview/session.sh.
#
# Usage: bash .github/scripts/test-wayland-session.sh <image>
#
#   <image>  preview image name or ID containing real sway/wayvnc and the
#            /etc/kadre configuration (for local RED/GREEN runs the proven
#            local preview image is used)
#
# The test exercises the REAL worktree session.sh against REAL sway socket
# files inside one uniquely named disposable container. It never greps source
# text and adds no production test hook:
#
#   - the container starts with the entrypoint overridden, so the image's own
#     session.sh is not what runs; the CURRENT worktree session.sh is copied
#     in and executed instead, so the same image tests old and new bytes
#     without a rebuild
#   - a test-only `find` double is placed earlier in PATH inside the
#     container. For the socket-selection query it waits until the real
#     sway-created socket AND its regular lock file both exist (shell glob
#     plus [ -S ]/[ -f ]), then prints the regular lock FIRST and the real
#     socket SECOND — the exact enumeration order the CI runs exhibited. It
#     deliberately does not honor extra predicates such as -type for this
#     query, so only a script-level per-candidate [ -S ] check can reject the
#     lock file.
#   - session.sh runs with real sway and wayvnc under an isolated
#     XDG_RUNTIME_DIR and HOME; the wait is bounded and the exit trap removes
#     only this test's own uniquely named container
#   - the test independently discovers the real socket(s) itself (shell glob
#     plus [ -S ] in a fresh exec environment, never the find double) and
#     asserts the published /tmp/kadre-wayland-display equals the real socket
#     basename and is not a .lock name
#
# Exit codes:
#   0  GREEN — the assertions hold
#   1  RED — an assertion failed (on the old session.sh the forced lock-first
#      order makes the published value wayland-N.lock); the log proves the
#      fixture itself found a real socket
#   2  fixture/error failure — NOT a valid RED (image missing, no real socket
#      discovered, session never published, ...)
set -euo pipefail

if [ "$#" -ne 1 ]; then
    printf 'usage: test-wayland-session.sh <image>\n' >&2
    exit 2
fi
IMAGE=$1

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
SESSION="$ROOT/docker/wayland-preview/session.sh"

fixture_error() {
    printf 'FIXTURE ERROR: %s\n' "$*" >&2
    exit 2
}

[ -f "$SESSION" ] || fixture_error "worktree session.sh not found: $SESSION"
docker image inspect "$IMAGE" >/dev/null 2>&1 || fixture_error "image not found: $IMAGE"

TMP=$(mktemp -d)
NAME="kadre-session-test-$$-$(date +%s)"
TEST_XDG=/tmp/kadre-session-test-xdg
TEST_HOME=/tmp/kadre-session-test-home

cleanup() {
    status=$?
    trap - EXIT
    if [ -n "${NAME:-}" ]; then
        docker rm -f "$NAME" >/dev/null 2>&1 || true
    fi
    rm -rf "$TMP"
    exit "$status"
}
trap cleanup EXIT

# --- test-only find double ----------------------------------------------------

mkdir -p "$TMP/find-bin"
cat > "$TMP/find-bin/find" <<'FAKE_FIND_EOF'
#!/bin/bash
# Test-only find double injected by test-wayland-session.sh.
#
# Recognizes the socket-selection query by its -name 'wayland-[0-9]*'
# predicate. Any other predicates on that query (such as -type) are
# deliberately NOT honored: the double models the raw enumeration order the CI
# runs exhibited, so only a script-level per-candidate [ -S ] check can reject
# the regular lock file. Every other invocation is delegated to the real
# /usr/bin/find.
#
# For the selection query it waits (bounded) until the real sway-created
# socket AND its regular lock file both exist — discovered with a shell glob
# plus [ -S ]/[ -f ] — then prints the regular lock FIRST and the real socket
# SECOND, deterministically modeling the CI enumeration order.
set -u

selection=0
previous=''
for argument in "$@"; do
    if [ "$previous" = "-name" ] && [ "$argument" = 'wayland-[0-9]*' ]; then
        selection=1
        break
    fi
    previous=$argument
done

if [ "$selection" -ne 1 ]; then
    if [ -x /usr/bin/find ]; then
        exec /usr/bin/find "$@"
    fi
    exit 0
fi

runtime_dir=$1
for _ in $(seq 1 100); do
    socket=''
    lock=''
    for candidate in "$runtime_dir"/wayland-[0-9]*; do
        [ -e "$candidate" ] || continue
        if [ -S "$candidate" ]; then
            socket=$candidate
        elif [ -f "$candidate" ]; then
            lock=$candidate
        fi
    done
    if [ -n "$socket" ] && [ -n "$lock" ]; then
        printf '%s\n' "$lock"
        printf '%s\n' "$socket"
        exit 0
    fi
    sleep 0.1
done
exit 0
FAKE_FIND_EOF
chmod +x "$TMP/find-bin/find"

# --- disposable container ------------------------------------------------------

printf '== starting disposable container %s from image %s ==\n' "$NAME" "$IMAGE"
docker run -d --name "$NAME" --entrypoint /bin/bash "$IMAGE" -c 'sleep infinity' >/dev/null

docker exec "$NAME" mkdir -p /tmp/kadre-test-bin
docker cp "$SESSION" "$NAME:/tmp/kadre-session-under-test.sh"
docker cp "$TMP/find-bin/find" "$NAME:/tmp/kadre-test-bin/find"
docker exec "$NAME" chmod 0755 /tmp/kadre-session-under-test.sh /tmp/kadre-test-bin/find

printf '== running worktree session.sh with real sway/wayvnc (find double first in PATH) ==\n'
docker exec -d \
    -e XDG_RUNTIME_DIR="$TEST_XDG" \
    -e HOME="$TEST_HOME" \
    -e PATH="/tmp/kadre-test-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" \
    "$NAME" /bin/bash -c '/bin/bash /tmp/kadre-session-under-test.sh >/tmp/kadre-session-output.log 2>&1'

# --- bounded wait for the published display ------------------------------------

published=''
for ((attempt = 0; attempt < 150; attempt++)); do
    if published=$(docker exec "$NAME" cat /tmp/kadre-wayland-display 2>/dev/null); then
        if [ -n "$published" ]; then
            break
        fi
    fi
    sleep 0.2
done

# --- best-effort settle before evidence capture --------------------------------
# Give the session a bounded moment to print its ready line and finish the
# wayvnc log so the capture below is complete. Absence of the ready line is not
# itself a failure — the assertions below decide the verdict.
for ((attempt = 0; attempt < 25; attempt++)); do
    if docker exec "$NAME" grep -q 'session ready' /tmp/kadre-session-output.log 2>/dev/null; then
        break
    fi
    sleep 0.2
done

# --- evidence capture (before the container is removed) ------------------------

published=$(docker exec "$NAME" cat /tmp/kadre-wayland-display 2>/dev/null || true)

# Independent discovery: a fresh exec environment (image default PATH — the
# find double is not on it), shell glob plus [ -S ]/[ -f ], never the double.
socket_list=$(docker exec -e XDG_RUNTIME_DIR="$TEST_XDG" "$NAME" /bin/bash -c '
    for candidate in "$XDG_RUNTIME_DIR"/wayland-[0-9]*; do
        [ -S "$candidate" ] || continue
        basename "$candidate"
    done
' 2>/dev/null || true)
lock_list=$(docker exec -e XDG_RUNTIME_DIR="$TEST_XDG" "$NAME" /bin/bash -c '
    for candidate in "$XDG_RUNTIME_DIR"/wayland-[0-9]*; do
        [ -f "$candidate" ] || continue
        basename "$candidate"
    done
' 2>/dev/null || true)
session_output=$(docker exec "$NAME" cat /tmp/kadre-session-output.log 2>/dev/null || true)
wayvnc_log=$(docker exec "$NAME" cat /tmp/kadre-wayvnc.log 2>/dev/null || true)
sway_log_tail=$(docker exec "$NAME" tail -n 15 /tmp/kadre-sway.log 2>/dev/null || true)
runtime_listing=$(docker exec "$NAME" ls -la "$TEST_XDG" 2>/dev/null || true)

printf 'published /tmp/kadre-wayland-display: %s\n' "${published:-<none>}"
printf 'independent real sockets ([ -S ]): %s\n' "$(printf '%s' "$socket_list" | tr '\n' ' ')"
printf 'independent regular files ([ -f ]): %s\n' "$(printf '%s' "$lock_list" | tr '\n' ' ')"
printf '%s\n' '--- session output ---'
printf '%s\n' "$session_output"
printf '%s\n' '--- wayvnc log ---'
printf '%s\n' "$wayvnc_log"
printf '%s\n' '--- sway log tail ---'
printf '%s\n' "$sway_log_tail"
printf '%s\n' '--- runtime dir listing ---'
printf '%s\n' "$runtime_listing"

# --- fixture gates: these failures are NOT a valid RED --------------------------

[ -n "$published" ] \
    || fixture_error "session never published /tmp/kadre-wayland-display (see session output above)"
[ -n "$socket_list" ] \
    || fixture_error "independent discovery found no real Unix socket; the fixture proves nothing (see listings above)"

# --- assertions -----------------------------------------------------------------

socket_count=$(printf '%s\n' "$socket_list" | grep -c .)
red=0

case "$published" in
    *.lock)
        printf 'FAIL: published display <%s> is a .lock name, not a Unix socket\n' "$published" >&2
        red=1
        ;;
esac

if [ "$socket_count" -eq 1 ]; then
    if [ "$published" != "$socket_list" ]; then
        printf 'FAIL: published display <%s> does not equal the independently discovered real socket <%s>\n' \
            "$published" "$socket_list" >&2
        red=1
    fi
else
    member=0
    while IFS= read -r socket_name; do
        if [ "$socket_name" = "$published" ]; then
            member=1
        fi
    done <<< "$socket_list"
    if [ "$member" -ne 1 ]; then
        printf 'FAIL: published display <%s> is not among the real sockets <%s>\n' \
            "$published" "$(printf '%s' "$socket_list" | tr '\n' ' ')" >&2
        red=1
    fi
fi

if [ "$red" -ne 0 ]; then
    printf 'RESULT lock-first regression reproduced\n'
    exit 1
fi

printf 'PASS: published display <%s> equals the real socket and is not a .lock name\n' "$published"
printf 'RESULT ok\n'
