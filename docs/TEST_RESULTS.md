# Nuvio Relay — Test & Verification Results

Last updated: 2026-12-23
Environment: Ubuntu 24.04 x86_64 VM — JDK `21.0.13`, Gradle `8.11.1`, AGP `8.9.1`, Kotlin `2.1.0`, Node.js `v22.23.5`, Python `3.12`.

> **Honesty Rule:** Every count, duration, and checksum below comes directly from actual executed builds and tests in this environment. No hardware behavior is claimed as verified without running on the physical device.

---

## 1. Gerçek Cihazda Doğrulanmamış Özellikler

Aşağıdaki özellikler **fiziksel hedef donanımlarda henüz doğrulanmamıştır** ve emülatör/JVM/birim testleriyle garanti edilemez:

- [ ] **Infinix GT 20 Pro (Android 16 / XOS) Arka Plan & Pil Davranışı:** Ekran kapalıyken `specialUse` Foreground Service, `WakeLock`/`WiFiLock` ve XOS pil/otomatik başlatma/Doze kısıtlamalarının uzun süreli 4K oynatma sırasında süreci öldürüp öldürmediği.
- [ ] **Infinix GT 20 Pro Üzerinde Gerçek `libtorrserver.so` Çalıştırma:** ARM64 cihaz üzerinde `TorrServer MatriX.152` sürecinin başlatılması, DHT/tracker/peer keşfi, gerçek swarm indirme hızı ve sıcaklık davranışı.
- [ ] **Samsung One UI Tizen 10 AVPlay Donanım Çözme & Ses Kodekleri:** Gerçek TV üzerinde 4K HEVC/HDR/REMUX akışlarında donanım çözme, HTTP `206 Partial Content` seek davranışı ve **TrueHD / DTS** ile **AC-3 / E-AC-3 / AAC** ses izi geçişleri.
- [ ] **TP-Link EX520v Gerçek Wi-Fi / LAN Performansı:** Router üzerinden telefon ↔ TV gerçek 5 GHz TCP throughput (Mbps), RTT/jitter, multicast/NSD/UDP keşif paketlerinin geçişi ve AP isolation etkileri.
- [ ] **Fiziksel Samsung TV'de WGT DUID İmzalama & Kurulum:** `NuvioTVSmart-NuvioRelay-unsigned.wgt` paketinin `Apps2Samsung` (Android APK) veya Tizen CLI ile TV DUID sertifikasıyla imzalanıp **One UI Tizen 10** üzerine başarıyla kurulup başlatılması.
- [ ] **Gerçek 2 Telefonlu Aile Modu Failover Testi:** Aktif oynatma sırasında birincil telefon ağdan çıktığında ikincil telefondan kaldığı saniyeden devam etme gecikmesi ve kararlılığı.

---

## 2. Build & Automated Verification Summary

| Check | Command | Status | Exact Result / Notes |
| --- | --- | --- | --- |
| Pinned `TorrServer MatriX.152` Fetch & SHA-256 | `android/scripts/fetch-torrserver.sh` | **PASS** | SHA-256: `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522` (61.8 MB) |
| `libtorrserver.so` 16 KB ELF Check | `python3 android/scripts/verify-16kb-elf.py android/app/src/main/jniLibs/arm64-v8a/libtorrserver.so` | **PASS** | 3 `PT_LOAD` segments aligned to >= 16 KB (`0x4000`) |
| Android JVM Unit Tests | `cd android && ./gradlew --no-daemon testDebugUnitTest` | **PASS** | **21/21 passed** (0 failed, 0 skipped) |
| Android Debug & Release APK Build | `cd android && ./gradlew --no-daemon assembleDebug assembleRelease` | **PASS** | Debug `42,790,263` B (~41M), Release (debug-signed fallback) `34,591,087` B (~33M) — `BUILD SUCCESSFUL in 1m 11s` |
| Built APK 16 KB ELF Verification | `python3 android/scripts/verify-16kb-elf.py <apk>` | **PASS** | Both APKs: `libtorrserver.so` (3 `PT_LOAD`) & `libandroidx.graphics.path.so` (3 `PT_LOAD`) aligned >= 16 KB |
| Tizen ESLint | `cd tizen && npm run lint` | **PASS** | 0 errors, 0 warnings (`--max-warnings 0`) |
| Tizen Relay Unit Tests | `cd tizen && node --test "js/core/relay/*.test.mjs"` | **PASS** | **23/23 passed** (0 failed) |
| Tizen Full JS Unit Tests | `cd tizen && node --test "js/**/*.test.mjs"` | **PASS** | **1572/1572 passed** (0 failed, 0 skipped, ~63.1s) |
| Tizen Script Tests | `cd tizen && node --test "scripts/test-*.{mjs,cjs}"` | **PASS** | Upstream `vega/src/lifecycle.test.mjs` excluded (missing separate `@noble/ciphers/aes.js` vega dep); all Tizen/script tests passed |
| Tizen Unsigned WGT Packaging | `cd tizen && npm run package:tizen` | **PASS** | `tizen/NuvioTV001_1.8.1.wgt` → staged as `dist/NuvioTVSmart-NuvioRelay-unsigned.wgt` (`18,132,525` B, ~18M, unsigned) |
| Cross-stack E2E Relay Stream Test | `node scripts/test-e2e-relay-stream.mjs` | **PASS** | **10/10 checks passed** (discovery, 401 guard, PIN/poll pair, Range `206`/seek SHA-256, TrueHD→E-AC-3 selection, separated risk warnings, speedtest, failover, redaction, drop invalidation) |
| GitHub Actions — Android CI | Run [`51415886358`](https://github.com/wozeky/Woz/actions/runs/51415886358) | **PASS** | `4m 07s` — SDK 36, TorrServer SHA-256 + 16 KB ELF, unit tests, debug/release APK, APK 16 KB ELF, artifact upload |
| GitHub Actions — Tizen CI | Run [`51415710235`](https://github.com/wozeky/Woz/actions/runs/51415710235) | **PASS** | `3m 37s` — ESLint, build, Tizen/Relay unit tests, unsigned WGT packaging, artifact upload |

---

## 3. Detailed Sections

### 3.1 Android JVM Unit Tests
- **Command:** `cd android && ./gradlew --no-daemon testDebugUnitTest`
- **Total tests:** `21` passed / `0` failed / `0` skipped
- **Suites:**
  - `AudioCompatAnalyzerTest`: `4/4` passed
  - `EngineProfileMapperTest`: `3/3` passed
  - `RelayGatewayServerTest`: `5/5` passed (real `ServerSocket` test against mock HTTP Range server: ping, 401 unauthorized, PIN pair → prepare → Range `206` → `HEAD` → drop token invalidation + log redaction, single-use pending pair approval, speedtest)
  - `SecurityManagerTest`: `9/9` passed

### 3.2 16 KB ELF Page-Size Verification (Android 16)
- **Script:** `android/scripts/verify-16kb-elf.py`
- **Raw `libtorrserver.so`:** `PASS` — 3 `PT_LOAD` segments aligned to >= 16 KB (`0x4000`).
- **Debug APK (`NuvioRelay-arm64-debug.apk`):**
  - `PASS` `lib/arm64-v8a/libandroidx.graphics.path.so`: 3 `PT_LOAD` segments aligned to >= 16 KB
  - `PASS` `lib/arm64-v8a/libtorrserver.so`: 3 `PT_LOAD` segments aligned to >= 16 KB
- **Release APK (`NuvioRelay-arm64-release-debugsigned.apk`):**
  - `PASS` `lib/arm64-v8a/libandroidx.graphics.path.so`: 3 `PT_LOAD` segments aligned to >= 16 KB
  - `PASS` `lib/arm64-v8a/libtorrserver.so`: 3 `PT_LOAD` segments aligned to >= 16 KB

### 3.3 Tizen Lint, Tests & Unsigned WGT Packaging
- **Node.js version:** `v22.23.5`
- **`npm run lint`:** PASS (0 errors, 0 warnings)
- **`js/core/relay/*.test.mjs`:** 23/23 PASS
- **`js/**/*.test.mjs`:** 1572/1572 PASS (0 fail, 0 skipped, ~63.1s)
- **Packaged WGT filename:** `dist/NuvioTVSmart-NuvioRelay-unsigned.wgt` (**unsigned**)
- **WGT size / SHA-256:** `18,132,525` bytes (~18 MB) / `24cc7f938866c0ba0166935de35ecdf3e44bbe1e05cc1a08265cc38c22a69275`
- **Note on upstream Vega test:** `npm test` in upstream `NuvioTVSmart` includes `vega/src/lifecycle.test.mjs`, which fails due to missing separate `vega/` dependency `@noble/ciphers/aes.js`. CI workflows (`tizen-ci.yml`, `release.yml`) and `scripts/build-all.sh` run `npm run build` followed by `node --test "js/**/*.test.mjs" "scripts/test-*.{mjs,cjs}"`, covering all Tizen and Relay code.

### 3.4 Cross-Stack E2E & Open-Licensed Media Test
- **Script:** `scripts/test-e2e-relay-stream.mjs`
- **Media fixture:** `CC0-1.0 synthetic open-licensed Matroska/binary test fixture` (`2,097,152` bytes, valid EBML Matroska header)
- **Result:** **PASS (10/10 checks)**
  - `GET /api/v1/ping` discovery beacon (zero token leakage)
  - Unauthorized request rejection (`401`)
  - 6-digit PIN pairing + approval polling pairing
  - `POST /api/v1/torrents/prepare` → ephemeral `streamToken`
  - `HEAD` (`200`, `Accept-Ranges: bytes`) + `Range: bytes=0-65535` (`206`) + mid-file seek `Range: bytes=1048576-1114111` (`206`) with SHA-256 integrity match
  - Matroska audio codec probe (`TrueHD Atmos` → auto-select `E-AC-3`) + separated `CODEC_AUDIO_UNSUPPORTED` / `TORRENT_SWARM_SLOW` warnings (no false `LAN_BOTTLENECK`)
  - Phone ↔ TV LAN speed test (`986.9 Mbps` loopback → `REMUX_4K_READY`)
  - Family Mode mid-playback failover (`Kayra Infinix GT 20 Pro` → `Abi Telefon`, `resumeSeconds = 1423`)
  - Diagnostics report strict secret redaction (TXT + JSON)
  - `POST /api/v1/torrents/drop` invalidating stream token (`403`)

### 3.5 Artifact Checksums (`dist/SHA256SUMS.txt`)
```text
2530e54747bd99425e97178ce0983edfa41ef29ed80cd4ff3b9394c5043cee27  NuvioRelay-arm64-debug.apk
9985c8bae53719b7fbcc4c2a2af6243f0341b8ef1d13129e49a304ee6b7209d6  NuvioRelay-arm64-release-debugsigned.apk
24cc7f938866c0ba0166935de35ecdf3e44bbe1e05cc1a08265cc38c22a69275  NuvioTVSmart-NuvioRelay-unsigned.wgt
```

---

## 4. Known Limitations

1. **Unsigned WGT Output:** CI and `./scripts/build-all.sh` produce `NuvioTVSmart-NuvioRelay-unsigned.wgt`. Samsung Tizen TVs require a DUID-bound Author/Distributor signature before installation (`docs/KURULUM_REHBERI.md`).
2. **No On-the-Fly Audio Transcoding:** Incompatible lossless tracks (e.g., Dolby TrueHD / DTS on certain Tizen TV models) are **not** transcoded in this version; the client relies on Matroska EBML probing to select compatible tracks (AC-3 / E-AC-3 / AAC) when present in the container.
3. **Android Release Signing Secrets:** Repository signing secrets are not set, so the release APK uses debug signing fallback (for sideloading/testing).
4. **No Automated Self-Updater:** In-app update checking/installation is deferred to a future release.
5. **Swarm Bandwidth Ceiling:** Local relay tuning cannot overcome a 0-seed or bandwidth-starved external torrent swarm; use the 4-dimension diagnostic guide in `docs/RESEARCH.md` to isolate swarm vs LAN vs codec vs AVPlay issues.
6. **Physical Hardware Testing Pending:** See Section 1 above for exact items not yet verified on real hardware.
