#!/usr/bin/env bash
set -euo pipefail

# Nuvio Relay monorepo build & verification script.
# Builds and verifies:
#   1. Pinned TorrServer MatriX.152 ARM64 binary (SHA-256 + 16 KB ELF alignment)
#   2. Android unit tests + debug/release APKs + APK 16 KB ELF alignment
#   3. Tizen ESLint + unit tests + unsigned WGT package
#   4. Optional cross-stack E2E test (scripts/test-e2e-relay-stream.mjs)
#   5. Output summary + dist/SHA256SUMS.txt

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="${ROOT_DIR}/dist"
ANDROID_DIR="${ROOT_DIR}/android"
TIZEN_DIR="${ROOT_DIR}/tizen"
SKIP_ANDROID="${SKIP_ANDROID:-0}"
SKIP_TIZEN="${SKIP_TIZEN:-0}"
SKIP_E2E="${SKIP_E2E:-0}"

log() {
  printf '\n==> %s\n' "$1"
}

warn() {
  printf 'WARNING: %s\n' "$1" >&2
}

mkdir -p "${DIST_DIR}"

log "1/4 Fetching & verifying pinned TorrServer (MatriX.152, 16 KB ELF)"
if [[ "${SKIP_ANDROID}" == "1" ]]; then
  echo "SKIP_ANDROID=1 set; skipping TorrServer fetch."
else
  chmod +x "${ANDROID_DIR}/scripts/fetch-torrserver.sh"
  bash "${ANDROID_DIR}/scripts/fetch-torrserver.sh"
fi

log "2/4 Building & testing Android Relay APK"
if [[ "${SKIP_ANDROID}" == "1" ]]; then
  echo "SKIP_ANDROID=1 set; skipping Android build."
else
  if [[ ! -f "${ANDROID_DIR}/gradlew" ]]; then
    echo "ERROR: ${ANDROID_DIR}/gradlew not found." >&2
    exit 1
  fi
  chmod +x "${ANDROID_DIR}/gradlew"
  (
    cd "${ANDROID_DIR}"
    ./gradlew --no-daemon testDebugUnitTest assembleDebug assembleRelease
  )

  mapfile -t APKS < <(find "${ANDROID_DIR}/app/build/outputs/apk" -type f -name '*.apk' | sort)
  if [[ "${#APKS[@]}" -eq 0 ]]; then
    echo "ERROR: No APK files produced under ${ANDROID_DIR}/app/build/outputs/apk" >&2
    exit 1
  fi

  for apk in "${APKS[@]}"; do
    echo "Verifying 16 KB ELF alignment: ${apk}"
    python3 "${ANDROID_DIR}/scripts/verify-16kb-elf.py" "${apk}"
    cp -f "${apk}" "${DIST_DIR}/$(basename "${apk}")"
  done
fi

log "3/4 Linting, testing & packaging unsigned Tizen WGT"
if [[ "${SKIP_TIZEN}" == "1" ]]; then
  echo "SKIP_TIZEN=1 set; skipping Tizen build."
else
  (
    cd "${TIZEN_DIR}"
    if [[ ! -d node_modules ]]; then
      npm ci
    fi
    npm run lint
    npm run build
    node --test "js/**/*.test.mjs" "scripts/test-*.{mjs,cjs}"
    npm run package:tizen
  )

  WGT_SOURCE="$(find "${TIZEN_DIR}" -maxdepth 1 -type f -name '*.wgt' | sort | head -n 1)"
  if [[ -z "${WGT_SOURCE}" ]]; then
    echo "ERROR: No .wgt output found in ${TIZEN_DIR} after npm run package:tizen" >&2
    exit 1
  fi
  cp -f "${WGT_SOURCE}" "${DIST_DIR}/NuvioTVSmart-NuvioRelay-unsigned.wgt"
  echo "Staged unsigned WGT: ${DIST_DIR}/NuvioTVSmart-NuvioRelay-unsigned.wgt"
fi

log "4/4 Running cross-stack E2E relay tests"
E2E_SCRIPT="${ROOT_DIR}/scripts/test-e2e-relay-stream.mjs"
REAL_E2E_SCRIPT="${ROOT_DIR}/scripts/test-real-gateway-e2e.mjs"
if [[ "${SKIP_E2E}" == "1" ]]; then
  echo "SKIP_E2E=1 set; skipping E2E tests."
else
  if [[ -f "${E2E_SCRIPT}" ]]; then
    node "${E2E_SCRIPT}"
  fi
  if [[ "${SKIP_ANDROID}" != "1" && -f "${REAL_E2E_SCRIPT}" ]]; then
    node "${REAL_E2E_SCRIPT}"
  fi
fi

log "Build Summary & SHA-256 Checksums"
shopt -s nullglob
ARTIFACTS=("${DIST_DIR}"/*.apk "${DIST_DIR}"/*-unsigned.wgt)
shopt -u nullglob

if [[ "${#ARTIFACTS[@]}" -eq 0 ]]; then
  warn "No artifacts found in ${DIST_DIR}."
else
  SUM_FILE="${DIST_DIR}/SHA256SUMS.txt"
  (
    cd "${DIST_DIR}"
    for f in *.apk *-unsigned.wgt; do
      [[ -e "$f" ]] || continue
      sha256sum "$f"
    done > "${SUM_FILE}"
  )
  ls -lh "${ARTIFACTS[@]}"
  echo ""
  cat "${SUM_FILE}"
  echo ""
  echo "Checksums saved to: ${SUM_FILE}"
fi

cat <<'EOF'

NOTE: NuvioTVSmart-NuvioRelay-unsigned.wgt is UNSIGNED.
Samsung Tizen TVs (including One UI Tizen 10) cannot install unsigned .wgt files directly.
Sign the WGT with a Samsung Author/Distributor certificate bound to your TV's DUID
before installation. See docs/KURULUM_REHBERI.md for phone-only and PC options.
EOF
