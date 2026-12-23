#!/usr/bin/env bash
set -euo pipefail

TAG="MatriX.152"
ASSET="TorrServer-android-arm64"
EXPECTED_SHA256="168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522"
URL="https://github.com/YouROK/TorrServer/releases/download/${TAG}/${ASSET}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${ANDROID_DIR}/app/src/main/jniLibs/arm64-v8a"
OUT_FILE="${OUT_DIR}/libtorrserver.so"

mkdir -p "${OUT_DIR}"

if [[ -f "${OUT_FILE}" ]]; then
  ACTUAL="$(sha256sum "${OUT_FILE}" | awk '{print $1}')"
  if [[ "${ACTUAL}" == "${EXPECTED_SHA256}" ]]; then
    echo "TorrServer ${TAG} (${ASSET}) already present and SHA-256 verified."
    python3 "${SCRIPT_DIR}/verify-16kb-elf.py" "${OUT_FILE}"
    exit 0
  fi
  echo "Existing file checksum mismatch (${ACTUAL}); re-downloading..."
  rm -f "${OUT_FILE}"
fi

TMP_FILE="$(mktemp)"
trap 'rm -f "${TMP_FILE}"' EXIT

echo "Downloading ${URL}..."
curl -fSL --retry 3 --retry-delay 2 -o "${TMP_FILE}" "${URL}"

ACTUAL="$(sha256sum "${TMP_FILE}" | awk '{print $1}')"
if [[ "${ACTUAL}" != "${EXPECTED_SHA256}" ]]; then
  echo "ERROR: SHA-256 mismatch!"
  echo "  Expected: ${EXPECTED_SHA256}"
  echo "  Actual:   ${ACTUAL}"
  exit 1
fi

chmod 0755 "${TMP_FILE}"
mv "${TMP_FILE}" "${OUT_FILE}"
echo "Verified and installed ${OUT_FILE} (${ACTUAL})"
python3 "${SCRIPT_DIR}/verify-16kb-elf.py" "${OUT_FILE}"
