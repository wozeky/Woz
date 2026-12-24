import { RelaySettingsStore } from "./relaySettingsStore.js";

const SENSITIVE_KEY_PATTERN = /^(token|authToken|pin|x-nuvio-token|authorization|password|secret|passkey|apikey|streamToken|issuedToken)$/i;

export function redactSensitiveData(value, seen = new WeakSet()) {
  if (value == null) {
    return value;
  }
  if (typeof value === "string") {
    return value
      .replace(/(\/stream\/)[^/?#\s]+(\/?)/gi, "$1[REDACTED]$2")
      .replace(/(x-nuvio-token["']?\s*[:=]\s*["']?)[^\s"',;}\]]+/gi, "$1[REDACTED]")
      .replace(/(authorization["']?\s*[:=]\s*["']?(?:bearer\s+)?)[^\s"',;}\]]+/gi, "$1[REDACTED]")
      .replace(/([?&](?:token|pin|auth|key|passkey|apikey)=)[^&\s#]+/gi, "$1[REDACTED]")
      .replace(/(\/announce\/)[a-f0-9]{16,}/gi, "$1[REDACTED]")
      .replace(/([?&]tr=)[^&\s"']+/gi, "$1[REDACTED]");
  }
  if (typeof value !== "object") {
    return value;
  }
  if (seen.has(value)) {
    return "[Circular]";
  }
  seen.add(value);
  if (Array.isArray(value)) {
    return value.map((entry) => redactSensitiveData(entry, seen));
  }
  const output = {};
  for (const key of Object.keys(value)) {
    if (SENSITIVE_KEY_PATTERN.test(key)) {
      output[key] = "[REDACTED]";
    } else {
      output[key] = redactSensitiveData(value[key], seen);
    }
  }
  return output;
}

export function buildDiagnosticReport({
  activeSession = null,
  lastDiscovery = null,
  lastPhoneStatus = null,
  lastTorrentStat = null,
  lastLanTest = null,
  lastDiagnosis = null,
  risks = [],
  store = RelaySettingsStore
} = {}) {
  const settingsSnapshot = store && typeof store.getRedactedSnapshot === "function" ? store.getRedactedSnapshot() : null;
  const riskList = Array.isArray(risks) ? risks : [];

  const categorizedRisks = {
    codec: riskList.filter((item) => item?.category === "CODEC_AUDIO_UNSUPPORTED" || item?.category === "CODEC_AUDIO_CONVERSION_AVAILABLE"),
    torrentSwarm: riskList.filter((item) => item?.category === "TORRENT_SWARM_SLOW"),
    lan: riskList.filter((item) => item?.category === "LAN_BOTTLENECK"),
    highBitrate: riskList.filter((item) => item?.category === "HIGH_BITRATE_REMUX")
  };

  const diag = lastDiagnosis || lastTorrentStat?.diagnosis || null;
  const report = {
    generatedAt: new Date().toISOString(),
    config: settingsSnapshot,
    activeSession: activeSession
      ? {
          deviceId: activeSession.phone?.deviceId || "",
          deviceName: activeSession.phone?.name || "",
          ip: activeSession.phone?.lastIp || "",
          port: activeSession.phone?.port || 8765,
          sessionId: activeSession.sessionId || "",
          infoHash: activeSession.infoHash || "",
          fileIdx: activeSession.fileIdx ?? -1,
          playbackUrl: redactSensitiveData(activeSession.playbackUrl || ""),
          startedAt: activeSession.startedAt || 0,
          lastStatus: activeSession.lastStatus || null
        }
      : null,
    discovery: lastDiscovery
      ? {
          scannedSubnet: lastDiscovery.scannedSubnet || null,
          elapsedMs: lastDiscovery.elapsedMs ?? 0,
          onlineCount: Array.isArray(lastDiscovery.online) ? lastDiscovery.online.length : 0,
          selectedDeviceId: lastDiscovery.selected?.deviceId || null,
          selectedDeviceName: lastDiscovery.selected?.name || null,
          diagnostics: lastDiscovery.diagnostics || null
        }
      : null,
    phoneStatus: lastPhoneStatus || null,
    streamHealth: lastTorrentStat
      ? {
          runwaySec: lastTorrentStat.runwaySec ?? 0,
          predictedStallSec: lastTorrentStat.predictedStallSec ?? -1,
          headOfLineBlocked: Boolean(lastTorrentStat.headOfLineBlocked),
          contiguousAheadBytes: lastTorrentStat.contiguousAheadBytes ?? 0,
          upstreamWaitAvgMs: lastTorrentStat.upstreamWaitAvgMs ?? 0,
          downstreamWaitAvgMs: lastTorrentStat.downstreamWaitAvgMs ?? 0,
          ttfbMs: lastTorrentStat.ttfbMs ?? 0
        }
      : null,
    rootCauseDiagnosis: diag
      ? {
          cause: diag.cause || "HEALTHY",
          confidencePct: Number(diag.confidencePct) || 0,
          detail: diag.detail || "",
          recommendation: diag.recommendation || ""
        }
      : null,
    lanSpeedTest: lastLanTest
      ? {
          rttMs: lastLanTest.rttMs ?? null,
          downloadMbps: lastLanTest.downloadMbps ?? null,
          bytesTransferred: lastLanTest.bytesTransferred ?? 0,
          durationMs: lastLanTest.durationMs ?? 0,
          readiness: lastLanTest.readiness || "UNKNOWN",
          testedAt: lastLanTest.testedAt || 0
        }
      : null,
    risks: categorizedRisks
  };

  return redactSensitiveData(report);
}

export function formatDiagnosticText(report = {}) {
  const safe = redactSensitiveData(report || {});
  const lines = [];
  lines.push("Nuvio Relay Diagnostics v2");
  lines.push(`Generated: ${safe.generatedAt || "unknown"}`);
  lines.push("");

  if (safe.config) {
    lines.push("[Configuration]");
    lines.push(`Engine Mode: ${safe.config.engineMode}`);
    lines.push(`EngineFS Fallback: ${safe.config.allowEngineFsFallback ? "On" : "Off"}`);
    lines.push(`Auto Failover: ${safe.config.autoFailoverEnabled ? "On" : "Off"}`);
    lines.push(`Auto Compatible Audio: ${safe.config.autoSelectCompatibleAudio ? "On" : "Off"}`);
    lines.push(`Codec Warnings: ${safe.config.codecWarningsEnabled ? "On" : "Off"}`);
    lines.push(`Paired Phones: ${safe.config.pairedPhones?.length || 0}`);
    lines.push("");
  }

  if (safe.rootCauseDiagnosis) {
    lines.push("[Root Cause Diagnosis]");
    lines.push(`Cause: ${safe.rootCauseDiagnosis.cause} (${safe.rootCauseDiagnosis.confidencePct}%)`);
    if (safe.rootCauseDiagnosis.detail) lines.push(`Detail: ${safe.rootCauseDiagnosis.detail}`);
    if (safe.rootCauseDiagnosis.recommendation) lines.push(`Action: ${safe.rootCauseDiagnosis.recommendation}`);
    lines.push("");
  }

  lines.push("[Active Session]");
  if (safe.activeSession) {
    lines.push(`Phone: ${safe.activeSession.deviceName || safe.activeSession.deviceId} (${safe.activeSession.ip}:${safe.activeSession.port})`);
    lines.push(`Torrent: ${safe.activeSession.infoHash} (file ${safe.activeSession.fileIdx})`);
    lines.push(`URL: ${safe.activeSession.playbackUrl}`);
  } else {
    lines.push("No active relay session.");
  }
  lines.push("");

  if (safe.streamHealth) {
    lines.push("[Stream Health]");
    lines.push(`Runway: ${safe.streamHealth.runwaySec}s | Stall ETA: ${safe.streamHealth.predictedStallSec}s | HoL Blocked: ${safe.streamHealth.headOfLineBlocked ? "Yes" : "No"}`);
    lines.push(`Proxy Wait: upstream ${safe.streamHealth.upstreamWaitAvgMs}ms, downstream ${safe.streamHealth.downstreamWaitAvgMs}ms, TTFB ${safe.streamHealth.ttfbMs}ms`);
    lines.push("");
  }

  lines.push("[LAN Speed Test]");
  if (safe.lanSpeedTest) {
    lines.push(`Throughput: ${safe.lanSpeedTest.downloadMbps} Mbps`);
    lines.push(`RTT: ${safe.lanSpeedTest.rttMs} ms`);
    lines.push(`Readiness: ${safe.lanSpeedTest.readiness}`);
  } else {
    lines.push("Not run yet.");
  }
  lines.push("");

  lines.push("[Discovery]");
  if (safe.discovery) {
    lines.push(`Selected: ${safe.discovery.selectedDeviceName || "None"}`);
    lines.push(`Online Paired Phones: ${safe.discovery.onlineCount}`);
    lines.push(`Scanned Subnet: ${safe.discovery.scannedSubnet || "Last-known IP only"}`);
    lines.push(`Elapsed: ${safe.discovery.elapsedMs} ms`);
    if (safe.discovery.diagnostics) {
      const d = safe.discovery.diagnostics;
      lines.push(`TV Network: ${d.tvIp || "unknown"} (/${d.prefixLength || 24}, gw ${d.gateway || "unknown"})`);
      lines.push(`Reason: ${d.reason} | UDP: ${d.udpFound ?? 0} | L1: ${d.layer1Matched ?? 0} | L2: ${d.layer2Scanned ?? 0}`);
    }
  } else {
    lines.push("No discovery run yet.");
  }
  lines.push("");

  lines.push("[Separated Risks]");
  const risks = safe.risks || {};
  lines.push(`Codec/AVPlay: ${(risks.codec || []).length ? risks.codec.map((r) => r.title).join("; ") : "OK"}`);
  lines.push(`Torrent Swarm: ${(risks.torrentSwarm || []).length ? risks.torrentSwarm.map((r) => r.title).join("; ") : "OK"}`);
  lines.push(`Phone ↔ TV LAN: ${(risks.lan || []).length ? risks.lan.map((r) => r.title).join("; ") : "OK"}`);
  lines.push(`Bitrate Advisory: ${(risks.highBitrate || []).length ? risks.highBitrate.map((r) => r.title).join("; ") : "None"}`);

  return redactSensitiveData(lines.join("\n"));
}
