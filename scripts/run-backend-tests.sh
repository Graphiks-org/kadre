#!/usr/bin/env bash
# Exécute des tâches Gradle de backend sous le watchdog de groupe de processus.
# Usage : scripts/run-backend-tests.sh <nom> <délai-secondes> <tâches gradle…>
set -euo pipefail

if (( $# < 3 )); then
    echo "Usage: $0 <name> <timeout-seconds> <gradle-task>..." >&2
    exit 64
fi

NAME="$1"
TIMEOUT_SECONDS="$2"
shift 2

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DIAGNOSTICS_DIR="$REPO_ROOT/build/ci-diagnostics"
LOG_FILE="$DIAGNOSTICS_DIR/tests.log"

source "$SCRIPT_DIR/lib/process-watchdog.sh"

mkdir -p "$DIAGNOSTICS_DIR"
cd "$REPO_ROOT"

echo "Kadre backend tests ($NAME): started (timeout ${TIMEOUT_SECONDS}s)"
set +e
run_with_timeout "$TIMEOUT_SECONDS" ./gradlew "$@" --no-daemon --console=plain 2>&1 | tee "$LOG_FILE"
STATUSES=("${PIPESTATUS[@]}")
set -e

CMD_STATUS="${STATUSES[0]}"
TEE_STATUS="${STATUSES[1]}"

if (( TEE_STATUS != 0 )); then
    echo "Kadre backend tests ($NAME): could not write $LOG_FILE (status $TEE_STATUS)" >&2
    exit "$TEE_STATUS"
fi
if (( CMD_STATUS != 0 )); then
    echo "Kadre backend tests ($NAME): failed (status $CMD_STATUS; log: $LOG_FILE)" >&2
    exit "$CMD_STATUS"
fi
echo "Kadre backend tests ($NAME): passed"
