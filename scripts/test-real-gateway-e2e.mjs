#!/usr/bin/env node
/**
 * Real Cross-Stack E2E Test & Loopback Benchmark Harness for Nuvio Relay v2.0.0.
 *
 * Drives the REAL Tizen Relay JS modules (`tizen/js/core/relay/*`) and REAL
 * `tizen/services/plugin-http.cjs` UDP discovery bridge against TWO REAL compiled
 * Kotlin `RelayGatewayServer` instances + TWO `DiscoveryBroadcaster` UDP v2
 * responders (`com.nuviorelay.RealGatewayE2eHarness`) over live loopback TCP/UDP sockets.
 */

import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import path from "node:path";
import readline from "node:readline";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

import {
  discoverViaLocalUdpService,
  dropTorrent,
  getTorrentStat,
  pingPhone,
  pollPairingStatus,
  prepareTorrent,
  probeMediaAudio,
  requestPairing,
  runLanSpeedTest
} from "../tizen/js/core/relay/relayProtocol.js";
import { createMemoryStorage, createRelaySettingsStore } from "../tizen/js/core/relay/relaySettingsStore.js";
import { createRelayPlaybackCoordinator } from "../tizen/js/core/relay/relayPlaybackCoordinator.js";
import { findReadyPairedPhone, resetDiscoveryState } from "../tizen/js/core/relay/relayDiscovery.js";
import { buildDiagnosticReport, formatDiagnosticText } from "../tizen/js/core/relay/relayDiagnostics.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT_DIR = path.resolve(__dirname, "..");
const ANDROID_DIR = path.join(ROOT_DIR, "android");
const require = createRequire(import.meta.url);
const { createPluginHttpServer } = require(path.join(ROOT_DIR, "tizen/services/plugin-http.cjs"));

function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

async function controlPost(controlPort, route, body = {}) {
  const res = await fetch(`http://127.0.0.1:${controlPort}${route}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  });
  return res.json();
}

function resolveTestClasspath() {
  if (process.env.NUVIO_E2E_CLASSPATH) {
    return process.env.NUVIO_E2E_CLASSPATH;
  }
  const gradleBin = path.join(ANDROID_DIR, "gradlew");
  const out = execFileSync(gradleBin, ["--no-daemon", "-q", ":app:printTestRuntimeClasspath"], {
    cwd: ANDROID_DIR,
    encoding: "utf8",
    maxBuffer: 16 * 1024 * 1024
  });
  const line = out
    .split(/\r?\n/)
    .find((l) => l.startsWith("CLASSPATH="));
  if (!line) {
    throw new Error("Could not resolve test runtime classpath from Gradle");
  }
  return line.slice("CLASSPATH=".length).trim();
}

async function spawnHarness(classpath) {
  const child = spawn("java", ["-cp", classpath, "com.nuviorelay.RealGatewayE2eHarness"], {
    stdio: ["pipe", "pipe", "pipe"]
  });
  let stderrBuf = "";
  child.stderr.on("data", (d) => {
    stderrBuf += d.toString("utf8");
  });
  const ready = await new Promise((resolve, reject) => {
    const rl = readline.createInterface({ input: child.stdout });
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(`Harness timed out waiting for readiness. stderr=${stderrBuf}`));
    }, 15000);
    rl.once("line", (line) => {
      clearTimeout(timer);
      rl.close();
      try {
        resolve(JSON.parse(line));
      } catch (err) {
        reject(new Error(`Invalid harness JSON: ${line} (${err.message})`));
      }
    });
    child.once("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`Harness exited early with code=${code}. stderr=${stderrBuf}`));
    });
  });
  return { child, ready };
}

async function main() {
  console.log("==> Resolving compiled Kotlin gateway test classpath...");
  const classpath = resolveTestClasspath();
  const { child, ready } = await spawnHarness(classpath);
  const pluginServer = createPluginHttpServer({ port: 0 });
  await new Promise((resolve) => pluginServer.listen(0, "127.0.0.1", resolve));
  const pluginUrl = `http://127.0.0.1:${pluginServer.address().port}`;
  const metrics = {};

  try {
    const { phoneA, phoneB, pinA, pinB, controlPort, infoHash, mediaSha256, mediaSize } = ready;

    // 1. Real UDP v2 discovery through plugin-http.cjs -> Kotlin DiscoveryBroadcaster
    const udpStart = Date.now();
    const udpFoundA = await discoverViaLocalUdpService({
      serviceUrl: pluginUrl,
      udpPort: phoneA.udpPort,
      timeoutMs: 400,
      targets: ["127.0.0.1"]
    });
    metrics.udpDiscoveryMs = Date.now() - udpStart;
    assert.equal(udpFoundA.length, 1);
    assert.equal(udpFoundA[0].deviceId, phoneA.deviceId);
    assert.equal(udpFoundA[0].apiRevision, 2);

    // 2. Unauthenticated /ping v2 footprint check
    const pingStart = Date.now();
    const pingA = await pingPhone("127.0.0.1", phoneA.port);
    metrics.httpPingRttMs = Date.now() - pingStart;
    assert.equal(pingA.protocolVersion, 1);
    assert.equal(pingA.apiRevision, 2);
    assert.equal("pairedDeviceFingerprints" in pingA, false);
    assert.ok(Array.isArray(pingA.capabilities) && pingA.capabilities.includes("session_drop"));

    // 3. PIN pairing (Phone A & B) + 1-tap approval + pair rate-limit 429
    const pairA = await requestPairing("127.0.0.1", phoneA.port, { tvId: "tv-1", tvName: "Living Room", pin: pinA });
    const pairB = await requestPairing("127.0.0.1", phoneB.port, { tvId: "tv-1", tvName: "Living Room", pin: pinB });
    assert.equal(pairA.paired, true);
    assert.equal(pairB.paired, true);

    const pendingReq = await requestPairing("127.0.0.1", phoneA.port, { tvId: "tv-2", tvName: "Bedroom" });
    assert.equal(pendingReq.pending, true);
    await controlPost(controlPort, "/pair-approve", { phone: "A", requestId: pendingReq.requestId });
    const pairTv2 = await pollPairingStatus("127.0.0.1", phoneA.port, pendingReq.requestId);
    assert.equal(pairTv2.status, "approved");
    assert.ok(pairTv2.token);

    // Rate-limit check: 5 new distinct TV IDs succeed/reuse then 6th triggers 429
    let hit429 = false;
    for (let i = 0; i < 6; i += 1) {
      try {
        await requestPairing("127.0.0.1", phoneB.port, { tvId: `rl-tv-${i}`, tvName: `RL ${i}` });
      } catch (err) {
        if (err.status === 429) {
          hit429 = true;
          break;
        }
      }
    }
    assert.equal(hit429, true, "Expected HTTP 429 from pair request rate limiter");

    const phoneObjA = { deviceId: phoneA.deviceId, name: phoneA.deviceName, lastIp: "127.0.0.1", port: phoneA.port, token: pairA.token, priority: 0 };
    const phoneObjB = { deviceId: phoneB.deviceId, name: phoneB.deviceName, lastIp: "127.0.0.1", port: phoneB.port, token: pairB.token, priority: 1 };
    const phoneObjATv2 = { ...phoneObjA, token: pairTv2.token };

    // 4. Prepare torrent + real EBML AudioCompatAnalyzer probe
    const prep1 = await prepareTorrent(phoneObjA, {
      infoHash,
      hintFilename: "Cosmos.Laundromat.S01E01.2160p.HDR10.mkv",
      sessionId: "sess-tv1",
      preload: false
    });
    assert.equal(prep1.filename, "Cosmos.Laundromat.S01E01.2160p.HDR10.mkv");
    assert.equal(prep1.metadataReady, true);
    assert.equal(prep1.audioProbe.isMatroska, true);
    assert.equal(prep1.audioProbe.hasFrontCues, true);
    assert.equal(prep1.audioProbe.videoTracks[0].hdrFormat, "HDR10");
    assert.equal(prep1.audioProbe.subtitleTracks.length, 1);
    // TrueHD (0), E-AC-3 (1), Commentary AAC (2) -> must recommend E-AC-3 (1)
    assert.equal(prep1.audioProbe.recommendedAudioTrackIndex, 1);
    assert.ok(prep1.estimatedBitrateMbps > 0);

    // 5. HTTP Range 206 + full SHA-256 integrity + sequential read vs mid-file seek telemetry
    const ttfbStart = Date.now();
    const fullResp = await fetch(prep1.streamUrl, { headers: { Range: `bytes=0-${mediaSize - 1}` } });
    const fullBuf = Buffer.from(await fullResp.arrayBuffer());
    metrics.rangeTtfbMs = Date.now() - ttfbStart;
    assert.equal(fullResp.status, 206);
    assert.equal(fullBuf.length, mediaSize);
    assert.equal(sha256(fullBuf), mediaSha256);

    const probeDirect = await probeMediaAudio(phoneObjA, infoHash, 1);
    assert.equal(probeDirect.recommendedAudioTrackIndex, 1);

    // 6. LAN Speedtest benchmark
    const speedRes = await runLanSpeedTest(phoneObjA, { bytes: 8 * 1024 * 1024 });
    metrics.lanSpeedtestMbps = speedRes.downloadMbps;
    assert.equal(speedRes.bytesTransferred, 8 * 1024 * 1024);

    // 7. Fault injection: TORRENT_SWARM_STARVED + Bug #18 same-TV session superseding + #10/#21/#23 telemetry fields
    await controlPost(controlPort, "/fault", { phone: "A", downloadBps: 10000, connectedSeeders: 0, activePeers: 1, holBlocked: false });
    await prepareTorrent(phoneObjA, { infoHash, sessionId: "sess-tv1-stat", preload: false });
    // Bug #18: re-preparing the same (tv-1, infoHash) must immediately revoke old prep1 token
    const oldTokenResp = await fetch(prep1.streamUrl, { headers: { Range: "bytes=0-63" } });
    assert.equal(oldTokenResp.status, 401, "Superseded token for same TV+hash must be revoked");

    const statStarved = await getTorrentStat(phoneObjA, infoHash, { fileId: 1 });
    assert.ok("runwaySec" in statStarved && "diagnosis" in statStarved && "upstreamWaitAvgMs" in statStarved);
    assert.equal(statStarved.thermalStatus, "OK");
    assert.equal(statStarved.activeFileId, 1);
    assert.equal(statStarved.seekCount, 0, "Sequential range read must not count as a seek");

    // 8. Two-TV session isolation drop (TV 1 drops -> engine stays alive for TV 2)
    const prepTv2 = await prepareTorrent(phoneObjATv2, { infoHash, sessionId: "sess-tv2", preload: false });
    const dropTv1 = await dropTorrent(phoneObjA, infoHash, { sessionId: "sess-tv1-stat" });
    assert.equal(dropTv1.engineDropped, false);
    assert.equal(dropTv1.remainingSessions, 1);
    const tv2StillOk = await fetch(prepTv2.streamUrl, { headers: { Range: "bytes=0-63" } });
    assert.equal(tv2StillOk.status, 206);

    const dropTv2 = await dropTorrent(phoneObjATv2, infoHash, { sessionId: "sess-tv2" });
    assert.equal(dropTv2.engineDropped, true);
    assert.equal(dropTv2.remainingSessions, 0);

    // 9. Thermal throttle + prepare-failure cascade (Phone A unready -> Phone B selected!)
    await controlPost(controlPort, "/fault", { phone: "A", thermalStatus: "CRITICAL", engineReady: false });
    const store = createRelaySettingsStore({ storage: createMemoryStorage(), storageKey: "e2eStore" });
    store.set({ pairedPhones: [phoneObjA, phoneObjB], engineMode: "AUTO", autoFailoverEnabled: true });
    resetDiscoveryState();
    const coordinator = createRelayPlaybackCoordinator();

    const discovery = await findReadyPairedPhone({ store, allowSubnetScan: false, allowUdpDiscovery: false });
    assert.equal(discovery.selected?.deviceId, phoneB.deviceId, "Ready Phone B must win over unready/hot Phone A");

    const resolved = await coordinator.resolveTorrentStream(
      { infoHash, fileIdx: 0, behaviorHints: { filename: "Cosmos.Laundromat.S01E01.2160p.HDR10.mkv" } },
      {},
      { store, findReadyPairedPhone: async () => ({ selected: phoneObjA, online: [phoneObjA, phoneObjB] }) }
    );
    assert.equal(resolved.action, "resolved");
    assert.equal(resolved.phone.deviceId, phoneB.deviceId, "Prepare cascade must fall back to Phone B when Phone A is 503");

    // 10. Mid-stream disconnect failover (restore Phone A as active, then stop Phone A -> failover to Phone B)
    await controlPost(controlPort, "/fault", { phone: "A", thermalStatus: "OK", engineReady: true });
    const stale = await coordinator.tryFailoverOnDisconnect(
      { infoHash, tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: phoneA.deviceId, infoHash, fileIdx: 0 } },
      742, { store }
    );
    assert.equal(stale.reason, "superseded");
    assert.equal(coordinator.getActiveSession().phone.deviceId, phoneB.deviceId);
    await coordinator.releaseActiveTorrent(infoHash);
    const primary = await coordinator.resolveTorrentStream(
      { infoHash, fileIdx: 0 }, {},
      { store, findReadyPairedPhone: async () => ({ selected: phoneObjA }) }
    );
    assert.equal(primary.phone.deviceId, phoneA.deviceId);
    const firstRange = await fetch(primary.stream.url, { headers: { Range: "bytes=0-4095" } });
    assert.equal(firstRange.status, 206);
    assert.equal((await firstRange.arrayBuffer()).byteLength, 4096);
    const failStart = Date.now();
    await controlPost(controlPort, "/stop-phone", { phone: "A" });
    const failover = await coordinator.tryFailoverOnDisconnect(
      primary.stream,
      742,
      { store, findReadyPairedPhone: async () => ({ selected: phoneObjB, online: [phoneObjB] }) }
    );
    metrics.failoverLatencyMs = Date.now() - failStart;
    assert.equal(failover.status, "failover");
    assert.equal(failover.resumeSeconds, 742);
    assert.equal(failover.stream.tizenP2p.relayDeviceId, phoneB.deviceId);

    const nextRange = await fetch(failover.stream.url, { headers: { Range: "bytes=4096-8191" } });
    assert.equal(nextRange.status, 206);
    assert.deepEqual(Buffer.from(await nextRange.arrayBuffer()), fullBuf.subarray(4096, 8192));

    // 11. Diagnostics redaction check
    const report = buildDiagnosticReport({
      activeSession: coordinator.getActiveSession(),
      lastDiscovery: discovery,
      lastTorrentStat: statStarved,
      lastLanTest: speedRes,
      store
    });
    const reportText = formatDiagnosticText(report);
    assert.equal(reportText.includes(pairA.token), false);
    assert.equal(reportText.includes(pairB.token), false);

    console.log("\n=== Real Kotlin Gateway <-> Tizen JS E2E PASSED ===");
    console.log("Loopback VM Benchmark Results (NOT physical Wi-Fi/TV numbers):");
    console.log(`  - UDP v2 discovery (plugin-http -> DiscoveryBroadcaster): ${metrics.udpDiscoveryMs} ms`);
    console.log(`  - HTTP /api/v1/ping RTT:                                  ${metrics.httpPingRttMs} ms`);
    console.log(`  - Range 206 2MB transfer + SHA-256:                       ${metrics.rangeTtfbMs} ms`);
    console.log(`  - LAN speedtest (8 MB loopback):                          ${metrics.lanSpeedtestMbps} Mbps`);
    console.log(`  - Failover switch (Phone A stopped -> Phone B ready):     ${metrics.failoverLatencyMs} ms`);
  } finally {
    await new Promise((resolve) => pluginServer.close(resolve));
    try {
      await controlPost(ready.controlPort, "/shutdown");
    } catch (_) {}
    child.stdin.end();
    await new Promise((resolve) => {
      const t = setTimeout(() => {
        child.kill("SIGKILL");
        resolve();
      }, 2000);
      child.once("exit", () => {
        clearTimeout(t);
        resolve();
      });
    });
  }
}

main().catch((err) => {
  console.error("Real-gateway E2E FAILED:", err);
  process.exit(1);
});
