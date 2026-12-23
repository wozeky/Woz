# Nuvio Relay — Engine Research & Diagnostic Framework

Last updated: 2026-12-23

This document evaluates candidate torrent streaming architectures for **Nuvio Relay** (Android 16 ARM64 phone → Samsung One UI Tizen 10 TV over LAN) and establishes a **root-cause-neutral diagnostic framework** for investigating high-bitrate 4K REMUX playback issues.

---

## 1. Engine & Ecosystem Comparison

> **Important distinction:** `StremioK` is a **Tizen client application**, not a torrent engine. It is included below because it frequently appears in Samsung Tizen discussions alongside streaming backends.

| Criterion | **TorrServer (`MatriX.152`)** *(Selected)* | **libtorrent (C++ / JNI / NDK)** | **rqbit (`librqbit`, Rust)** | **EngineFS (Node.js / Tizen service)** | **StremioK (Client, not engine)** |
| --- | --- | --- | --- | --- | --- |
| **Role** | Standalone Go torrent-to-HTTP streaming server | Core C++ BitTorrent library (requires custom HTTP/streaming wrapper) | Rust BitTorrent client/library with built-in HTTP API | Node.js torrent-to-HTTP bridge shipped in upstream `NuvioTVSmart` | Tizen 3.0+ Stremio-addon client app (ES5 / AVPlay) |
| **API Compatibility** | Built-in REST + HTTP Range streaming (`/stream/...`, `/torrents`, `/cache`) widely used in Stremio/Kodi/Tizen ecosystems | No HTTP API out of the box; must build streaming server, piece-deadline scheduler, and REST layer | Built-in HTTP API (`127.0.0.1:3030`) & sequential streaming; different API contract from TorrServer/EngineFS | Upstream `NuvioTVSmart` local service API (bound to TV loopback) | Delegates torrent infoHashes to an external Stremio server or TorrServer; embeds **no** torrent engine |
| **Android 16 / 16 KB Page-Size Buildability** | **Verified:** Official `TorrServer-android-arm64` binary (`MatriX.152`, SHA-256 `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522`) verified with **16 KB ELF alignment on all 3 `PT_LOAD` segments** | Requires cross-compiling Boost + OpenSSL + libtorrent with NDK and `-Wl,-z,max-page-size=16384`; high CI/maintenance burden (some wrappers like `libtorrent_flutter` have added 16 KB support, but native JNI integration remains complex) | Requires Rust Android NDK toolchain (`cargo-ndk`) + explicit 16 KB linker flags + JNI/service lifecycle wrapper | Runs in constrained Tizen TV Node runtime (older Node versions on some Tizen models); not designed as an Android 16 ARM64 native relay binary | Web app packaged for Tizen (`.wgt`); not applicable as an Android backend |
| **Memory & Streaming Buffer Model** | RAM ring/piece cache (configurable size, read-ahead & preload) with optional disk cache; streams directly via HTTP `206 Partial Content` | Highly customizable (`set_piece_deadline`, disk/mmap/posix I/O), but requires careful tuning against eviction loops and head-of-line blocking | Sequential-download streaming with smart reader blocking and disk storage (optional fastresume); less mature tunable RAM-only ring buffer for TV remux relaying | Runs on TV hardware with tight RAM/storage limits; less suitable for buffering 64 GB 4K REMUX streams | No internal torrent cache (uses external server) |
| **DHT / Tracker / Peer Tuning** | Mature built-in DHT, PEX, uTP/TCP, tracker scraping, connection limits, and read-ahead controls configurable at runtime | Best-in-class low-level protocol tuning (uTP mixed mode, deadlines, timeouts, queue sizes), but higher engineering complexity | Active DHT, LSD, mDNS, uPNP, rate limiting; peer-churn/streaming heuristics continue to evolve | Limited by TV CPU, memory, and sandboxed local Node service constraints | N/A |
| **License** | **GPL-3.0** | BSD-3-Clause (wrapper licenses vary) | Apache-2.0 | GPL-3.0 (within `NuvioTVSmart`) | MIT |
| **Security Integration** | Easy to isolate strictly on `127.0.0.1:8090` behind Kotlin LAN-only auth proxy (`:8765`) | In-process JNI exposes full app process to native memory/crash risks | Can bind to loopback behind proxy, but adds Rust build pipeline | Upstream loopback-only on TV (`enginefs-service.js`) | N/A |

### Why TorrServer `MatriX.152` Was Selected

1. **Zero native C++/Rust build fragility in CI:** Fetching a pinned, checksum-verified ARM64 release asset (`TorrServer-android-arm64`) avoids maintaining heavy NDK + Boost/OpenSSL/Cargo cross-compilation toolchains while keeping the app reproducible.
2. **Verified Android 16 (16 KB page-size) readiness:** All 3 `PT_LOAD` ELF64 segments of `TorrServer MatriX.152` pass `android/scripts/verify-16kb-elf.py` (>= 16,384-byte alignment and congruent `vaddr`/`offset` mod 16 KB).
3. **Process isolation & clean proxy boundary:** Running TorrServer as a supervised child process bound exclusively to `127.0.0.1:8090` isolates crashes and lets the Kotlin proxy enforce RFC1918 filtering, device authentication, ephemeral stream capability tokens, rate/idle management, and log redaction.
4. **Proven RAM-first streaming model:** Configurable cache sizes (e.g., ECO 96 MB, BALANCED 192 MB, 4K REMUX 384 MB, Custom), preload, and read-ahead match phone-to-TV streaming without wearing out phone flash storage by default.
5. **License alignment:** `TorrServer` (`GPL-3.0`) matches `NuvioTVSmart 1.8.1` (`GPL-3.0`) and this repository (`GPL-3.0`), with upstream source publicly available.

### Trade-offs & Future Considerations

- **No built-in audio transcoding:** TorrServer serves original container bytes as-is; if a TV cannot decode a specific audio track (e.g., TrueHD or DTS), Nuvio Relay relies on selecting a compatible track discovered via Matroska EBML probing rather than transcoding.
- **Process supervision:** Being an external Go binary, it requires careful lifecycle management under Android 16 / OEM battery killers (XOS).
- **Future reassessment:** If `librqbit` or a prebuilt 16 KB-aligned `libtorrent` binding matures with lower memory overhead and equal streaming stability, swapping behind the Kotlin proxy boundary remains feasible without altering the Tizen client API contract.

---

## 2. Root-Cause-Neutral Diagnostic Framework

### Observed Scenario (User Report)
- **Swarm observation:** 0 seeds, 14–22 peers, ~20 Mbps observed download throughput.
- **Playback observation:** ~64 GB 4K REMUX exhibited stuttering and/or missing audio, whereas ~20–30 GB 4K files played more reliably.

> **Engineering stance:** These observations **do not uniquely identify a single root cause**. A 64 GB 4K REMUX simultaneously stresses swarm bandwidth, local Wi-Fi airtime, container/audio codec compatibility, and TV player buffering. Nuvio Relay separates telemetry into **four independent measurement dimensions** so users and engineers can isolate the actual bottleneck empirically.

### Four Independent Hypotheses & Measurement Dimensions

| # | Dimension / Hypothesis | What Could Cause Stutter or No Audio | How Nuvio Relay Measures It | Discriminating Signal |
| --- | --- | --- | --- | --- |
| **1** | **Torrent Swarm** *(Upstream availability & peer behavior)* | 0 seeds with partial peer swarm (14–22 leechers) may lack rare pieces or exhibit bursty upload choking; ~20 Mbps average is well below the sustained 45–90+ Mbps peaks common in 64 GB 4K REMUX bitrates. | `GET /api/v1/torrents/stat` (`downloadSpeedBps`, `activePeers`, `seeders`, `connectedPeers`, `bufferBytes`, `cacheFillRatio`, `preloadReady`) | High `bufferBytes` stalls, low `downloadSpeedBps` relative to estimated file bitrate, `seeders == 0`, frequent read-ahead starvation while LAN speedtest stays high. |
| **2** | **LAN Wi-Fi Throughput** *(Phone ↔ Router ↔ TV path)* | Shared Wi-Fi airtime, 2.4 GHz vs 5 GHz band, RSSI attenuation, router QoS/multicast quirks (e.g., TP-Link EX520v), or phone power-save throttling can reduce effective TCP throughput between phone and TV below REMUX burst rates. | `GET /api/v1/speedtest/ping` (RTT/jitter) + `GET /api/v1/speedtest` (sustained phone → TV HTTP throughput in Mbps & 4K readiness grade) | LAN speedtest reports low Mbps or high RTT/jitter even when torrent swarm download is healthy or reading cached RAM bytes. |
| **3** | **Audio / Video Codec Compatibility** *(Container & decoder support)* | 64 GB REMUX files frequently default to lossless tracks (Dolby TrueHD, DTS-HD MA, DTS:X) or high-profile HDR/DV metadata that Samsung Tizen AVPlay may mute, drop, or struggle to demux, whereas 20–30 GB encodes more often include AC-3, E-AC-3, or AAC tracks. | `POST /api/v1/media/probe` (Matroska EBML header parsing to list audio/video/subtitle tracks, codecs, channels, languages, and compatibility hints) | Playback starts with video but **no audio** (or immediate audio error) even with healthy swarm and LAN throughput; switching to an AC-3/E-AC-3/AAC track resolves audio. |
| **4** | **Tizen AVPlay Buffering / Seek Behavior** *(Player pipeline)* | Aggressive seek/range probing by AVPlay, small internal socket/demux buffers, pending-audio sync delays, or container `Cues`/metadata layout may cause rebuffer loops or freezes when streaming HTTP `206 Partial Content` streams over high bitrates. | Client-side telemetry (`tizen/js/core/relay/`) paired with proxy `GET /api/v1/diagnostics` (HTTP Range latency, `206` TTFB, aborted/restarted connections, seek jump frequency) | Repeated Range cancellations, long time-to-first-byte on seeks despite cached bytes in RAM, or stutter recurring at identical timestamps while both swarm and LAN tests pass. |

### Recommended Isolation Sequence
1. Run the **LAN Speedtest** first (rules Dimension 2 in or out independently of the internet/swarm).
2. Inspect **Media Probe** tracks (rules Dimension 3 in or out — especially for "no audio" or TrueHD/DTS vs AC-3/E-AC-3/AAC).
3. Compare **Torrent Stat** download speed & buffer fill against the stream's average/peak bitrate (rules Dimension 1 in or out).
4. Inspect **Diagnostics** HTTP Range/TTFB logs during playback and seeks (isolates Dimension 4).
