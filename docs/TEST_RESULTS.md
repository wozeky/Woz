# Nuvio Relay — Test & Verification Results (`v2.0.0`)

Last updated: 2026-12-24
Environment: Ubuntu 24.04 x86_64 VM — JDK `21`, Gradle `8.11.1`, AGP `8.9.1`, Kotlin `2.1.0`, Node.js `v22`, Python `3.12`.

> **Honesty Rule:** Every count, duration, benchmark, and checksum below comes directly from actual executed builds and tests in this environment. Loopback VM timings are **not** physical Wi-Fi, router, phone, or TV measurements.

---

## 1. Gerçek Cihazda Doğrulanmamış Özellikler (Physical Device Checklist)

Aşağıdaki özellikler **fiziksel hedef donanımlarda henüz doğrulanmamıştır**:

- [ ] **Infinix GT 20 Pro (Android 16 / XOS) Arka Plan, Pil & Termal Davranış:** Ekran kapalıyken `specialUse` Foreground Service, `WakeLock`/`WifiLock` (3 dk derin boşta bırakma dahil), `OnThermalStatusChangedListener` otomatik kısıtlaması ve XOS pil/otomatik başlatma kısıtlamalarının uzun süreli 4K oynatmadaki gerçek davranışı.
- [ ] **Infinix GT 20 Pro Üzerinde Gerçek `libtorrserver.so` (`MatriX.152`) Çalıştırma:** ARM64 cihazda süreç başlatma, gerçek swarm indirme hızı, `CacheStat` `Pieces`/`Readers` haritasının gerçek torrentlerdeki doğruluğu, `POST /settings` erteleme ve donma watchdog'u.
- [ ] **Samsung One UI Tizen 10 AVPlay & Ses Kodekleri:** Gerçek TV'de 4K HEVC/HDR10/HLG REMUX donanım çözme, HTTP `206` seek, `TrueHD`/`DTS` → `AC-3`/`E-AC-3`/`AAC` geçişi ve varsa Tizen ses dönüştürme yolu.
- [ ] **Samsung Tizen `plugin-http.cjs` Node 4.4.3 Çalışma Zamanı:** Gerçek TV servisi içinde `/relay-network-info` ve `/relay-discover` (`NUVIO_DISCOVER_V2`) UDP yayınının işletim sistemi ve modem güvenlik duvarından geçmesi.
- [ ] **TP-Link EX520v Gerçek Wi-Fi / LAN Performansı:** 5 GHz TCP throughput (Mbps), RTT/jitter, multicast/broadcast davranışı, AP isolation ve DHCP IP değişimi / karşılıklı takas.
- [ ] **Fiziksel Samsung TV'de WGT DUID İmzalama & Kurulum:** `NuvioTVSmart-NuvioRelay-unsigned.wgt` paketinin TV DUID sertifikasıyla imzalanıp **One UI Tizen 10** üzerine kurulması.
- [ ] **Gerçek 2 Telefon + 2 TV Aile Modu Testi:** Prepare-failure cascade, 2-probe hysteresis, warm standby, `sessionId` bazlı düşürme izolasyonu ve aktif oynatma ortasında failover.

---

## 2. Build & Automated Verification Summary (`v2.0.0`)

| Check | Command | Status | Exact Result |
| --- | --- | --- | --- |
| Pinned `TorrServer MatriX.152` Fetch & SHA-256 | `bash android/scripts/fetch-torrserver.sh` | **PASS** | SHA-256: `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522` |
| `libtorrserver.so` & APK 16 KB ELF Check | `python3 android/scripts/verify-16kb-elf.py <apks>` | **PASS** | Both APKs: `libtorrserver.so` & `libandroidx.graphics.path.so` — 3 `PT_LOAD` segments aligned >= 16 KB |
| Android JVM Unit Tests | `cd android && ./gradlew --no-daemon testDebugUnitTest` | **PASS** | **39/39 passed** (0 fail, 0 err, 0 skip) |
| Android Debug & Release APKs | `cd android && ./gradlew --no-daemon assembleDebug assembleRelease` | **PASS** | Debug `42,905,527` B (~41 MB), Release (debug-signed fallback) `34,675,615` B (~33 MB) |
| Tizen ESLint | `cd tizen && npm run lint` | **PASS** | `0` errors, `0` warnings (`--max-warnings 0`) |
| Tizen Relay + `plugin-http` Unit Tests | `node --test "js/core/relay/*.test.mjs" scripts/test-relay-plugin-http.mjs` | **PASS** | **44/44 passed** (`42` relay + `2` plugin-http ES5/UDP v2) |
| Tizen Full Test Suite | `node --test "js/**/*.test.mjs" "scripts/test-*.{mjs,cjs}"` | **PASS** | **2450/2450 passed** (0 fail, 0 cancelled, 0 skipped, `118.56s`) |
| Tizen Unsigned WGT Packaging | `cd tizen && npm run package:tizen` | **PASS** | `tizen/NuvioTV001_2.0.0.wgt` → `dist/NuvioTVSmart-NuvioRelay-unsigned.wgt` (`18,187,147` B, ~17.3 MiB, unsigned) |
| Mock Cross-Stack E2E | `node scripts/test-e2e-relay-stream.mjs` | **PASS** | **10/10 checks** (`1157 Mbps` loopback, `E-AC-3` selected, redaction verified) |
| **Real Kotlin Gateway ↔ Tizen JS E2E** | `node scripts/test-real-gateway-e2e.mjs` | **PASS** | Full real `RelayGatewayServer` + `DiscoveryBroadcaster` UDP v2 + fault injection + 2-TV isolation + `429` rate limit + failover |
| XML Localization Parity | Python ElementTree check | **PASS** | Android `131/131` (0 dupes, 0 missing); Tizen `relay` keys `19/19` (0 dupes, 0 missing) |

---

## 3. Detailed Test Breakdown

### 3.1 Android JVM Unit Tests (`39/39`)
- `AudioCompatAnalyzerTest`: `5/5`
- `DiscoveryBroadcasterTest`: `1/1`
- `EngineProfileMapperTest`: `4/4`
- `RelayGatewayServerTest`: `6/6`
- `SecurityManagerTest`: `13/13`
- `SessionIsolationAndBackpressureTest`: `2/2`
- `StreamHealthEngineTest`: `6/6`
- `TorrServerClientSelectionTest`: `2/2`

> **Bug caught & fixed during v2.0.0 testing:** `RelayGatewayServer.handleClient()` closed the socket in its `finally` block even after handing ownership off to `streamExecutor`, causing `SocketException: Unexpected end of file from server`. Fixed with explicit `socketHandedOff` ownership tracking.

### 3.2 Real Kotlin Gateway ↔ Tizen JS E2E Benchmarks (VM Loopback Only)
Executed via `node scripts/test-real-gateway-e2e.mjs` against two real `RelayGatewayServer` instances, two `DiscoveryBroadcaster` UDP v2 responders, and a synthetic HDR10 MKV HTTP Range upstream:

| Metric (Loopback VM — **NOT** real Wi-Fi/TV) | Measured Value |
| --- | --- |
| UDP v2 discovery (`plugin-http` → `DiscoveryBroadcaster`) | `473 ms` |
| HTTP `/api/v1/ping` RTT | `41 ms` |
| HTTP `206` 2 MB Range transfer + SHA-256 verification | `50 ms` |
| LAN speedtest (8 MB loopback) | `1636.8 Mbps` |
| Failover switch (Phone A stopped → Phone B ready) | `22 ms` |

Also verified end-to-end:
- Pairing rate limit triggers HTTP `429` on the 6th distinct TV request within 1 minute.
- Real EBML `AudioCompatAnalyzer` probe detects `HDR10`, `hasFrontCues: true`, 1 subtitle track, and recommends `E-AC-3` (index `1`) over `TrueHD` (0) and commentary `AAC` (2).
- Two-TV session isolation: dropping TV 1 keeps `engineDropped: false` (`remainingSessions: 1`) and TV 2 continues streaming `206`; dropping the last session yields `engineDropped: true` (`remainingSessions: 0`).
- Thermal/unready Phone A is bypassed in favor of Phone B both in Discovery 2.0 and prepare-failure cascade.

### 3.3 Earlier v1.0.0 vs v2.0.0 Automated Comparison (Measured Only)

| Metric / Coverage | `v1.0.0` (from previous `TEST_RESULTS.md`) | `v2.0.0` (measured this session) |
| --- | --- | --- |
| Android JVM unit tests | `21/21` | **`39/39`** |
| Tizen relay unit tests | `23/23` | **`44/44`** (`42` relay + `2` plugin-http) |
| Tizen full JS suite | `1572/1572` (`js/**/*.test.mjs`) | **`2450/2450`** (`js/**/*.test.mjs` + `scripts/test-*.{mjs,cjs}`) |
| Mock E2E (`test-e2e-relay-stream.mjs`) | `986.9 Mbps` loopback (`10/10`) | `1157 Mbps` loopback (`10/10`) *(loopback jitter varies by VM load)* |
| Real Kotlin ↔ Tizen E2E | *(not present in v1.0.0)* | **PASS** (`1636.8 Mbps` loopback, `473 ms` UDP v2, `22 ms` failover) |

### 3.4 Artifact Checksums (`dist/SHA256SUMS.txt`)
```text
9ef0467c485354039c3f3baada5d231b39cccbde2ff027836e6121fed1659027  app-debug.apk
3d4f0be455b8fae5ee00781ae089d82ba8f07da1fd554bea2c085d532cbcae77  app-release.apk
a1be84c10721753af976addbc039299b9e0276c570a7a4b2e64dafefe512c59b  NuvioTVSmart-NuvioRelay-unsigned.wgt
```

---

## 4. Known Limitations

1. **Unsigned WGT Output:** `NuvioTVSmart-NuvioRelay-unsigned.wgt` must be signed with a Samsung Author/Distributor certificate tied to the TV's DUID before installation (`docs/KURULUM_REHBERI.md`).
2. **Android Release Signing:** Repository keystore secrets are not configured in this VM; `app-release.apk` uses debug signing fallback.
3. **No On-Device Video Transcoding:** Only compatible track selection (and surfacing Tizen's own audio conversion capability when available) is performed.
4. **Upstream `vega/` Test Excluded:** As in upstream `NuvioTVSmart`, `vega/src/lifecycle.test.mjs` is separate from Tizen/Relay suites and CI workflows.
5. **Physical Hardware Pending:** See Section 1 above for real-device checks.
