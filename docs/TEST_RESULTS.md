# Nuvio Relay — Test & Verification Results (`v2.0.2`)

Last updated: 2026-12-29
Environments:
- **Local VM:** Ubuntu 24.04 x86_64 — Node.js `v22`, Python `3.12` (local Maven Central egress hit HTTP `429` rate limit, so full Android Gradle/lint/APK/16 KB ELF/real-gateway E2E verification ran on official GitHub Actions runners).
- **GitHub Actions CI (`PR #1`):** `Android CI` run [`52550814290`](https://github.com/wozeky/Woz/actions/runs/52550814290) & `Tizen CI` run [`52550814173`](https://github.com/wozeky/Woz/actions/runs/52550814173) — JDK `21` (Temurin), Gradle `8.11.1`, AGP `8.9.1`, Kotlin `2.1.0`, Node.js `22`.

> **Honesty Rule:** Every count, duration, benchmark, and checksum below comes directly from actual executed builds and tests in this session. Loopback VM/CI timings are **not** physical Wi-Fi, router, phone, or TV measurements.

---

## 1. Gerçek Cihazda Doğrulanmamış Özellikler (Physical Device Checklist)

Aşağıdaki özellikler **fiziksel hedef donanımlarda henüz doğrulanmamıştır**:

- [ ] **Infinix GT 20 Pro (Android 16 / XOS) Arka Plan, Pil & Termal Davranış:** Ekran kapalıyken `specialUse` Foreground Service, periyodik `WakeLock` yenileme (6 sa / 12 sa), `WifiLock` (3 dk derin boşta bırakma dahil), `OnThermalStatusChangedListener` ısınma kısıtlaması + 15 sn soğuma histerezis geri dönüşü ve XOS pil/otomatik başlatma kısıtlamalarının uzun süreli 4K oynatmadaki gerçek davranışı.
- [ ] **Infinix GT 20 Pro Üzerinde Gerçek `libtorrserver.so` (`MatriX.152`) Çalıştırma:** ARM64 cihazda süreç başlatma, gerçek swarm indirme hızı, `CacheStat` `Pieces`/`Readers` haritasının gerçek torrentlerdeki doğruluğu, `POST /settings` erteleme ve donma watchdog'u.
- [ ] **Samsung One UI Tizen 10 AVPlay, HDR, Altyazı & Ses Kodekleri:** Gerçek TV'de 4K HEVC/HDR10/HLG REMUX donanım çözme, HTTP `206` ileri/geri sarma (`seekTargetMs` timeout kurtarma dahil), altyazı senkronizasyonu, `TrueHD`/`DTS` → `AC-3`/`E-AC-3`/`AAC` geçişi ve varsa Tizen ses dönüştürme yolu.
- [ ] **Samsung Tizen `plugin-http.cjs` Node 4.4.3 Çalışma Zamanı:** Gerçek TV servisi içinde `/relay-network-info` arayüz sıralaması ve `/relay-discover` (`NUVIO_DISCOVER_V2`) UDP yayınının işletim sistemi ve modem güvenlik duvarından geçmesi.
- [ ] **TP-Link EX520v Gerçek Wi-Fi / LAN Performansı:** 5 GHz TCP throughput (Mbps), RTT/jitter, multicast/broadcast davranışı, AP isolation ve DHCP IP değişimi / karşılıklı takas.
- [ ] **Fiziksel Samsung TV'de WGT DUID İmzalama & Kurulum:** `NuvioTVSmart-NuvioRelay-unsigned.wgt` paketinin TV DUID sertifikasıyla imzalanıp **One UI Tizen 10** üzerine kurulması.
- [ ] **Gerçek 2 Telefon + 2 TV Aile Modu Testi:** Çoklu yedek failover kaskadı, 2-probe hysteresis, warm standby ve `prewarmGeneration` yarışı, `sessionId` bazlı düşürme/supersede izolasyonu ve aktif oynatma ortasında failover.

---

## 2. Build & Automated Verification Summary (`v2.0.2`)

| Check | Where / Command | Status | Exact Result |
| --- | --- | --- | --- |
| Pinned `TorrServer MatriX.152` Fetch & SHA-256 | Local VM & `Android CI` (`fetch-torrserver.sh`) | **PASS** | SHA-256: `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522` |
| `libtorrserver.so` & APK 16 KB ELF Check | `Android CI` (`verify-16kb-elf.py`) | **PASS** | Both APKs: `libtorrserver.so` & `libandroidx.graphics.path.so` — 3 `PT_LOAD` segments aligned >= 16 KB |
| Android JVM Unit Tests | `Android CI` (`./gradlew --no-daemon testDebugUnitTest`) | **PASS** | **53/53 passed** (0 fail, 0 err, 0 skip) |
| Android Static Analysis (`lintDebug`) | `Android CI` (`lintDebug`) | **PASS** | **`0` errors, `27` warnings** (`RelayTileService.kt` pre-API-34 fallback suppressed; API 34+ uses `PendingIntent`) |
| Android Debug & Release APKs | `Android CI` (`assembleDebug assembleRelease`) | **PASS** | Debug `41M` (`app-debug.apk`), Release (debug-signed fallback) `34M` (`app-release.apk`) |
| Tizen ESLint | Local VM & `Tizen CI` (`npm run lint`) | **PASS** | **`0` errors, `0` warnings** (`--max-warnings 0`) |
| Tizen Relay + AVPlay + `plugin-http` Unit Tests | Local VM (`node --test ...`) | **PASS** | **66/66 passed** (incl. new `relaySettingsStore.test.mjs`) |
| Tizen Full Test Suite | `Tizen CI` (`node --test "js/**/*.test.mjs" "scripts/test-*.{mjs,cjs}"`) | **PASS** | **2472/2472 passed** (0 fail, 0 cancelled, 0 skipped, `94.31s`) |
| Tizen Unsigned WGT Packaging (Local VM) | `cd tizen && npm run package:tizen` | **PASS** | `tizen/NuvioTV001_2.0.2.wgt` (`18,199,943` B, `update.json` version `"2.0.2"`) |
| Tizen Unsigned WGT Packaging (CI) | `Tizen CI` (`npm run package:tizen`) | **PASS** | `dist/NuvioTVSmart-NuvioRelay-unsigned.wgt` (`18M`, SHA-256 `544bfa63ef82b7ce59994d8881f2b08c3ce3e6f589458d87280e18b4bf90f124`) |
| Mock Cross-Stack E2E | Local VM & `Tizen CI` (`node scripts/test-e2e-relay-stream.mjs`) | **PASS** | **10/10 checks** (`299.6 Mbps` local loopback, `E-AC-3` selected, redaction verified) |
| **Real Kotlin Gateway ↔ Tizen JS E2E** | `Android CI` (`node scripts/test-real-gateway-e2e.mjs`) | **PASS** | Full real `RelayGatewayServer` + `DiscoveryBroadcaster` UDP v2 + same-TV superseding (`401`) + 2-TV isolation + `429` rate limit + sequential `seekCount=0` + failover |
| Android XML Localization Parity | Local VM Python ElementTree check | **PASS** | `values/strings.xml` vs `values-tr/strings.xml`: 0 missing, 0 extra |

---

## 3. Detailed Test Breakdown

### 3.1 Android JVM Unit Tests (`53/53`)
- `AudioCompatAnalyzerTest`: `5/5`
- `DiscoveryBroadcasterTest`: `1/1`
- `EngineProfileMapperTest`: `4/4`
- `RelayGatewayServerTest`: `11/11` *(+`METADATA_TIMEOUT` 503, per-hash telemetry isolation, sequential/HEAD seek counting, per-file probe cache isolation, `requestSeq` rewind guard, ping activity check)*
- `SecurityManagerTest`: `14/14`
- `SessionIsolationAndBackpressureTest`: `7/7` *(+same-TV session superseding, `activePreloads` `PreloadHandle` race)*
- `StreamHealthEngineTest`: `7/7` *(+zero contiguous runway with filled cache)*
- `TorrServerClientSelectionTest`: `4/4` *(+`Season 2/05.1080p.DDP5.1.mkv` & tech-tag stripping, `hasPieceMap` zero contiguous bytes)*

### 3.2 Real Kotlin Gateway ↔ Tizen JS E2E Benchmarks (`Android CI` Loopback Only)
Executed via `node scripts/test-real-gateway-e2e.mjs` on GitHub Actions runner `52550814290` against two real `RelayGatewayServer` instances, two `DiscoveryBroadcaster` UDP v2 responders, and a synthetic HDR10 MKV HTTP Range upstream:

| Metric (CI Loopback — **NOT** real Wi-Fi/TV) | `v2.0.0` | `v2.0.2` |
| --- | --- | --- |
| UDP v2 discovery (`plugin-http` → `DiscoveryBroadcaster`) | `473 ms` | **`432 ms`** |
| HTTP `/api/v1/ping` RTT | `41 ms` | **`17 ms`** |
| HTTP `206` 2 MB Range transfer + SHA-256 verification | `50 ms` | **`13 ms`** |
| LAN speedtest (8 MB loopback) | `1636.8 Mbps` | **`3947.6 Mbps`** |
| Failover switch (Phone A stopped → Phone B ready) | `22 ms` | **`8 ms`** |

*(Loopback differences reflect both `128 KB`/`512 KB`/`tcpNoDelay` socket tuning and runner variance; not real Wi-Fi numbers.)*

### 3.3 `v2.0.2` CI Artifact Checksums (`Android CI` & `Tizen CI`)
```text
01102d8e8cf00d89f53284e8b5b926f37eaad7cfa7a961cf1063b789e718d393  app-debug.apk
de6d333728700b3fc7d1ec32a0c2a421d82a9da6c7e374d1d8e4eb9ba06d63fb  app-release.apk
544bfa63ef82b7ce59994d8881f2b08c3ce3e6f589458d87280e18b4bf90f124  NuvioTVSmart-NuvioRelay-unsigned.wgt
```
*(Local VM WGT SHA-256: `1155e14f6fe19e42ac244209d1b44245b57f80b0af0341f84cf3f57f240bc995`, `18,199,943` B; final published release checksums are generated in `dist/release-assets/SHA256SUMS.txt` by `.github/workflows/release.yml`.)*

---

## 4. Known Limitations

1. **Unsigned WGT Output:** `NuvioTVSmart-NuvioRelay-unsigned.wgt` must be signed with a Samsung Author/Distributor certificate tied to the TV's DUID before installation (`docs/KURULUM_REHBERI.md`).
2. **Android Release Signing:** Repository keystore secrets are not configured; `app-release.apk` uses debug signing fallback.
3. **No On-Device Video Transcoding:** Only compatible track selection (and surfacing Tizen's own audio conversion capability when available) is performed.
4. **Local VM Maven Central Rate Limit:** In the devbox VM, `repo.maven.apache.org` returned HTTP `429` and `maven-central.storage-download.googleapis.com` returned HTTP `403`, so full Android build/test/lint/APK/16 KB ELF/real-gateway E2E ran cleanly via official GitHub Actions `Android CI` without adding third-party Maven mirrors.
5. **Local Full Tizen Suite Timer:** Locally, `npm run lint`, `npm run build`, `66/66` relay/AVPlay/plugin-http tests, and `npm run package:tizen` succeeded, while the combined full suite run hit a 10-min shell timeout after test `2424` with 0 failures; `Tizen CI` ran the full suite cleanly (**2472/2472** in `94.31s`).
6. **Physical Hardware Pending:** See Section 1 above for real-device checks.
