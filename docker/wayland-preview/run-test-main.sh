#!/usr/bin/env bash
set -euo pipefail
container="${1:?container name required}"
main_class="${2:?main class required}"
shift 2
docker exec -e XDG_RUNTIME_DIR=/tmp/xdg-runtime \
  -e WAYLAND_DISPLAY="$(docker exec "$container" cat /tmp/kadre-wayland-display)" \
  "$container" /opt/java/openjdk/bin/java \
  --enable-native-access=ALL-UNNAMED \
  -cp '/opt/kadre-conformance:/opt/kadre-conformance/*' \
  "$main_class" "$@"
