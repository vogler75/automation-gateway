#!/usr/bin/env bash
set -euo pipefail

SUFFIX="${1:-}"
APP_NAME="app${SUFFIX}"

echo "Building ${APP_NAME} distribution..."
(cd ../source && ./gradlew ":${APP_NAME}:distTar")

echo "Unpacking ${APP_NAME}..."
mkdir -p source
rm -rf "source/${APP_NAME}"
tar xf "../source/${APP_NAME}/build/distributions/${APP_NAME}.tar" -C source

grep "^CLASSPATH=" "source/${APP_NAME}/bin/${APP_NAME}" | sed 's/^CLASSPATH=//' > classpath.txt

echo "Ready (${APP_NAME})."
