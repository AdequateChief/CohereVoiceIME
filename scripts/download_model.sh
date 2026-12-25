#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
TARGET_DIR="${PROJECT_ROOT}/app/src/main/assets/cohere-nano"
ARCHIVE_NAME="sherpa-onnx-cohere-transcribe-2.0-nano-int8.tar.bz2"
EXTRACT_DIR_NAME="sherpa-onnx-cohere-transcribe-2.0-nano-int8"
ARCHIVE_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/${ARCHIVE_NAME}"

REQUIRED_FILES=(
    "cohere-encoder.int8.onnx"
    "cohere-decoder.int8.onnx"
    "tokens.txt"
)

mkdir -p "${TARGET_DIR}"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

echo "Downloading official k2-fsa Cohere Transcribe 2.0 Nano (int8) archive:"
echo "  ${ARCHIVE_URL}"
echo
curl -fSL --progress-bar -o "${TMP_DIR}/${ARCHIVE_NAME}" "${ARCHIVE_URL}"

echo
echo "Extracting ${ARCHIVE_NAME}..."
tar -xjf "${TMP_DIR}/${ARCHIVE_NAME}" -C "${TMP_DIR}"

# Remove any legacy model files before copying official k2-fsa v2 files
rm -f "${TARGET_DIR}/encoder.onnx" \
      "${TARGET_DIR}/encoder.onnx.data" \
      "${TARGET_DIR}/decoder.onnx" \
      "${TARGET_DIR}/decoder.onnx.data"

for file in "${REQUIRED_FILES[@]}"; do
    src="${TMP_DIR}/${EXTRACT_DIR_NAME}/${file}"
    if [[ ! -s "${src}" ]]; then
        echo "ERROR: Expected file missing or empty in archive: ${src}" >&2
        exit 1
    fi
    mv -f "${src}" "${TARGET_DIR}/${file}"
done

echo
echo "Done. Installed ASR model files in ${TARGET_DIR}:"
ls -lh "${TARGET_DIR}"

# Download official k2-fsa English online punctuation model for seam stitching
PUNCT_TARGET_DIR="${PROJECT_ROOT}/app/src/main/assets/punct-en"
PUNCT_ARCHIVE_NAME="sherpa-onnx-online-punct-en-2024-08-06.tar.bz2"
PUNCT_EXTRACT_DIR_NAME="sherpa-onnx-online-punct-en-2024-08-06"
PUNCT_ARCHIVE_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/punctuation-models/${PUNCT_ARCHIVE_NAME}"
PUNCT_REQUIRED_FILES=(
    "model.int8.onnx"
    "bpe.vocab"
)

mkdir -p "${PUNCT_TARGET_DIR}"

echo
echo "Downloading official k2-fsa English online punctuation archive:"
echo "  ${PUNCT_ARCHIVE_URL}"
echo
curl -fSL --progress-bar -o "${TMP_DIR}/${PUNCT_ARCHIVE_NAME}" "${PUNCT_ARCHIVE_URL}"

echo
echo "Extracting ${PUNCT_ARCHIVE_NAME}..."
tar -xjf "${TMP_DIR}/${PUNCT_ARCHIVE_NAME}" -C "${TMP_DIR}"

for file in "${PUNCT_REQUIRED_FILES[@]}"; do
    src="${TMP_DIR}/${PUNCT_EXTRACT_DIR_NAME}/${file}"
    if [[ ! -s "${src}" ]]; then
        echo "ERROR: Expected punctuation file missing or empty in archive: ${src}" >&2
        exit 1
    fi
    mv -f "${src}" "${PUNCT_TARGET_DIR}/${file}"
done

echo
echo "Done. Installed punctuation model files in ${PUNCT_TARGET_DIR}:"
ls -lh "${PUNCT_TARGET_DIR}"
