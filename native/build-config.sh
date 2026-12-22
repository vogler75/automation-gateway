#!/usr/bin/env bash
set -euo pipefail

SUFFIX="${1:-}"
if [ $# -gt 0 ]; then
  shift
fi

APP_NAME="app${SUFFIX}"
CONFIG_DIR="config${SUFFIX}"

export JAVA_OPTS="-agentlib:native-image-agent=config-merge-dir=${CONFIG_DIR} ${JAVA_OPTS:-}"
exec "./source/${APP_NAME}/bin/${APP_NAME}" "$@"
