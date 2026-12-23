#!/usr/bin/env node
/**
 * Cross-stack End-to-End Integration Test for Nuvio Relay.
 *
 * Tests the real Tizen Relay JS modules (`tizen/js/core/relay/*`) over real TCP HTTP sockets:
 *  - Public discovery beacon (`/api/v1/ping`)
 *  - 6-digit PIN pairing (`/api/v1/pair/request`) + 1-tap approval polling (`/api/v1/pair/status`)
 *  - Auth enforcement (`401` without `X-Nuvio-Token`)
 *  - Ephemeral stream capability token (`/api/v1/torrents/prepare`)
 *  - Open-licensed media fixture HTTP HEAD + Range (`206 Partial Content`) + mid-file seek + SHA-256 verification
 *  - Audio codec probe (TrueHD + E-AC-3) -> Tizen AVPlay compatible auto-selection & separated risk warnings
 *  - Phone <-> TV LAN speed test (RTT + sustained Mbps + 4K REMUX readiness)
 *  - Family Mode mid-playback failover preserving resume timestamp
 *  - Strict secret redaction in diagnostics report
 *  - Stream token invalidation after `/api/v1/torrents/drop`
 *
 * Note: Optionally pass RELAY_TEST_URL=http://127.0.0.1:8765 and RELAY_TEST_PIN=123456
 * to run the live client assertions against an already-running Android RelayGatewayServer.
 */

import assert from "node:assert/strict";
import crypto from "node:crypto";
import http from "node:http";

import {
  dropTorrent,
  getStatus,
  pingPhone,
  pollPairingStatus,
  prepareTorrent,
  probeMediaAudio,
  requestPairing,
  runLanSpeedTest,
  fetchPhoneDiagnostics
} from "../tizen/js/core/relay/relayProtocol.js";
import { createRelaySettingsStore, createMemoryStorage } from "../tizen/js/core/relay/relaySettingsStore.js";
import {
  evaluatePlaybackRisks,
  selectBestCompatibleAudioTrack
} from "../tizen/js/core/relay/relayAudioCodecPolicy.js";
import { buildDiagnosticReport, formatDiagnosticText } from "../tizen/js/core/relay/relayDiagnostics.js";
import { createRelayPlaybackCoordinator } from "../tizen/js/core/relay/relayPlaybackCoordinator.js";

const SAMPLE_INFO_HASH = "0123456789abcdef0123456789abcdef01234567";
const OPEN_MEDIA_LICENSE_TAG = "CC0-1.0 synthetic open-licensed Matroska/binary test fixture";

// Build a deterministic 2 MB open-licensed media fixture starting with a valid EBML Matroska header
// and containing a realistic track table description for Range & seek integrity verification.
function createMediaFixture(sizeBytes = 2 * 1024 * 1024) {
  const buf = Buffer.alloc(sizeBytes);
  // EBML magic + minimal Matroska DocType header bytes
  const header = Buffer.from([
    0x1a, 0x45, 0xdf, 0xa3, 0x9f, 0x42, 0x86, 0x81, 0x01,
    0x42, 0xf7, 0x81, 0x01, 0x42, 0xf2, 0x81, 0x04,
    0x42, 0xf3, 0x81, 0x08, 0x42, 0x82, 0x88, 0x6d, 0x61, 0x74, 0x72, 0x6f, 0x73, 0x6b, 0x61
  ]);
  header.copy(buf, 0);
  const tag = Buffer.from(OPEN_MEDIA_LICENSE_TAG, "utf8");
  for (let i = header.length; i < sizeBytes; i += tag.length) {
    const remaining = sizeBytes - i;
    tag.copy(buf, i, 0, Math.min(tag.length, remaining));
  }
  return buf;
}

function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function startMockRelayPhone({ deviceId, deviceName, pin, mediaBytes, activeStreams = 0, allowPin = true }) {
  const validTokens = new Set();
  const pendingPairs = new Map();
  const streamTokens = new Map();
  let healthy = true;

  const server = http.createServer((req, res) => {
    res.setHeader("Access-Control-Allow-Origin", "*");
    res.setHeader("Access-Control-Allow-Headers", "Content-Type, X-Nuvio-Token, Range");
    res.setHeader("Access-Control-Expose-Headers", "Content-Range, Content-Length, Accept-Ranges");

    if (req.method === "OPTIONS") {
      res.writeHead(204);
      res.end();
      return;
    }
    if (!healthy) {
      req.socket.destroy();
      return;
    }

    const url = new URL(req.url || "/", "http://127.0.0.1");
    const sendJson = (status, body) => {
      const payload = JSON.stringify(body);
      res.writeHead(status, { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(payload) });
      res.end(payload);
    };
    const readJson = () =>
      new Promise((resolve) => {
        const chunks = [];
        req.on("data", (c) => chunks.push(c));
        req.on("end", () => {
          try {
            resolve(JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}"));
          } catch {
            resolve({});
          }
        });
      });
    const requireAuth = () => {
      const token = String(req.headers["x-nuvio-token"] || "");
      if (!token || !validTokens.has(token)) {
        sendJson(401, { error: "unauthorized" });
        return false;
      }
      return true;
    };

    if (url.pathname === "/api/v1/ping" && req.method === "GET") {
      sendJson(200, {
        deviceId,
        deviceName,
        protocolVersion: 1,
        engineReady: true,
        activeStreams,
        pairedDeviceFingerprints: []
      });
      return;
    }

    if (url.pathname === "/api/v1/pair/request" && req.method === "POST") {
      void readJson().then((body) => {
        if (allowPin && body.pin && String(body.pin) === pin) {
          const token = crypto.randomBytes(32).toString("base64url");
          validTokens.add(token);
          sendJson(200, { paired: true, token, deviceId, deviceName });
          return;
        }
        const requestId = crypto.randomUUID();
        pendingPairs.set(requestId, { status: "approved", token: crypto.randomBytes(32).toString("base64url") });
        sendJson(200, { paired: false, pending: true, requestId });
      });
      return;
    }

    if (url.pathname === "/api/v1/pair/status" && req.method === "GET") {
      const reqId = url.searchParams.get("requestId") || "";
      const entry = pendingPairs.get(reqId);
      if (!entry) {
        sendJson(404, { status: "expired" });
        return;
      }
      const token = entry.token;
      validTokens.add(token);
      pendingPairs.delete(reqId);
      sendJson(200, { status: "approved", token, deviceId, deviceName });
      return;
    }

    if (url.pathname === "/api/v1/status" && req.method === "GET") {
      if (!requireAuth()) return;
      sendJson(200, {
        deviceId,
        deviceName,
        engineReady: true,
        uptimeSec: 120,
        downloadBps: 45_000_000 / 8,
        uploadBps: 1_200_000 / 8,
        connectedSeeders: 12,
        activePeers: 24,
        totalPeers: 40,
        cacheUsedBytes: 128 * 1024 * 1024,
        cacheCapacityBytes: 384 * 1024 * 1024,
        cacheFillPct: 33.3,
        temperatureC: 36.4,
        thermalStatus: "none",
        activeStreams,
        cacheProfile: "REMUX_4K",
        useDiskCache: false,
        lanSpeedBps: 180_000_000 / 8,
        idleRemainingSec: 1740,
        appVersion: "1.0.0"
      });
      return;
    }

    if (url.pathname === "/api/v1/torrents/prepare" && req.method === "POST") {
      if (!requireAuth()) return;
      void readJson().then((body) => {
        const infoHash = String(body.infoHash || SAMPLE_INFO_HASH).toLowerCase();
        const fileIdx = Number.isInteger(body.fileIdx) && body.fileIdx >= 0 ? body.fileIdx : 0;
        const streamToken = crypto.randomBytes(24).toString("base64url");
        streamTokens.set(streamToken, { infoHash, fileIdx });
        const addr = server.address();
        const filename = "BigBuckBunny_CC0_Sample_4K.mkv";
        sendJson(200, {
          streamUrl: `http://127.0.0.1:${addr.port}/stream/${streamToken}/${infoHash}/${fileIdx}/${filename}`,
          streamToken,
          infoHash,
          fileIdx,
          filename,
          fileSizeBytes: mediaBytes.length,
          totalPeers: 40,
          activePeers: 24,
          connectedSeeders: 12,
          preloadBytes: 1024 * 1024,
          audioProbe: {
            tracks: [
              { index: 0, codecId: "A_TRUEHD", codec: "TrueHD Atmos", language: "eng", channels: 8, compatibility: "UNSUPPORTED_OR_RISKY" },
              { index: 1, codecId: "A_EAC3", codec: "E-AC-3", language: "eng", channels: 6, compatibility: "SUPPORTED" },
              { index: 2, codecId: "A_AAC", codec: "AAC", language: "tur", channels: 2, compatibility: "SUPPORTED" }
            ]
          }
        });
      });
      return;
    }

    if (url.pathname === "/api/v1/media/probe" && req.method === "GET") {
      if (!requireAuth()) return;
      sendJson(200, {
        infoHash: url.searchParams.get("hash") || SAMPLE_INFO_HASH,
        fileIdx: Number(url.searchParams.get("index") || 0),
        tracks: [
          { index: 0, codecId: "A_TRUEHD", codec: "TrueHD Atmos", language: "eng", channels: 8, compatibility: "UNSUPPORTED_OR_RISKY" },
          { index: 1, codecId: "A_EAC3", codec: "E-AC-3", language: "eng", channels: 6, compatibility: "SUPPORTED" },
          { index: 2, codecId: "A_AAC", codec: "AAC", language: "tur", channels: 2, compatibility: "SUPPORTED" }
        ]
      });
      return;
    }

    if (url.pathname === "/api/v1/torrents/drop" && req.method === "POST") {
      if (!requireAuth()) return;
      void readJson().then((body) => {
        const target = String(body.hash || "").toLowerCase();
        for (const [tok, entry] of streamTokens.entries()) {
          if (entry.infoHash === target) streamTokens.delete(tok);
        }
        sendJson(200, { dropped: true, hash: target });
      });
      return;
    }

    if (url.pathname === "/api/v1/speedtest/ping" && req.method === "GET") {
      if (!requireAuth()) return;
      sendJson(200, { ok: true, ts: Date.now() });
      return;
    }

    if (url.pathname === "/api/v1/speedtest" && req.method === "GET") {
      if (!requireAuth()) return;
      const requested = Math.min(Number(url.searchParams.get("bytes") || 1048576), 64 * 1024 * 1024);
      const chunk = Buffer.alloc(65536, 0x5a);
      res.writeHead(200, {
        "Content-Type": "application/octet-stream",
        "Content-Length": requested,
        "Cache-Control": "no-store"
      });
      let sent = 0;
      const pump = () => {
        while (sent < requested) {
          const slice = sent + chunk.length <= requested ? chunk : chunk.subarray(0, requested - sent);
          sent += slice.length;
          if (!res.write(slice)) {
            res.once("drain", pump);
            return;
          }
        }
        res.end();
      };
      pump();
      return;
    }

    if (url.pathname === "/api/v1/diagnostics" && req.method === "GET") {
      if (!requireAuth()) return;
      sendJson(200, {
        deviceId,
        deviceName,
        engine: "TorrServer MatriX.152",
        logs: ["[INFO] Gateway started on :8765", "[INFO] Stream /stream/[REDACTED]/012345/0/file.mkv served"]
      });
      return;
    }

    const streamMatch = url.pathname.match(/^\/stream\/([^/]+)\/([0-9a-f]{40})\/(\d+)\//i);
    if (streamMatch && (req.method === "GET" || req.method === "HEAD")) {
      const [, tok, hash, idxStr] = streamMatch;
      const entry = streamTokens.get(tok);
      if (!entry || entry.infoHash !== hash.toLowerCase() || entry.fileIdx !== Number(idxStr)) {
        sendJson(403, { error: "invalid_stream_token" });
        return;
      }
      const rangeHeader = String(req.headers.range || "");
      res.setHeader("Accept-Ranges", "bytes");
      res.setHeader("Content-Type", "video/x-matroska");

      if (rangeHeader.startsWith("bytes=")) {
        const [startStr, endStr] = rangeHeader.slice(6).split("-");
        const start = startStr ? Number(startStr) : 0;
        const end = endStr ? Math.min(Number(endStr), mediaBytes.length - 1) : mediaBytes.length - 1;
        if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || start > end || start >= mediaBytes.length) {
          res.writeHead(416, { "Content-Range": `bytes */${mediaBytes.length}` });
          res.end();
          return;
        }
        const slice = mediaBytes.subarray(start, end + 1);
        res.writeHead(206, {
          "Content-Range": `bytes ${start}-${end}/${mediaBytes.length}`,
          "Content-Length": slice.length
        });
        res.end(req.method === "HEAD" ? undefined : slice);
        return;
      }

      res.writeHead(200, { "Content-Length": mediaBytes.length });
      res.end(req.method === "HEAD" ? undefined : mediaBytes);
      return;
    }

    sendJson(404, { error: "not_found" });
  });

  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        port: addr.port,
        setHealthy: (v) => { healthy = v; },
        close: () => new Promise((r) => server.close(() => r()))
      });
    });
  });
}

async function runLiveTestIfConfigured() {
  const liveUrl = process.env.RELAY_TEST_URL;
  if (!liveUrl) return false;
  const parsed = new URL(liveUrl);
  const ip = parsed.hostname;
  const port = Number(parsed.port || 8765);
  console.log(`[E2E] Running live Relay server test against ${ip}:${port}`);
  const ping = await pingPhone(ip, port, { timeoutMs: 2000 });
  assert.ok(ping.deviceId, "Live ping must return deviceId");
  assert.equal(ping.protocolVersion, 1);
  if (process.env.RELAY_TEST_PIN) {
    const paired = await requestPairing(ip, port, {
      tvId: "e2e-live-tv",
      tvName: "E2E Live Verifier",
      pin: process.env.RELAY_TEST_PIN
    });
    assert.equal(paired.paired, true);
    assert.ok(paired.token);
    const status = await getStatus({ lastIp: ip, port, token: paired.token });
    assert.equal(status.deviceId, ping.deviceId);
    const speed = await runLanSpeedTest({ lastIp: ip, port, token: paired.token }, { bytes: 2 * 1024 * 1024 });
    assert.ok(speed.downloadMbps > 0);
  }
  console.log("[E2E] Live Relay server test PASSED.");
  return true;
}

async function main() {
  const mediaBytes = createMediaFixture(2 * 1024 * 1024);
  const primary = await startMockRelayPhone({
    deviceId: "phone-kayra-1",
    deviceName: "Kayra Infinix GT 20 Pro",
    pin: "482910",
    mediaBytes,
    activeStreams: 0
  });
  const backup = await startMockRelayPhone({
    deviceId: "phone-brother-2",
    deviceName: "Abi Telefon",
    pin: "771204",
    mediaBytes,
    activeStreams: 0
  });

  try {
    const store = createRelaySettingsStore({ storage: createMemoryStorage() });
    const coordinator = createRelayPlaybackCoordinator();

    // 1. Public discovery ping
    const ping1 = await pingPhone("127.0.0.1", primary.port);
    assert.equal(ping1.deviceId, "phone-kayra-1");
    assert.equal(ping1.protocolVersion, 1);
    assert.equal(ping1.engineReady, true);
    assert.equal("token" in ping1, false, "Ping must never leak tokens");

    // 2. Unauthorized access must return 401
    await assert.rejects(
      () => getStatus({ lastIp: "127.0.0.1", port: primary.port, token: "invalid-secret-token" }),
      (err) => err.status === 401
    );

    // 3. 6-digit PIN pairing (primary) + approval polling pairing (backup)
    const pair1 = await requestPairing("127.0.0.1", primary.port, {
      tvId: "samsung-tizen-10",
      tvName: "Salon Samsung TV",
      pin: "482910"
    });
    assert.equal(pair1.paired, true);
    assert.ok(pair1.token.length >= 20);

    const pair2Req = await requestPairing("127.0.0.1", backup.port, {
      tvId: "samsung-tizen-10",
      tvName: "Salon Samsung TV"
    });
    assert.equal(pair2Req.pending, true);
    const pair2Poll = await pollPairingStatus("127.0.0.1", backup.port, pair2Req.requestId);
    assert.equal(pair2Poll.status, "approved");
    assert.ok(pair2Poll.token.length >= 20);

    const phone1 = {
      deviceId: pair1.deviceId,
      name: pair1.deviceName,
      lastIp: "127.0.0.1",
      port: primary.port,
      token: pair1.token,
      priority: 0
    };
    const phone2 = {
      deviceId: pair2Poll.deviceId,
      name: pair2Poll.deviceName,
      lastIp: "127.0.0.1",
      port: backup.port,
      token: pair2Poll.token,
      priority: 1
    };
    store.upsertPairedPhone(phone1);
    store.upsertPairedPhone(phone2);
    store.set({ engineMode: "AUTO", autoFailoverEnabled: true, autoSelectCompatibleAudio: true });

    // 4. Prepare torrent & verify ephemeral stream capability URL
    const prepared = await prepareTorrent(phone1, {
      infoHash: SAMPLE_INFO_HASH,
      fileIdx: 0,
      title: "Big Buck Bunny CC0 Sample",
      preload: true
    });
    assert.ok(prepared.streamUrl.includes(`/stream/${prepared.streamToken}/${SAMPLE_INFO_HASH}/0/`));

    // 5. HTTP HEAD + Range 206 Partial Content + mid-file seek integrity
    const headRes = await fetch(prepared.streamUrl, { method: "HEAD" });
    assert.equal(headRes.status, 200);
    assert.equal(headRes.headers.get("accept-ranges"), "bytes");
    assert.equal(Number(headRes.headers.get("content-length")), mediaBytes.length);

    const range1 = await fetch(prepared.streamUrl, { headers: { Range: "bytes=0-65535" } });
    assert.equal(range1.status, 206);
    assert.equal(range1.headers.get("content-range"), `bytes 0-65535/${mediaBytes.length}`);
    const body1 = Buffer.from(await range1.arrayBuffer());
    assert.equal(sha256(body1), sha256(mediaBytes.subarray(0, 65536)));

    const seekStart = 1048576;
    const seekEnd = seekStart + 65535;
    const seekRes = await fetch(prepared.streamUrl, { headers: { Range: `bytes=${seekStart}-${seekEnd}` } });
    assert.equal(seekRes.status, 206);
    assert.equal(seekRes.headers.get("content-range"), `bytes ${seekStart}-${seekEnd}/${mediaBytes.length}`);
    const seekBody = Buffer.from(await seekRes.arrayBuffer());
    assert.equal(sha256(seekBody), sha256(mediaBytes.subarray(seekStart, seekEnd + 1)));

    // 6. Audio codec probe -> Tizen AVPlay compatible track selection + separated risk warnings
    const probe = await probeMediaAudio(phone1, SAMPLE_INFO_HASH, 0);
    assert.equal(probe.tracks.length, 3);
    const selectedAudio = selectBestCompatibleAudioTrack(probe.tracks, "eng");
    assert.ok(selectedAudio, "Should select a compatible audio track");
    assert.equal(selectedAudio.codec, "E-AC-3", "Must prefer compatible E-AC-3 over TrueHD Atmos");

    const risks = evaluatePlaybackRisks({
      stream: { title: "Sample.2160p.UHD.BluRay.REMUX.TrueHD.Atmos", sizeBytes: 64 * 1024 ** 3 },
      audioTracks: probe.tracks,
      selectedAudioTrack: probe.tracks[0],
      torrentStat: { downloadBps: 20_000_000 / 8, connectedSeeders: 0, activePeers: 18 },
      lanSpeedMbps: 180
    });
    const categories = new Set(risks.map((r) => r.category));
    assert.ok(categories.has("CODEC_AUDIO_UNSUPPORTED"), "Must emit codec risk separately");
    assert.ok(categories.has("TORRENT_SWARM_SLOW"), "Must emit torrent swarm risk separately");
    assert.ok(!categories.has("LAN_BOTTLENECK"), "Must NOT falsely blame 180 Mbps LAN");

    // 7. Phone <-> TV LAN Speed Test
    const speedTest = await runLanSpeedTest(phone1, { bytes: 4 * 1024 * 1024 });
    assert.ok(speedTest.rttMs >= 0);
    assert.ok(speedTest.downloadMbps > 0);
    assert.equal(speedTest.readiness, "REMUX_4K_READY");

    // 8. Resolve via coordinator & test Family Mode mid-playback failover preserving resumeSeconds
    const resolved = await coordinator.resolveTorrentStream(
      { infoHash: SAMPLE_INFO_HASH, fileIdx: 0, title: "Big Buck Bunny CC0 Sample" },
      {},
      { store }
    );
    assert.equal(resolved.action, "resolved");
    assert.equal(resolved.stream.tizenP2p.relayDeviceId, "phone-kayra-1");

    // Simulate primary phone dropping mid-playback at 1423 seconds
    primary.setHealthy(false);
    const failover = await coordinator.tryFailoverOnDisconnect(resolved.stream, 1423, { store });
    assert.equal(failover.status, "failover");
    assert.equal(failover.resumeSeconds, 1423);
    assert.equal(failover.stream.tizenP2p.relayDeviceId, "phone-brother-2");
    assert.equal(failover.toDeviceName, "Abi Telefon");

    // 9. Diagnostics & strict secret redaction
    const phoneDiag = await fetchPhoneDiagnostics(phone2);
    assert.ok(phoneDiag.deviceId === "phone-brother-2");
    const report = buildDiagnosticReport({
      activeSession: {
        phone: phone2,
        infoHash: SAMPLE_INFO_HASH,
        fileIdx: 0,
        streamToken: prepared.streamToken,
        playbackUrl: prepared.streamUrl
      },
      lastLanTest: speedTest,
      risks,
      store
    });
    const textReport = formatDiagnosticText(report);
    const jsonReport = JSON.stringify(report);
    assert.ok(!jsonReport.includes(pair1.token), "Token 1 must be redacted from JSON report");
    assert.ok(!jsonReport.includes(pair2Poll.token), "Token 2 must be redacted from JSON report");
    assert.ok(!jsonReport.includes(prepared.streamToken), "Stream token must be redacted from JSON report");
    assert.ok(!textReport.includes(pair1.token), "Token 1 must be redacted from TXT report");
    assert.ok(!textReport.includes(prepared.streamToken), "Stream token must be redacted from TXT report");

    // 10. Drop torrent invalidates ephemeral stream token (on healthy backup phone)
    await dropTorrent(phone2, SAMPLE_INFO_HASH);
    const postDrop = await fetch(failover.stream.url);
    assert.equal(postDrop.status, 403, "Dropped stream token must be rejected");

    await runLiveTestIfConfigured();

    console.log(
      JSON.stringify(
        {
          status: "PASS",
          checks: 10,
          mediaFixture: OPEN_MEDIA_LICENSE_TAG,
          fixtureBytes: mediaBytes.length,
          selectedAudioCodec: selectedAudio.codec,
          lanSpeedMbps: Number(speedTest.downloadMbps.toFixed(1)),
          failoverTarget: failover.toDeviceName,
          redactionVerified: true
        },
        null,
        2
      )
    );
  } finally {
    await primary.close();
    await backup.close();
  }
}

main().catch((err) => {
  console.error("[E2E] FAILED:", err);
  process.exit(1);
});
