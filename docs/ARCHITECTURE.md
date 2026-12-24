# Nuvio Relay — Architecture (v2.0.0)

Last updated: 2026-12-24

This document describes the end-to-end architecture, Discovery 2.0 / pairing / multi-phone failover flows, streaming health engine, security boundaries, Android 16/17 readiness, and Tizen module layout for **Nuvio Relay v2.0.0**.

---

## 1. System Topology

```mermaid
flowchart LR
    subgraph Swarm["Internet / BitTorrent Swarm"]
        Peers["Peers / Seeds / DHT / PEX / Trackers"]
    end

    subgraph Phone["Android 16 Phone (ARM64, 16 KB ELF)"]
        UI["Jetpack Compose UI (Material 3)<br/>AUTO Profile, Runway Chip, Root-Cause Card"]
        FGS["RelayForegroundService<br/>(specialUse + Thermal Listener + Adaptive Polling)"]
        Net["NetworkGuard<br/>(DefaultNetworkCallback + 4s debounce)"]
        Proxy["RelayGatewayServer (:8765 — RFC1918)<br/>Bounded Control (8..32) + Stream (2..8) Pools<br/>503 Retry-After: 1 & Session Isolation"]
        Health["StreamHealthEngine<br/>(Dual-EWMA, MPC, Contiguous Runway, BOLA-AUTO, Diagnose)"]
        Disc["DiscoveryBroadcaster<br/>(UDP v2 Responder + Opt-in NSD)"]
        EBML["AudioCompatAnalyzer<br/>(Duration, Front Cues, HDR10/HLG, Subtitles, Commentary Skip)"]
        PM["TorrServerProcessManager<br/>(Deferred SetSettings + API Freeze Watchdog)"]
        TS["Embedded TorrServer MatriX.152<br/>(127.0.0.1:8090 loopback-only)"]

        UI --> FGS
        FGS --> Net
        FGS --> Proxy
        FGS --> Disc
        FGS --> PM
        Proxy --> Health
        Proxy --> EBML
        Proxy -->|"Loopback HTTP"| TS
        PM --> TS
    end

    subgraph TV["Samsung Tizen TV (NuvioTVSmart v2.0.0)"]
        Plugin["plugin-http.cjs (ES5 / Node 4.4.3)<br/>/relay-network-info & /relay-discover"]
        RelayMod["tizen/js/core/relay/<br/>Discovery 2.0 · SelfHealer · PerformanceStore · Coordinator"]
        AVPlay["Samsung AVPlay / HTML5 Player"]
        Plugin -.->|"Loopback HTTP"| RelayMod
        RelayMod --> AVPlay
    end

    Peers <-->|"TCP / uTP / DHT"| TS
    TV <-->|"LAN Wi-Fi<br/>REST /api/v1/* (apiRevision: 2)"| Proxy
    AVPlay <--|"HTTP 206 Partial Content / HEAD<br/>/stream/{streamToken}/..."| Proxy
    Disc -.->|"UDP v2 (NUVIO_DISCOVER_V2) / Opt-in NSD"| Plugin
```

---

## 2. Core Workflows

### 2.1 Discovery 2.0 & Mutual DHCP IP Swap

1. **Layer 0 (UDP v2 via `plugin-http.cjs`):** TV sends `POST /relay-discover` to its local ES5 Node service (`plugin-http.cjs`), which emits `NUVIO_DISCOVER_V2` over a single ephemeral UDP socket (`300..2000ms` timeout) to directed subnet broadcasts and `255.255.255.255`. Android `DiscoveryBroadcaster` replies unicast with live `engineReady`, `activeStreams`, and `thermalStatus`.
2. **Layer 1 (Known IPs + History + Swap Detection):** Probes `lastIp` and `ipHistory` (max 5) in parallel. If Phone A and Phone B mutually swapped DHCP addresses, matching by `deviceId` updates both records without a subnet scan.
3. **Layer 2 (CIDR-Aware Smart Subnet Scan):** Triggered whenever **no `engineReady` phone** was found in Layer 0/1 (so an unready phone never hides a ready backup). `buildSmartHostList` expands the real CIDR mask (e.g. `/24`, `/23`), skips TV IP and gateway, prioritizes DHCP ranges, caps at `768` targets, and emits incremental `onDeviceFound` callbacks. Fallback prefixes remain supported in `discoverAllLanPhones`.

### 2.2 Smart Multi-Phone Selection, Cascade & Multi-TV Session Isolation

- **Scoring (`scorePhone`):** Combines `engineReady`, priority weight (`Math.max(0, 900 - priority * 150)`), active streams load, thermal status, battery state, ping latency, and local EWMA reliability from [`RelayPerformanceStore`](../tizen/js/core/relay/relayPerformanceStore.js) (capped at 16 devices, no secrets).
- **Prepare-failure cascade:** If the top-ranked phone fails `POST /api/v1/torrents/prepare`, `relayPlaybackCoordinator` tries the next ready paired phone automatically.
- **Disconnect hysteresis:** Mid-stream failover requires **2 consecutive failed health probes** before switching phones, preserving `resumeSeconds`.
- **Warm standby & predictive pre-warm:** Pings standby phones every 45s and supports predictive pre-warming with a 25s auto-drop timer.
- **Multi-TV session isolation:** Each playback registers a `sessionId` inside `StreamTokenRegistry`. `POST /api/v1/torrents/drop` only drops the torrent from TorrServer when **zero** active sessions remain for that `infoHash`.

### 2.3 Bounded Concurrency, Backpressure & Deferred `SetSettings`

- `RelayGatewayServer` separates traffic into:
  - **Control pool:** `8..32` threads, queue `64`.
  - **Stream pool:** `2..8` threads, queue `8`.
  - **Preload pool:** `1..3` threads, queue `8` (`DiscardOldestPolicy`), with active `HttpURLConnection` cancellation via `preloadTorrentWithCancel`.
  - Saturation returns `HTTP 503 Service Unavailable` with `Retry-After: 1`.
  - Socket ownership transfers cleanly to the stream worker (`socketHandedOff`), preventing premature closes or double-close leaks.
- `TorrServerProcessManager` checks `activeStreamsProvider()`; because `TorrServer MatriX.152` `POST /settings` drops all active torrents for ~2s, config updates are deferred until idle (`flushPendingConfigIfIdle()`).
- An API freeze watchdog checks `echo()` every 5th 2s cycle; 3 unresponsive probes trigger a controlled restart (`MAX_RESTARTS = 4`, reset after 10 min healthy uptime).

### 2.4 Local Self-Healing & Diagnostics

- **Android (`StreamHealthEngine`):** Pure JVM module computing dual-EWMA swarm speed, EWMA LAN speed, MPC lower bound, real bitrate demand, `contiguousRunwaySec`, `predictedStallSec`, `headOfLineBlocked`, `wastedChunkRatio`, BOLA-inspired `AUTO` RAM/connection targets, and deterministic root-cause classification (`diagnose`).
- **Tizen (`RelaySelfHealer`):** Classifies playback/network/server errors into bounded recovery actions with an anti-loop circuit breaker (max 2 same-phone reconnects per 90s; 45s failover cooldown). Codec errors never trigger futile reconnect loops.

---

## 3. Android Component Map

| File | Responsibility |
| --- | --- |
| `RelayApp.kt` | Wires `activeStreamsProvider` and `AUTO` `resolvedSettingsProvider` |
| `core/StreamHealthEngine.kt` | Dual-EWMA, MPC, bitrate demand, contiguous runway, `AUTO` recommender, local `diagnose` |
| `core/NetworkGuard.kt` | `registerDefaultNetworkCallback`, CIDR prefix/broadcast, Wi-Fi link speed/frequency |
| `core/LocalNetworkPermissionHelper.kt` | API 37+ `targetSdk >= 37` gating for `ACCESS_LOCAL_NETWORK`, `EPERM` detector, battery exemption check |
| `core/SecurityManager.kt` | No plaintext tokens at rest, `sessionId` scoping, 5/min/IP pair rate limit, secret/passkey/`tr=` redaction |
| `core/DiagnosticsCollector.kt` | Live telemetry + redacted JSON/TXT export including thermal/battery/runway/waits/diagnosis |
| `engine/TorrServerClient.kt` | Unused `MatriX.152` telemetry parsing, contiguous `CacheStat` walk, cancelable preload, episode/hint file picker |
| `engine/TorrServerProcessManager.kt` | Deferred `SetSettings`, API freeze watchdog, bounded restart recovery |
| `server/AudioCompatAnalyzer.kt` | EBML duration, `SeekHead`/`Cues`, `HDR10`/`HLG`, subtitles, commentary-skipping audio recommendation |
| `server/DiscoveryBroadcaster.kt` | Demand-driven `NUVIO_DISCOVER_V2` responder, 2-packet startup/IP burst, opt-in NSD, API 33+ lock hygiene |
| `server/RelayGatewayServer.kt` | Dual bounded thread pools, `503` backpressure, `RangeTelemetryTracker`, session-scoped drop, minimal `/ping` |
| `service/RelayForegroundService.kt` | Decoupled network guard (4s debounce), thermal listener, adaptive polling (`2.5s`/`5s`/`12s`), deep-idle `WifiLock` release |
| `ui/{Dashboard,Profiles,Diagnostics}Screen.kt` | Battery banner, runway/stall chip, `AUTO` card, thermal/mDNS toggles, root-cause & Android 17 status |

## 4. Tizen Component Map (`tizen/`)

| File | Responsibility |
| --- | --- |
| `services/plugin-http.cjs` | Strict ES5 / Node 4.4.3 loopback `/relay-network-info` and `/relay-discover` |
| `js/core/relay/relayProtocol.js` | Body-aware `fetchWithTimeout`, `chunkTimeoutMs`, `hintFilename`/`sessionId`, UDP bridge client, secret redaction |
| `js/core/relay/relayDiscovery.js` | Discovery 2.0 (Layers 0/1/2), mutual swap, `buildSmartHostList`, `scorePhone`, `diagnoseLanDiscovery` |
| `js/core/relay/relaySelfHealer.js` | Error classifier + anti-loop circuit breaker |
| `js/core/relay/relayPerformanceStore.js` | Local EWMA device reliability store (max 16 devices) |
| `js/core/relay/relayPlaybackCoordinator.js` | Prepare cascade, `sessionId` isolation, 2-probe hysteresis, warm standby + predictive pre-warm |
| `js/core/relay/relayAudioCodecPolicy.js` | Commentary/AD skip, real bitrate checks, `CODEC_AUDIO_CONVERSION_AVAILABLE` hint |
| `js/core/relay/relayDiagnostics.js` | Network profile, stream waits, diagnosis, strict redaction |
| `js/core/relay/relaySettingsUi.js` | Incremental scan UI, one-tap connection test (`playback:relayQuickCheck`), diagnostics dialog |
| `js/ui/screens/player/playerVideoEventHandlers.js` | Hooks `RelaySelfHealer` into player error/disconnect recovery |
