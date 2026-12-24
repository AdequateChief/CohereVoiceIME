#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
LIBS_DIR="${PROJECT_ROOT}/app/libs"
AAR_NAME="sherpa-onnx-2.0.4.aar"
AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/${AAR_NAME}"
DEST="${LIBS_DIR}/${AAR_NAME}"

mkdir -p "${LIBS_DIR}"

echo "Downloading ${AAR_NAME} into ${LIBS_DIR}..."
curl -fL --progress-bar -o "${DEST}.tmp" "${AAR_URL}"
mv "${DEST}.tmp" "${DEST}"

echo "Done:"
ls -lh "${DEST}"
