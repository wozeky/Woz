# Nuvio Relay — Architecture

Last updated: 2026-12-23

This document describes the end-to-end architecture, discovery/pairing/failover flows, security boundaries, Android 16 constraints, and Tizen module layout for **Nuvio Relay**.

---

## 1. System Topology

```mermaid
flowchart LR
    subgraph Swarm["Internet / BitTorrent Swarm"]
        Peers["Peers / Seeds / DHT / Trackers"]
    end

    subgraph Phone["Android 16 Phone (e.g., Infinix GT 20 Pro)"]
        UI["Jetpack Compose UI (Material 3)<br/>Quick Settings Tile & Notification"]
        FGS["RelayForegroundService<br/>(specialUse + WakeLock + WiFiLock)"]
        Proxy["Kotlin Auth & Range Proxy<br/>(0.0.0.0:8765 — RFC1918 filter)"]
        Disc["Discovery Advertiser<br/>(NSD / UDP Beacon)"]
        Diag["Diagnostics & Redacted Logger<br/>(EBML Probe, Speedtest, TXT/JSON)"]
        TS["Embedded TorrServer MatriX.152<br/>(127.0.0.1:8090 loopback-only)"]

        UI --> FGS
        FGS --> Proxy
        FGS --> Disc
        FGS --> Diag
        FGS --> TS
        Proxy -->|"Loopback HTTP"| TS
        Diag --> TS
    end

    subgraph TV["Samsung Tizen TV (NuvioTVSmart v1.8.1)"]
        RelayMod["tizen/js/core/relay/<br/>(Discovery, Pairing, Failover, Probe, Telemetry)"]
        AVPlay["Samsung AVPlay / HTML5 Player"]
        RelayMod --> AVPlay
    end

    Peers <-->|"TCP / uTP / DHT"| TS
    TV <-->|"LAN Wi-Fi (TP-Link EX520v)<br/>REST /api/v1/* (Bearer Token)"| Proxy
    AVPlay <--|"HTTP 206 Partial Content / HEAD<br/>/stream/{streamToken}/..."| Proxy
    Disc -.->|"NSD / UDP Beacon"| RelayMod
```

---

## 2. Core Workflows

### 2.1 Startup & Family Mode Discovery

Multiple Android phones in the same household (**Family Mode**) can run Nuvio Relay. The TV client discovers an available relay in deterministic priority order to avoid manual IP entry:

```mermaid
sequenceDiagram
    participant TV as Tizen Client (js/core/relay)
    participant Store as TV Local Storage
    participant P1 as Phone A (Primary)
    participant P2 as Phone B (Family Backup)

    TV->>Store: Load paired relays (lastIp, deviceId, token)
    TV->>P1: GET /api/v1/ping (lastIp:8765, short timeout)
    alt Primary reachable on lastIp
        P1-->>TV: 200 OK (deviceId, relayVersion, paired:true)
    else lastIp unreachable (DHCP changed or phone offline)
        par Subnet /24 Scan
            TV->>P1: GET /api/v1/ping across LAN /24
            TV->>P2: GET /api/v1/ping across LAN /24
        and Passive Beacon Discovery
            P1-->>TV: NSD / UDP Beacon
            P2-->>TV: NSD / UDP Beacon
        end
        P2-->>TV: 200 OK (deviceId, relayVersion)
        TV->>Store: Update lastIp for Phone B
    end
```

### 2.2 6-Digit PIN Pairing & Ephemeral Stream Playback

```mermaid
sequenceDiagram
    participant TV as Tizen Client
    participant Proxy as Android Relay Proxy (:8765)
    participant User as Phone User (UI / Notification)
    participant TS as TorrServer (127.0.0.1:8090)
    participant AVPlay as Tizen AVPlay

    TV->>Proxy: POST /api/v1/pair/request {clientName, clientId}
    Proxy-->>TV: 202 Accepted {pairId, pin, expiresInSec}
    Proxy->>User: Display 6-digit PIN / One-tap Approve
    User->>Proxy: Approve pairing request
    TV->>Proxy: GET /api/v1/pair/status?pairId=...
    Proxy-->>TV: 200 OK {status:"approved", deviceToken:"<256-bit>"}

    Note over TV,Proxy: Subsequent API calls use Authorization: Bearer <deviceToken>

    TV->>Proxy: POST /api/v1/torrents/prepare {infoHash, magnet, fileIdx, preload}
    Proxy->>TS: Add/preload torrent on 127.0.0.1:8090
    TS-->>Proxy: Torrent metadata & file index
    Proxy-->>TV: 200 OK {streamToken, streamPath, fileSize, ...}

    TV->>Proxy: POST /api/v1/media/probe {infoHash, fileIdx}
    Proxy->>TS: Read Matroska EBML header bytes
    Proxy-->>TV: 200 OK {container, videoTracks, audioTracks, subtitleTracks}

    TV->>AVPlay: Open http://<phoneIp>:8765/stream/{streamToken}/{infoHash}/{fileIdx}/{filename}
    AVPlay->>Proxy: GET /stream/{streamToken}/... (Range: bytes=0-...)
    Proxy->>Proxy: Validate RFC1918 + ephemeral streamToken
    Proxy->>TS: Stream bytes (loopback)
    TS-->>Proxy: 206 Partial Content
    Proxy-->>AVPlay: 206 Partial Content (Accept-Ranges: bytes)
```

> **Why capability tokens on `/stream/...`?** Samsung AVPlay does not reliably attach custom `Authorization: Bearer` headers to every internal HTTP Range/seek sub-request. Binding an ephemeral, random `streamToken` to a specific `{infoHash, fileIdx}` in the URL path preserves compatibility with AVPlay while preventing unauthorized LAN devices from guessing or reusing URLs after expiration or `drop`.

### 2.3 Active Playback Failover (P2 Design)

If the active relay disconnects mid-playback (e.g., phone leaves Wi-Fi, battery dies, or OS kills the process):

```mermaid
sequenceDiagram
    participant AVPlay as Tizen AVPlay
    participant TV as Tizen Client (Failover Controller)
    participant P1 as Phone A (Disconnected)
    participant P2 as Phone B (Backup Paired Relay)

    AVPlay--xP1: Stream timeout / socket error at position T
    TV->>P1: GET /api/v1/ping (retry check)
    P1--xTV: Unreachable
    TV->>P2: GET /api/v1/ping (with paired Bearer token)
    P2-->>TV: 200 OK (ready)
    TV->>P2: POST /api/v1/torrents/prepare {infoHash, fileIdx, preload:true}
    P2-->>TV: 200 OK {streamToken, streamPath}
    TV->>AVPlay: Re-open new stream URL and seek to position T
```

---

## 3. Security Model

| Layer | Control | Rationale |
| --- | --- | --- |
| **Loopback Engine Isolation** | `TorrServer MatriX.152` started strictly with `--ip 127.0.0.1` (port `8090`). | Prevents unauthenticated direct LAN/WAN access to TorrServer's raw API and web UI. |
| **RFC1918 LAN-Only Filter** | Kotlin proxy (`:8765`) validates peer IP against private IPv4 ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) and loopback (`127.0.0.0/8`). Non-LAN clients receive `403 Forbidden`. | Stops accidental exposure over public IP, mobile data hotspots, or misconfigured port forwards. |
| **Mobile Data Protection** | Relay blocks/warns on metered cellular interfaces unless explicitly permitted by the user. | Prevents unexpected mobile data charges during torrent P2P traffic. |
| **Device Authentication** | 6-digit PIN / one-tap user approval issues a cryptographically random 256-bit `deviceToken` sent via `Authorization: Bearer <token>`. | Protects control, prepare, drop, and diagnostics APIs from other devices on the same Wi-Fi. |
| **Ephemeral Stream Capability Tokens** | `/stream/{streamToken}/{infoHash}/{fileIdx}/{filename}` requires a short-lived, scope-bound token generated by `/api/v1/torrents/prepare`. Invalid/expired tokens return `401`/`403`. | Compatible with Tizen AVPlay Range requests without exposing the long-lived `deviceToken` in media URLs. |
| **Secret & PII Redaction** | Diagnostic exports (`.txt` / `.json`) and logs automatically redact `deviceToken`, `streamToken`, `Authorization` headers, `pin`, full magnet query parameters/tracker keys, and sensitive infohashes where configured. | Allows safe sharing of logs for troubleshooting without leaking credentials. |

---

## 4. Android 16 Platform Details

- **Target / ABI:** Android 16 (API 36), `arm64-v8a` focus.
- **16 KB Page-Size ELF Compatibility:**
  - Google/Android 16 mandates 16 KB page alignment for 64-bit native libraries.
  - `android/scripts/fetch-torrserver.sh` downloads `TorrServer-android-arm64` (`MatriX.152`), verifies SHA-256 (`168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522`), installs it as `jniLibs/arm64-v8a/libtorrserver.so`, and calls `android/scripts/verify-16kb-elf.py`.
  - Both CI (`android-ci.yml`, `release.yml`) and `scripts/build-all.sh` re-run `verify-16kb-elf.py` directly on **built `.apk` archives** to verify all `lib/arm64-v8a/*.so` entries.
- **Foreground Service (`specialUse`):**
  - Runs as a persistent foreground service with `foregroundServiceType="specialUse"` (and corresponding Android 14+/16 property declaration) plus persistent notification controls (Pause/Stop/Status) and a Quick Settings Tile.
  - Acquires `PowerManager.PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock` (`WIFI_MODE_FULL_HIGH_PERF` / `LOW_LATENCY` per OS API) while active, with optional idle shutdown timer to conserve battery.
- **Cache Profiles:**
  - **ECO:** 96 MB RAM cache
  - **BALANCED:** 192 MB RAM cache
  - **4K REMUX:** 384 MB RAM cache
  - **Custom:** User-defined RAM cache, read-ahead, and preload parameters (plus optional disk cache + cleanup action).

---

## 5. Tizen Modular Structure (`tizen/js/core/relay/`)

To minimize merge conflicts against upstream `NuvioMedia/NuvioTVSmart` (`1.8.1`, commit `b7055e80328d8dab83e146dd1f697e84b248d6e5`), all relay logic is isolated under `tizen/js/core/relay/` with thin integration hooks into existing player/settings modules:

- **Discovery & Family Mode:** Manages `lastIp`, parallel `/24` HTTP ping sweep, NSD/UDP beacon handling (where platform APIs allow), and paired-phone registry.
- **Pairing Client:** Drives `/api/v1/pair/request` and polling of `/api/v1/pair/status`, persisting 256-bit device tokens safely.
- **Stream Coordinator:** Calls `/api/v1/torrents/prepare`, `/api/v1/torrents/stat`, `/api/v1/torrents/drop`, and builds `/stream/{streamToken}/...` URLs for Samsung AVPlay.
- **Media Probe & Track Selector:** Consumes `/api/v1/media/probe` to prefer Tizen AVPlay-compatible audio tracks (e.g., AC-3 / E-AC-3 / AAC) over unsupported lossless tracks (e.g., TrueHD / DTS) when available.
- **Diagnostics & Alerts:** Runs `/api/v1/speedtest/ping` and `/api/v1/speedtest`, correlates metrics across the 4 independent diagnostic dimensions (Torrent / LAN / Codec / AVPlay), and exposes user-friendly warnings.
- **Failover Controller:** Monitors playback disconnects and attempts recovery against backup paired phones in Family Mode.

> Note: Exact filenames inside `tizen/js/core/relay/` are maintained alongside the Tizen implementation; upstream files outside `relay/` receive only minimal wiring changes.
