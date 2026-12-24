# Nuvio Relay — REST API v1 (`apiRevision: 2`) & Stream Proxy Specification

Last updated: 2026-12-24

Base URL (LAN only): `http://<phone-lan-ip>:8765`

> **Internal Backend Isolation:** The embedded `TorrServer MatriX.152` process binds strictly to `http://127.0.0.1:8090` (loopback only) and is **not** part of the external LAN API. All Tizen TV requests flow through the Kotlin proxy on port `8765`.
>
> **Backward Compatibility:** `protocolVersion` stays `1`; v2.0.0 capabilities are advertised additively via `apiRevision: 2` and `capabilities`.

---

## 1. Security Rules & Common Headers

### Network Filtering
- **RFC1918 LAN-Only Enforcement:** The proxy accepts connections only from private IPv4 ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) and loopback (`127.0.0.0/8`). Requests from public/non-RFC1918 addresses are rejected.
- **Metered Network Guard:** Cellular/metered default network transitions trigger `registerDefaultNetworkCallback` protection (4s debounce) independently of torrent stats polling.

### Authentication Modes
| Route Group | Auth Mechanism | Notes |
| --- | --- | --- |
| `GET /api/v1/ping`, `POST /api/v1/pair/request`, `GET /api/v1/pair/status` | **Unauthenticated (LAN-only)** | Minimal footprint (`pairedDeviceFingerprints` removed in v2.0.0). Pairing rate-limited at `5 req/min/IP` and `10` max active pending requests (`429`). |
| All other `/api/v1/*` endpoints | `X-Nuvio-Token: <token>` or `Authorization: Bearer <token>` | 256-bit random token (only SHA-256 hash persisted at rest on phone). |
| `GET` / `HEAD /stream/{streamToken}/...` | Ephemeral capability `streamToken` in path | Short-lived, bound to `{infoHash, fileIdx, tvId, sessionId}`. Designed for Samsung AVPlay compatibility. |

### Common Headers
- `Content-Type: application/json; charset=utf-8` (JSON endpoints)
- `X-Nuvio-Token: <deviceToken>` or `Authorization: Bearer <deviceToken>` (authenticated `/api/v1/*` endpoints)
- `Range: bytes=<start>-<end>` (optional on `/stream/...`)
- `Retry-After: 1` (returned on `503` thread-pool/queue backpressure)

### Standard Error Response
```json
{
  "error": "Invalid or missing X-Nuvio-Token"
}
```

### HTTP Status Codes
| Code | Meaning |
| --- | --- |
| `200 OK` | Request succeeded |
| `202 Accepted` | Pairing request created and awaiting phone user approval |
| `206 Partial Content` | Byte-range media stream slice served |
| `400 Bad Request` | Malformed JSON, invalid `infoHash`, or invalid parameter |
| `401 Unauthorized` | Missing, invalid, or revoked device token |
| `403 Forbidden` | Non-LAN client IP or invalid/expired `streamToken` |
| `404 Not Found` | Unknown route, torrent, file index, or `requestId` |
| `413 Payload Too Large` | Request body exceeds maximum allowed size |
| `416 Range Not Satisfiable` | Invalid HTTP `Range` header bounds on `/stream/...` |
| `429 Too Many Requests` | Pairing rate limit exceeded (`5/min/IP` or `10` active pending) |
| `502 Bad Gateway` | Upstream loopback TorrServer error or unexpected response |
| `503 Service Unavailable` | Engine unavailable/starting, blocked by mobile data guard, or bounded executor saturated (`Retry-After: 1`) |

---

## 2. Redaction Guarantees

All logs and `/api/v1/diagnostics` exports (TXT/JSON) apply automatic redaction (explicit secret strings require length >= 4 chars so short dummy strings never corrupt prose):
- `X-Nuvio-Token` / `Authorization` header values → `[REDACTED]`
- `token`, `streamToken`, `issuedToken`, `pin`, `passkey`, `apikey` JSON fields → `[REDACTED]`
- `/stream/{streamToken}/...` path segment → `/stream/[REDACTED]/...`
- Query secrets (`passkey=`, `key=`, `token=`, `auth=`, `pin=`, `apikey=`) → `[REDACTED]`
- Tracker announce passkeys (`/announce/<hex16+>`) → `/announce/[REDACTED]`
- Magnet tracker URLs (`tr=`) → `tr=[REDACTED]`

---

## 3. Endpoints

### 3.1 Discovery & Health

#### `GET /api/v1/ping`
Minimal unauthenticated liveness, health, and capability probe (`pairedDeviceFingerprints` intentionally omitted).
- **Auth:** None (LAN-only)
- **Response `200 OK`:**
```json
{
  "deviceId": "stable-random-device-uuid",
  "deviceName": "Infinix GT 20 Pro",
  "protocolVersion": 1,
  "apiRevision": 2,
  "relayVersion": "2.0.0",
  "engineReady": true,
  "activeStreams": 0,
  "thermalStatus": "OK",
  "batteryPct": 82,
  "charging": false,
  "capabilities": [
    "udp_discovery_v2",
    "session_drop",
    "preload_cancel",
    "cache_runway",
    "stall_prediction",
    "auto_profile",
    "ebml_v2"
  ]
}
```

### 3.2 v2.0.0 Request/Response Additions & Loopback Discovery Bridge
- **`POST /api/v1/torrents/prepare`:** Accepts optional `hintFilename` (improves multi-file episode selection) and `sessionId` (scopes stream tokens per TV playback session). Returns enriched `audioProbe` (`durationSeconds`, `hasFrontCues`, `hdrFormat`, `subtitleTracks`, `recommendedAudioTrackIndex` skipping commentary) and `estimatedBitrateMbps`.
- **`GET /api/v1/torrents/stat`:** Returns unused `MatriX.152` metrics (`pendingPeers`, `halfOpenPeers`, `loadedSize`, `chunksReadUseful`, `chunksReadWasted`, `piecesDirtiedGood`, `piecesDirtiedBad`) plus `contiguousAheadBytes`, `contiguousAheadPieces`, `frontierPieceCompletePct`, `runwaySec`, `predictedStallSec`, `headOfLineBlocked`, `wastedChunkRatio`, `estimatedBitrateMbps`, `upstreamWaitAvgMs`, `downstreamWaitAvgMs`, `ttfbMs`, `seekCount`, `abortedStreamCount`, and local `diagnosis` (`code`, `confidence`, `detail`).
- **`POST /api/v1/torrents/drop`:** Accepts optional `sessionId`. Drops the torrent from TorrServer only when zero active sessions remain for that `infoHash`; returns `{ "engineDropped": bool, "remainingSessions": int }`.
- **`GET /api/v1/status`:** Includes `contiguousAheadBytes`, `runwaySec`, `predictedStallSec`, `rootCause`, `rootCauseConfidence`, `thermalHeadroom`, `batteryPct`, `charging`, and `batteryOptimizationExempt`.
- **Tizen `plugin-http.cjs` loopback bridge (strict ES5 / Node 4.4.3):**
  - `GET http://127.0.0.1:<port>/relay-network-info` → returns non-internal private IPv4 `{ interfaces, primary }` with `netmask`/`cidr`.
  - `POST http://127.0.0.1:<port>/relay-discover` (`{ port?: 8766, timeoutMs?: 300..2000, targets?: string[] }`) → emits `NUVIO_DISCOVER_V2` over one ephemeral UDP socket and returns discovered `{ devices }`.

---

### 3.2 Pairing

#### `POST /api/v1/pair/request`
Initiates 6-digit PIN or one-tap pairing approval on the Android phone.
- **Auth:** None (LAN-only, rate-limited)
- **Request Body:**
```json
{
  "clientId": "tizen-tv-uuid",
  "clientName": "Samsung TV (Living Room)",
  "platform": "tizen"
}
```
- **Response `202 Accepted`:**
```json
{
  "pairId": "pair-session-uuid",
  "pin": "482913",
  "status": "pending",
  "expiresInSec": 120
}
```

#### `GET /api/v1/pair/status`
Polls the pairing session status.
- **Auth:** None (LAN-only, requires matching `pairId`)
- **Query Params:** `pairId=<pair-session-uuid>`
- **Response `200 OK` (pending):**
```json
{
  "pairId": "pair-session-uuid",
  "status": "pending",
  "expiresInSec": 94
}
```
- **Response `200 OK` (approved — token returned once):**
```json
{
  "pairId": "pair-session-uuid",
  "status": "approved",
  "deviceToken": "<256-bit-hex-or-base64url-token>",
  "deviceId": "stable-random-device-uuid",
  "deviceName": "Infinix GT 20 Pro"
}
```
- **Other terminal statuses:** `"denied"`, `"expired"`.

---

### 3.3 Relay Status

#### `GET /api/v1/status`
Returns relay service state, cache profile, network guard status, and active stream summary.
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Response `200 OK`:**
```json
{
  "running": true,
  "torrServerVersion": "MatriX.152",
  "cacheProfile": "BALANCED",
  "cacheSizeBytes": 201326592,
  "preloadEnabled": true,
  "readAheadRatio": 0.95,
  "diskCacheEnabled": false,
  "activeTorrents": 1,
  "activeStreams": 1,
  "networkType": "WIFI",
  "meteredWarning": false,
  "batteryPct": 84,
  "charging": true,
  "uptimeSec": 1420
}
```

---

### 3.4 Torrent Lifecycle

#### `POST /api/v1/torrents/prepare`
Adds or locates a torrent on the loopback TorrServer instance, optionally triggers preload, and issues a short-lived capability `streamToken` bound to `{infoHash, fileIdx}`.
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Request Body:**
```json
{
  "infoHash": "0123456789abcdef0123456789abcdef01234567",
  "magnet": "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=...",
  "fileIdx": 0,
  "filename": "video.mkv",
  "preload": true
}
```
*(At least one of `infoHash` or `magnet` is required.)*
- **Response `200 OK`:**
```json
{
  "infoHash": "0123456789abcdef0123456789abcdef01234567",
  "fileIdx": 0,
  "filename": "video.mkv",
  "fileSizeBytes": 24812345678,
  "mimeType": "video/x-matroska",
  "streamToken": "<ephemeral-capability-token>",
  "streamPath": "/stream/<ephemeral-capability-token>/0123456789abcdef0123456789abcdef01234567/0/video.mkv",
  "expiresInSec": 14400
}
```

#### `GET /api/v1/torrents/stat`
Returns live swarm and cache telemetry for a prepared torrent (Dimension 1 in `docs/RESEARCH.md`).
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Query Params:** `infoHash=<40-hex-infohash>`
- **Response `200 OK`:**
```json
{
  "infoHash": "0123456789abcdef0123456789abcdef01234567",
  "stat": "Working",
  "seeders": 3,
  "activePeers": 14,
  "totalPeers": 22,
  "downloadSpeedBps": 8240000,
  "uploadSpeedBps": 410000,
  "preloadedBytes": 33554432,
  "preloadTargetBytes": 33554432,
  "preloadReady": true,
  "cacheUsedBytes": 164000000,
  "cacheCapacityBytes": 201326592
}
```

#### `POST /api/v1/torrents/drop`
Drops an active torrent from TorrServer memory/cache and revokes any associated `streamToken`.
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Request Body:**
```json
{
  "infoHash": "0123456789abcdef0123456789abcdef01234567"
}
```
- **Response `200 OK`:**
```json
{
  "dropped": true,
  "infoHash": "0123456789abcdef0123456789abcdef01234567"
}
```

---

### 3.5 Media Probe

#### `POST /api/v1/media/probe`
Reads the Matroska/EBML header via loopback TorrServer to inspect audio/video/subtitle codecs before or during playback (Dimension 3 in `docs/RESEARCH.md`). Helps the Tizen client prefer AVPlay-compatible audio tracks (e.g., AC-3 / E-AC-3 / AAC) over potentially unsupported tracks (e.g., TrueHD / DTS).
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Request Body:**
```json
{
  "infoHash": "0123456789abcdef0123456789abcdef01234567",
  "fileIdx": 0
}
```
- **Response `200 OK`:**
```json
{
  "container": "matroska",
  "videoTracks": [
    { "index": 0, "codecId": "V_MPEGH/ISO/HEVC", "width": 3840, "height": 2160 }
  ],
  "audioTracks": [
    { "index": 0, "codecId": "A_TRUEHD", "language": "eng", "channels": 8, "tizenCompatibleHint": "warn" },
    { "index": 1, "codecId": "A_EAC3", "language": "eng", "channels": 6, "tizenCompatibleHint": "ok" }
  ],
  "subtitleTracks": [
    { "index": 0, "codecId": "S_TEXT/UTF8", "language": "tur" }
  ],
  "recommendedAudioTrackIndex": 1
}
```

---

### 3.6 LAN Speedtest

#### `GET /api/v1/speedtest/ping`
Low-overhead RTT/jitter measurement endpoint (Dimension 2 in `docs/RESEARCH.md`).
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Response `200 OK`:**
```json
{
  "pong": true,
  "serverTimestampMs": 1766515800123
}
```

#### `GET /api/v1/speedtest`
Streams deterministic pseudo-random or zero-filled payload bytes from phone RAM to TV over LAN to measure sustained HTTP throughput independently of torrent swarm speed.
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Query Params:** `bytes=<size>` (optional, clamped to safe maximum e.g. 64–128 MB)
- **Response `200 OK`:**
  - `Content-Type: application/octet-stream`
  - `Cache-Control: no-store`
  - `Content-Length: <bytes>`
  - Raw throughput test payload stream.

---

### 3.7 Diagnostics

#### `GET /api/v1/diagnostics`
Exports a **redacted** diagnostic snapshot covering recent proxy Range/TTFB metrics, swarm summary, cache status, errors, and device state.
- **Auth:** `Authorization: Bearer <deviceToken>`
- **Query Params:** `format=json` (default) or `format=txt`
- **Response `200 OK`:**
  - `format=json`: structured JSON report with redacted tokens/PINs/magnet secrets.
  - `format=txt`: human-readable redacted plain-text report suitable for sharing.

---

### 3.8 Media Streaming Proxy

#### `GET / HEAD /stream/{streamToken}/{infoHash}/{fileIdx}/{filename}`
Proxies HTTP streaming requests directly to loopback TorrServer (`127.0.0.1:8090`) while enforcing RFC1918 source filtering and ephemeral `streamToken` validation.

- **Auth:** Path capability token (`streamToken` must be valid, unexpired, and bound to `{infoHash, fileIdx}`)
- **Supported Methods:** `GET`, `HEAD`
- **Supported Headers:** `Range: bytes=<start>-<end>`
- **Response Headers:**
  - `Accept-Ranges: bytes`
  - `Content-Type: <detected MIME type>`
  - `Content-Length: <slice length>`
  - `Content-Range: bytes <start>-<end>/<total>` (on `206 Partial Content`)
  - `Cache-Control: no-store`
- **Responses:**
  - `200 OK` (full stream or `HEAD` metadata)
  - `206 Partial Content` (Range request satisfied)
  - `401 Unauthorized` / `403 Forbidden` (invalid/expired/mismatched `streamToken` or non-LAN IP)
  - `416 Range Not Satisfiable` (out-of-bounds byte range)
  - `502 Bad Gateway` / `503 Service Unavailable` (loopback engine unavailable)
