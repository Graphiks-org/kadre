#!/usr/bin/env bash
# Brings up a wlroots headless sway session, then mirrors it over VNC on port 5900.
#
# The socket name sway picks is discovered rather than assumed: it is written to
# /tmp/kadre-wayland-display so that `docker exec` clients can join the same session
# without guessing between wayland-0 and wayland-1.
set -euo pipefail

mkdir -p "$XDG_RUNTIME_DIR"
chmod 0700 "$XDG_RUNTIME_DIR"

sway --config /etc/kadre/sway.conf >/tmp/kadre-sway.log 2>&1 &
sway_pid=$!

socket=""
for _ in $(seq 1 150); do
    while IFS= read -r candidate; do
        if [ -S "$candidate" ]; then
            socket=$candidate
            break
        fi
    done < <(find "$XDG_RUNTIME_DIR" -maxdepth 1 -name 'wayland-[0-9]*' 2>/dev/null)
    [ -n "$socket" ] && break
    if ! kill -0 "$sway_pid" 2>/dev/null; then
        echo "sway exited before publishing a socket:" >&2
        tail -n 40 /tmp/kadre-sway.log >&2
        exit 1
    fi
    sleep 0.2
done

if [ -z "$socket" ]; then
    echo "sway never published a wayland socket:" >&2
    tail -n 40 /tmp/kadre-sway.log >&2
    exit 1
fi

export WAYLAND_DISPLAY
WAYLAND_DISPLAY=$(basename "$socket")
printf '%s' "$WAYLAND_DISPLAY" >/tmp/kadre-wayland-display

mkdir -p "$HOME/.config/wayvnc"
cp /etc/kadre/wayvnc.conf "$HOME/.config/wayvnc/config"
wayvnc 0.0.0.0 5900 >/tmp/kadre-wayvnc.log 2>&1 &
sleep 1

echo "session ready: WAYLAND_DISPLAY=$WAYLAND_DISPLAY, VNC on :5900"
tail -n 5 /tmp/kadre-wayvnc.log || true

exec sleep infinity
