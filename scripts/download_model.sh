#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
TARGET_DIR="${PROJECT_ROOT}/app/src/main/assets/cohere-nano"
BASE_URL="https://huggingface.co/Sporer/sherpa-onnx-cohere-transcribe-2.0-nano-int8/resolve/main"

FILES=(
    "encoder.onnx"
    "encoder.onnx.data"
    "decoder.onnx"
    "decoder.onnx.data"
    "tokens.txt"
)

mkdir -p "${TARGET_DIR}"

echo "Downloading Cohere Transcribe 2.0 Nano (int8) model files into:"
echo "  ${TARGET_DIR}"
echo

for file in "${FILES[@]}"; do
    dest="${TARGET_DIR}/${file}"
    url="${BASE_URL}/${file}"
    echo "-> Downloading ${file}..."
    curl -fSL --progress-bar -o "${dest}.tmp" "${url}"
    mv "${dest}.tmp" "${dest}"
done

echo
echo "Done. Downloaded files:"
ls -lh "${TARGET_DIR}"
