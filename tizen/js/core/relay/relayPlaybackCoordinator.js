import { findReadyPairedPhone, getLastDiscovery } from "./relayDiscovery.js";
import { RelayPerformanceStore } from "./relayPerformanceStore.js";
import {
  buildBaseUrl,
  DEFAULT_RELAY_PORT,
  dropTorrent,
  getStatus,
  getTorrentStat,
  pingPhone,
  prepareTorrent
} from "./relayProtocol.js";
import { RelaySettingsStore } from "./relaySettingsStore.js";

const STANDBY_PING_INTERVAL_MS = 45000;
const PREWARM_AUTO_DROP_MS = 25000;
const MANUAL_STALL_DEBOUNCE_MS = 15000;

function parseOptionalInt(value, { min = -Infinity, fallback = null } = {}) {
  if (value === null || value === undefined || typeof value === "boolean") {
    return fallback;
  }
  const str = String(value).trim();
  if (!str) {
    return fallback;
  }
  const num = Number(str);
  if (!Number.isFinite(num) || !Number.isInteger(num) || num < min) {
    return fallback;
  }
  return num;
}

function isCriticalThermalState(thermalStatus = "") {
  const thermal = String(thermalStatus || "").trim().toUpperCase();
  return thermal === "CRITICAL" || thermal === "EMERGENCY" || thermal === "SHUTDOWN";
}

function generateSessionId() {
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
    try {
      return `sess-${globalThis.crypto.randomUUID().slice(0, 12)}`;
    } catch (_) {}
  }
  return `sess-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

function normalizeInfoHash(value = "") {
  const hash = String(value || "")
    .trim()
    .toLowerCase();
  return /^[0-9a-f]{40}$/.test(hash) ? hash : "";
}

function extractInfoHashFromMagnet(value = "") {
  const raw = String(value || "").trim();
  if (!raw.toLowerCase().startsWith("magnet:?")) {
    return "";
  }
  const match = raw.match(/xt=urn:btih:([0-9a-f]{40})/i);
  return match ? normalizeInfoHash(match[1]) : "";
}

function getInfoHash(stream = {}) {
  const direct =
    stream.infoHash ||
    stream.raw?.infoHash ||
    stream.clientResolve?.infoHash ||
    stream.raw?.clientResolve?.infoHash ||
    stream.tizenP2p?.infoHash ||
    stream.raw?.tizenP2p?.infoHash;
  return (
    normalizeInfoHash(direct) ||
    extractInfoHashFromMagnet(stream.magnetUri || stream.torrentMagnetUri || stream.url || stream.raw?.url || "")
  );
}

function getMagnetUri(stream = {}) {
  const candidates = [
    stream.torrentMagnetUri,
    stream.magnetUri,
    stream.url,
    stream.externalUrl,
    stream.clientResolve?.magnetUri,
    stream.tizenP2p?.magnetUri,
    stream.raw?.torrentMagnetUri,
    stream.raw?.magnetUri,
    stream.raw?.url,
    stream.raw?.externalUrl,
    stream.raw?.clientResolve?.magnetUri,
    stream.raw?.tizenP2p?.magnetUri
  ];
  return (
    candidates.find((value) =>
      String(value || "")
        .trim()
        .toLowerCase()
        .startsWith("magnet:?")
    ) || ""
  );
}

function normalizeTracker(value) {
  return String(value || "")
    .trim()
    .replace(/^tracker:/i, "")
    .trim();
}

function getTrackers(stream = {}, magnetUri = "") {
  const result = [];
  const seen = new Set();
  const add = (entry) => {
    const clean = normalizeTracker(entry);
    const key = clean.toLowerCase();
    if (clean && !seen.has(key)) {
      seen.add(key);
      result.push(clean);
    }
  };
  if (magnetUri && magnetUri.toLowerCase().startsWith("magnet:?")) {
    try {
      const params = new URLSearchParams(magnetUri.slice(magnetUri.indexOf("?") + 1));
      params.getAll("tr").forEach(add);
    } catch (_) {}
  }
  const lists = [
    stream.sources,
    stream.announce,
    stream.trackers,
    stream.clientResolve?.sources,
    stream.tizenP2p?.trackers,
    stream.raw?.sources,
    stream.raw?.announce,
    stream.raw?.trackers,
    stream.raw?.tizenP2p?.trackers
  ];
  lists.forEach((list) => {
    (Array.isArray(list) ? list : []).forEach(add);
  });
  return result;
}

function getHintFilename(stream = {}) {
  return String(
    stream.behaviorHints?.filename ||
      stream.raw?.behaviorHints?.filename ||
      stream.tizenP2p?.hintFilename ||
      stream.raw?.tizenP2p?.hintFilename ||
      stream.filename ||
      stream.fileName ||
      ""
  ).trim();
}

function parseBaseUrlFromStreamUrl(streamUrl, phone) {
  try {
    const parsed = new URL(String(streamUrl || "").trim());
    return `${parsed.protocol}//${parsed.host}`;
  } catch (_) {
    return `http://${phone.lastIp}:${phone.port || 8765}`;
  }
}

export function isDirectHttpOrHlsStream(stream = {}) {
  if (!stream || typeof stream !== "object") {
    return false;
  }
  if (stream.tizenP2p?.baseUrlKind === "nuvio-relay" || stream.raw?.tizenP2p?.baseUrlKind === "nuvio-relay") {
    return false;
  }
  const url = String(stream.url || stream.externalUrl || "").trim();
  if (!url || /^magnet:/i.test(url)) {
    return false;
  }
  return /^https?:\/\//i.test(url);
}

export function isTorrentStream(stream = {}) {
  if (!stream || typeof stream !== "object") {
    return false;
  }
  return Boolean(getInfoHash(stream) || getMagnetUri(stream));
}

function extractStreamToken(streamUrl = "") {
  const match = String(streamUrl || "").match(/\/stream\/([^/?#\s]+)/i);
  return match ? match[1] : "";
}

function resolveAbsoluteStreamUrl(rawUrl = "", phone = {}) {
  const value = String(rawUrl || "").trim();
  if (!value) {
    return "";
  }
  if (/^https?:\/\//i.test(value)) {
    return value;
  }
  const host = String(phone?.lastIp || phone?.ip || "").trim();
  const port = Number(phone?.port) > 0 ? Number(phone.port) : 8765;
  if (!host) {
    return value;
  }
  const path = value.startsWith("/") ? value : `/${value}`;
  return `http://${host}:${port}${path}`;
}

function buildRelayResolvedStream(stream, phone, prepared, infoHash, fallbackFileIdx, sessionId = "", meta = {}) {
  const playbackUrl = resolveAbsoluteStreamUrl(prepared?.streamUrl || prepared?.playbackUrl || "", phone);
  const resolvedFileIdx = parseOptionalInt(prepared?.fileIdx, {
    min: 0,
    fallback: parseOptionalInt(fallbackFileIdx, { min: 0, fallback: 0 })
  });
  const baseUrl = parseBaseUrlFromStreamUrl(playbackUrl, phone);
  const mimeType =
    prepared?.mimeType ||
    stream.mimeType ||
    stream.raw?.mimeType ||
    stream.sourceType ||
    stream.raw?.type ||
    "video/x-matroska";
  const fileSizeBytes = Number(prepared?.fileSizeBytes ?? prepared?.size ?? stream.fileSizeBytes ?? 0) || 0;
  const audioProbe = prepared?.audioProbe || prepared?.mediaProbe || null;
  const preparedFilename = String(prepared?.filename || prepared?.fileName || "").trim();
  const originalFilename = String(
    stream.behaviorHints?.filename || stream.raw?.behaviorHints?.filename || meta.hintFilename || getHintFilename(stream) || ""
  ).trim();
  const isGenericPreparedFilename =
    !preparedFilename ||
    /^video\.[a-z0-9]{2,5}$/i.test(preparedFilename) ||
    prepared?.metadataReady === false;
  const hasHdrHint = (value) => /\b(hdr(?:10(?:\+|plus)?)?|dv|dovi|dolby[ ._-]?vision|hlg|2160p|4k)\b/i.test(String(value || ""));
  const filename =
    originalFilename && (isGenericPreparedFilename || (hasHdrHint(originalFilename) && !hasHdrHint(preparedFilename)))
      ? originalFilename
      : preparedFilename || originalFilename;
  const resolvedSessionId = String(prepared?.sessionId || sessionId || "").trim();
  const resolvedFileId = preparedFileId(prepared);
  const season = parseOptionalInt(meta.season ?? stream.tizenP2p?.season ?? stream.raw?.tizenP2p?.season, { min: 0, fallback: null });
  const episode = parseOptionalInt(meta.episode ?? stream.tizenP2p?.episode ?? stream.raw?.tizenP2p?.episode, { min: 1, fallback: null });
  const hintFilename = String(meta.hintFilename || stream.tizenP2p?.hintFilename || getHintFilename(stream) || "").trim();
  const magnetUri = String(meta.magnetUri || stream.tizenP2p?.magnetUri || getMagnetUri(stream) || "").trim();
  const trackers = Array.isArray(meta.trackers) && meta.trackers.length
    ? [...meta.trackers]
    : getTrackers(stream, magnetUri);

  const tizenP2p = {
    kind: "tizen-streaming-server",
    baseUrlKind: "nuvio-relay",
    baseUrl,
    infoHash,
    fileIdx: resolvedFileIdx,
    ...(resolvedFileId > 0 ? { fileId: resolvedFileId } : {}),
    ...(season !== null ? { season } : {}),
    ...(episode !== null ? { episode } : {}),
    ...(hintFilename ? { hintFilename } : {}),
    ...(magnetUri ? { magnetUri } : {}),
    ...(trackers.length ? { trackers } : {}),
    playbackUrl,
    relayDeviceId: phone.deviceId,
    relayDeviceName: phone.name || "Android Phone",
    sessionId: resolvedSessionId,
    fileSizeBytes,
    estimatedBitrateMbps: Number(prepared?.estimatedBitrateMbps) || 0,
    bitrateSource: String(prepared?.bitrateSource || ""),
    audioProbe,
    mimeType
  };

  const behaviorHints = {
    ...(stream.raw?.behaviorHints || {}),
    ...(stream.behaviorHints || {}),
    filename: filename || stream.behaviorHints?.filename || stream.raw?.behaviorHints?.filename || null
  };

  return {
    ...stream,
    infoHash,
    fileIdx: resolvedFileIdx,
    url: playbackUrl,
    externalUrl: null,
    fileSizeBytes: fileSizeBytes || stream.fileSizeBytes || 0,
    estimatedBitrateMbps: Number(prepared?.estimatedBitrateMbps) || stream.estimatedBitrateMbps || 0,
    durationSeconds: Number(audioProbe?.durationSeconds) || stream.durationSeconds || 0,
    mimeType,
    sourceType: mimeType,
    tizenP2p,
    behaviorHints,
    raw: {
      ...(stream.raw || stream),
      tizenP2p,
      mimeType,
      sourceType: mimeType,
      type: mimeType,
      behaviorHints
    }
  };
}

function preparedFileId(prepared) {
  for (const value of [prepared?.torrServerFileId, prepared?.fileId, prepared?.activeFileId]) {
    const id = parseOptionalInt(value, { min: 1 });
    if (id !== null) return id;
  }
  return -1;
}

function eligiblePhone(phone, excluded = "") {
  return Boolean(phone?.deviceId && phone.deviceId !== excluded && phone.engineReady !== false &&
    !isCriticalThermalState(phone.thermalStatus) && !isCriticalThermalState(phone.status?.thermalStatus));
}

export function createRelayPlaybackCoordinator() {
  let activeSession = null;
  let intent = 0;

  function resetStandby() {
    standbyPhone = null;
    lastStandbyPingAt = 0;
    prewarmInFlight = null;
  }

  function staleRequest(operation, phone, hash, sessionId, deps) {
    if (operation === intent) return false;
    // Never drop by hash alone. A newer prepare may own another episode on this phone.
    if (sessionId && sessionId !== activeSession?.sessionId) {
      const drop = deps.dropTorrent || dropTorrent;
      void drop(phone, hash, { sessionId, fetchImpl: deps.fetchImpl }).catch(() => null);
    }
    return true;
  }
  let lastLanSpeedResult = null;
  let lastPhoneStatus = null;
  let lastTorrentStat = null;
  let lastPlaybackRisks = [];
  let standbyPhone = null;
  let lastStandbyPingAt = 0;
  let prewarmedState = null;
  let prewarmCleanupTimer = null;
  let prewarmInFlight = null;
  let prewarmGeneration = 0;
  let lastThermalRecordedKey = "";
  let lastStallRecordedKey = "";
  let lastManualStallAt = 0;
  let lastManualStallKey = "";

  function resetSessionTelemetry() {
    resetStandby();
    lastPhoneStatus = null;
    lastTorrentStat = null;
    lastPlaybackRisks = [];
    lastThermalRecordedKey = "";
    lastStallRecordedKey = "";
    lastManualStallAt = 0;
    lastManualStallKey = "";
  }

  function clearPrewarmState({ drop = false, fetchImpl } = {}) {
    prewarmGeneration += 1;
    if (prewarmCleanupTimer) {
      clearTimeout(prewarmCleanupTimer);
      prewarmCleanupTimer = null;
    }
    if (drop && prewarmedState?.phone && prewarmedState?.infoHash) {
      dropTorrent(prewarmedState.phone, prewarmedState.infoHash, {
        sessionId: prewarmedState.sessionId,
        fetchImpl
      }).catch(() => null);
    }
    prewarmedState = null;
  }

  async function isPhoneHealthy(phone, { pingImpl = pingPhone, statusImpl = getStatus, fetchImpl } = {}) {
    const owner = activeSession;
    if (!phone || !phone.lastIp) {
      return false;
    }
    try {
      const ping = await pingImpl(phone.lastIp, phone.port || 8765, { timeoutMs: 1500, fetchImpl });
      if (!ping) {
        return false;
      }
      if (ping.deviceId && phone.deviceId && String(ping.deviceId) !== String(phone.deviceId)) {
        return false;
      }
      // Bug #4 fix: a phone whose engine is not ready must never be treated as healthy.
      if (ping.engineReady === false || isCriticalThermalState(ping.thermalStatus)) {
        return false;
      }
      if (phone.token && typeof statusImpl === "function") {
        try {
          const status = await statusImpl(phone, { timeoutMs: 2000, fetchImpl });
          if (owner && owner === activeSession && owner.phone?.deviceId === phone.deviceId) {
            lastPhoneStatus = status;
            activeSession.lastStatus = status;
          }
          if (status && (status.engineReady === false || isCriticalThermalState(status.thermalStatus))) {
            return false;
          }
        } catch (_) {
          // Ping succeeded; transient status timeout shouldn't forcibly drop an active stream.
        }
      }
      return true;
    } catch (_) {
      return false;
    }
  }

  async function verifyPhoneDisconnected(phone, deps) {
    const firstOk = await isPhoneHealthy(phone, deps);
    if (firstOk) return false;
    const secondOk = await isPhoneHealthy(phone, deps);
    return !secondOk;
  }

  async function maybeCheckStandby(deps = {}) {
    const store = deps.store || RelaySettingsStore;
    const settings = store && typeof store.get === "function" ? store.get() : {};
    // Bug #14 fix: never ping standby phones when auto failover is disabled.
    if (!settings?.autoFailoverEnabled) {
      resetStandby();
      clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
      return null;
    }
    const owner = activeSession;
    const now = Date.now();
    if (now - lastStandbyPingAt < STANDBY_PING_INTERVAL_MS) {
      return standbyPhone;
    }
    lastStandbyPingAt = now;
    const excludeId = activeSession?.phone?.deviceId || "";
    const backups = (settings.pairedPhones || []).filter((p) => p.deviceId && p.deviceId !== excludeId && p.lastIp);
    if (!backups.length) {
      standbyPhone = null;
      return null;
    }
    const pingImpl = deps.pingPhone || pingPhone;
    for (const candidate of backups) {
      try {
        const ping = await pingImpl(candidate.lastIp, candidate.port || DEFAULT_RELAY_PORT, {
          timeoutMs: 900,
          fetchImpl: deps.fetchImpl
        });
        if (owner !== activeSession) return null;
        // Bug #21 fix: never select an already-overheating standby phone.
        if (
          ping?.deviceId === candidate.deviceId &&
          ping.engineReady !== false &&
          !isCriticalThermalState(ping.thermalStatus)
        ) {
          standbyPhone = {
            ...candidate,
            latencyMs: Number(ping.latencyMs) || 0,
            thermalStatus: String(ping.thermalStatus || "OK"),
            engineReady: true
          };
          return standbyPhone;
        }
      } catch (_) {}
    }
    if (owner === activeSession) standbyPhone = null;
    return null;
  }

  async function maybePrewarmBackup(stat, deps = {}) {
    const store = deps.store || RelaySettingsStore;
    const settings = store && typeof store.get === "function" ? store.get() : {};
    // Bug #14 fix: never prewarm backup phone when auto failover is disabled.
    if (!settings?.autoFailoverEnabled) {
      return false;
    }
    // Bug #15 fix: prevent concurrent duplicate prewarm requests.
    if (!activeSession || !eligiblePhone(standbyPhone, activeSession.phone.deviceId) || prewarmedState || prewarmInFlight) {
      return false;
    }
    const thermalFromStat = String(stat?.thermalStatus || "").toUpperCase();
    const thermalFromStatus = String(activeSession.lastStatus?.thermalStatus || "").toUpperCase();
    const isThermalDiagCritical =
      stat?.diagnosis?.cause === "PHONE_THERMAL_THROTTLE" &&
      String(stat?.diagnosis?.severity || "").toLowerCase() === "critical";
    // Bug #21 fix: check thermalStatus from both status and torrent stat, plus critical diagnosis.
    const criticalThermal =
      isCriticalThermalState(thermalFromStat) ||
      isCriticalThermalState(thermalFromStatus) ||
      isThermalDiagCritical;
    const imminentStallZeroPeers =
      Number(stat?.predictedStallSec) >= 0 &&
      Number(stat?.predictedStallSec) <= 8 &&
      Number(stat?.activePeers) === 0;
    const severe = thermalFromStat === "SEVERE" || thermalFromStatus === "SEVERE";
    const fallingBehind = stat?.runwayMeasured && stat?.predictedStallSec >= 0 &&
      stat.predictedStallSec <= 8 && stat.runwaySec < 6 && stat.headOfLineBlocked;
    if (!criticalThermal && !severe && !imminentStallZeroPeers && !fallingBehind) {
      return false;
    }

    const prepareImpl = deps.prepareTorrent || prepareTorrent;
    const sessionId = generateSessionId();
    // Bug #5 & #6 fix: snapshot target session identity and episode metadata before awaiting.
    const gen = prewarmGeneration;
    const targetHash = activeSession.infoHash;
    const targetFileIdx = activeSession.fileIdx;
    const targetSessionId = activeSession.sessionId;
    const targetStandby = { ...standbyPhone };
    const season = activeSession.season ?? null;
    const episode = activeSession.episode ?? null;
    const hintFilename = activeSession.hintFilename || "";
    const magnetUri = activeSession.magnetUri || "";
    const trackers = Array.isArray(activeSession.trackers) ? [...activeSession.trackers] : [];
    const title = activeSession.title || "";

    const task = (async () => {
      try {
        const prepared = await prepareImpl(
          targetStandby,
          {
            infoHash: targetHash,
            playbackFraction: activeSession.playbackFraction ?? null,
            magnetUri,
            trackers,
            fileIdx: targetFileIdx,
            season,
            episode,
            hintFilename,
            title,
            sessionId,
            preload: true
          },
          { timeoutMs: 18000, fetchImpl: deps.fetchImpl }
        );
        const stillCurrent =
          gen === prewarmGeneration && store.get()?.autoFailoverEnabled &&
          activeSession &&
          activeSession.infoHash === targetHash &&
          activeSession.fileIdx === targetFileIdx &&
          activeSession.sessionId === targetSessionId;
        if (!stillCurrent) {
          // Bug #5 fix: session changed while prewarm was in flight — drop stale prewarm immediately.
          dropTorrent(targetStandby, targetHash, {
            sessionId,
            fetchImpl: deps.fetchImpl
          }).catch(() => null);
          return false;
        }
        if (prepared?.streamUrl) {
          prewarmedState = {
            phone: targetStandby,
            infoHash: targetHash,
            fileIdx: targetFileIdx,
            sessionId,
            prepared,
            createdAt: Date.now()
          };
          prewarmCleanupTimer = setTimeout(() => {
            clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
          }, PREWARM_AUTO_DROP_MS);
          return true;
        }
      } catch (_) {}
      return false;
    })();

    prewarmInFlight = task;
    try {
      return await task;
    } finally {
      if (prewarmInFlight === task) {
        prewarmInFlight = null;
      }
    }
  }

  return {
    isTorrentStream,
    isDirectHttpOrHlsStream,

    updatePlaybackPosition(url, position, duration) {
      if (!activeSession || url !== activeSession.playbackUrl) return;
      activeSession.playbackFraction = Number.isFinite(duration) && duration > 0 &&
        Number.isFinite(position) && position > 0 && position < duration ? position / duration : null;
    },

    getActiveSession() {
      return activeSession ? { ...activeSession, phone: { ...activeSession.phone } } : null;
    },

    getStandbyPhone() {
      return standbyPhone ? { ...standbyPhone } : null;
    },

    clearActiveSession() {
      intent += 1;
      activeSession = null;
      resetSessionTelemetry();
      clearPrewarmState({ drop: false });
    },

    recordLanSpeedResult(result) {
      lastLanSpeedResult = result ? { ...result } : null;
      return lastLanSpeedResult;
    },

    getLastLanSpeedResult() {
      return lastLanSpeedResult ? { ...lastLanSpeedResult } : null;
    },

    recordPlaybackRisks(risks) {
      lastPlaybackRisks = Array.isArray(risks) ? risks.map((entry) => ({ ...entry })) : [];
      return lastPlaybackRisks.map((entry) => ({ ...entry }));
    },

    getLastPlaybackRisks() {
      return lastPlaybackRisks.map((entry) => ({ ...entry }));
    },

    getLastPhoneStatus() {
      return activeSession?.lastStatus || lastPhoneStatus;
    },

    getLastTorrentStat() {
      return lastTorrentStat ? { ...lastTorrentStat } : null;
    },

    getLastDiscovery() {
      return getLastDiscovery();
    },

    recordPlaybackStall(streamOrDeviceId = "", { perfStore = RelayPerformanceStore } = {}) {
      const deviceId =
        typeof streamOrDeviceId === "string"
          ? streamOrDeviceId.trim()
          : String(
              streamOrDeviceId?.tizenP2p?.relayDeviceId ||
                streamOrDeviceId?.raw?.tizenP2p?.relayDeviceId ||
                activeSession?.phone?.deviceId ||
                ""
            ).trim();
      if (!deviceId || !perfStore || typeof perfStore.recordStall !== "function") {
        return false;
      }
      const now = Date.now();
      const key = `${deviceId}:${activeSession?.sessionId || "none"}`;
      if (lastManualStallKey === key && now - lastManualStallAt < MANUAL_STALL_DEBOUNCE_MS) {
        return false;
      }
      lastManualStallKey = key;
      lastManualStallAt = now;
      perfStore.recordStall(deviceId);
      return true;
    },

    async getActiveTorrentStat({ timeoutMs = 3000, fetchImpl, getTorrentStatImpl = getTorrentStat, pingImpl = pingPhone, prepareImpl = prepareTorrent, store = RelaySettingsStore, perfStore = RelayPerformanceStore } = {}) {
      if (!activeSession?.phone || !activeSession?.infoHash) {
        return null;
      }
      const sessionSnapshot = activeSession;
      try {
        const stat = await getTorrentStatImpl(sessionSnapshot.phone, sessionSnapshot.infoHash, {
          timeoutMs,
          fileId: sessionSnapshot.activeFileId > 0 ? sessionSnapshot.activeFileId : -1,
          fetchImpl
        });
        if (!stat || typeof stat !== "object") {
          return null;
        }
        // Bug #13 fix: discard late stat responses after switching movies or episodes.
        if (
          activeSession !== sessionSnapshot ||
          activeSession.sessionId !== sessionSnapshot.sessionId ||
          activeSession.infoHash !== sessionSnapshot.infoHash ||
          activeSession.fileIdx !== sessionSnapshot.fileIdx
        ) {
          return null;
        }
        const preloadedBytes = Number(stat.preloadedBytes ?? 0) || 0;
        const preloadSize = Number(stat.preloadSize ?? stat.preloadSizeBytes ?? 0) || 0;
        const thermalStatus = String(stat.thermalStatus || "").trim();
        const activeFileId = parseOptionalInt(stat.activeFileId ?? stat.fileId, { min: 1, fallback: -1 });
        if (activeFileId > 0) {
          activeSession.activeFileId = activeFileId;
        }
        if (thermalStatus) {
          activeSession.lastStatus = {
            ...(activeSession.lastStatus || {}),
            thermalStatus
          };
        }
        const mapped = {
          infoHash: sessionSnapshot.infoHash,
          fileIdx: sessionSnapshot.fileIdx,
          ...(activeFileId > 0 ? { activeFileId } : {}),
          ...(thermalStatus ? { thermalStatus } : {}),
          downloadSpeed: Number(stat.downloadBps ?? 0) || 0,
          uploadSpeed: Number(stat.uploadBps ?? 0) || 0,
          peers: Number(stat.activePeers ?? 0) || 0,
          seeds: Number(stat.connectedSeeders ?? 0) || 0,
          downloaded: preloadedBytes,
          streamProgress: preloadSize > 0 ? Math.min(1, preloadedBytes / preloadSize) : 0,
          activePeers: Number(stat.activePeers ?? 0) || 0,
          totalPeers: Number(stat.totalPeers ?? 0) || 0,
          cacheUsedBytes: Number(stat.cacheUsedBytes ?? 0) || 0,
          cacheCapacityBytes: Number(stat.cacheCapacityBytes ?? 0) || 0,
          contiguousAheadBytes: Number(stat.contiguousAheadBytes ?? 0) || 0,
          contiguousAheadPieces: Number(stat.contiguousAheadPieces ?? 0) || 0,
          sampledAt: Date.now(),
          runwayMeasured: stat.runwayMeasured === true,
          runwaySec: Number(stat.runwaySec ?? 0) || 0,
          predictedStallSec: stat.predictedStallSec != null && Number.isFinite(Number(stat.predictedStallSec)) ? Number(stat.predictedStallSec) : -1,
          headOfLineBlocked: Boolean(stat.headOfLineBlocked),
          wastedChunkRatio: Number(stat.wastedChunkRatio ?? 0) || 0,
          estimatedBitrateMbps: Number(stat.estimatedBitrateMbps ?? 0) || 0,
          upstreamWaitAvgMs: Number(stat.upstreamWaitAvgMs ?? 0) || 0,
          downstreamWaitAvgMs: Number(stat.downstreamWaitAvgMs ?? 0) || 0,
          ttfbMs: Number(stat.ttfbMs ?? 0) || 0,
          diagnosis: stat.diagnosis || null
        };
        lastTorrentStat = mapped;
        if (perfStore && typeof perfStore.recordDownloadSample === "function" && mapped.downloadSpeed > 0) {
          perfStore.recordDownloadSample(sessionSnapshot.phone.deviceId, (mapped.downloadSpeed * 8) / 1000000);
        }
        // Bug #25 fix: edge-trigger thermal event recording once per active thermal episode.
        const thermalActive =
          mapped.diagnosis?.cause === "PHONE_THERMAL_THROTTLE" ||
          isCriticalThermalState(mapped.thermalStatus);
        const thermalKey = `${sessionSnapshot.phone.deviceId}:${sessionSnapshot.sessionId}`;
        if (thermalActive && perfStore?.recordThermalEvent) {
          if (lastThermalRecordedKey !== thermalKey) {
            lastThermalRecordedKey = thermalKey;
            perfStore.recordThermalEvent(sessionSnapshot.phone.deviceId);
          }
        } else if (!thermalActive && lastThermalRecordedKey === thermalKey) {
          lastThermalRecordedKey = "";
        }
        // Bug #25 fix: edge-trigger stall recording on headOfLineBlocked transitions.
        const holKey = `${sessionSnapshot.phone.deviceId}:${sessionSnapshot.sessionId}:hol`;
        if (mapped.headOfLineBlocked && perfStore?.recordStall) {
          if (lastStallRecordedKey !== holKey) {
            lastStallRecordedKey = holKey;
            perfStore.recordStall(sessionSnapshot.phone.deviceId);
          }
        } else if (!mapped.headOfLineBlocked && lastStallRecordedKey === holKey) {
          lastStallRecordedKey = "";
        }
        // Lightweight background warm standby check + predictive pre-warm only on critical signals
        void maybeCheckStandby({ store, pingPhone: pingImpl, fetchImpl })
          .then(() => activeSession === sessionSnapshot && maybePrewarmBackup(mapped, { prepareTorrent: prepareImpl, fetchImpl, store }))
          .catch(() => null);
        return { ...mapped };
      } catch (_) {
        return null;
      }
    },

    dropOnPageExit(infoHash = "", { fetchImpl, store = RelaySettingsStore, relayDeviceId = "" } = {}) {
      const targetHash = normalizeInfoHash(infoHash || activeSession?.infoHash || "");
      if (!targetHash) {
        return false;
      }
      const settings = store && typeof store.get === "function" ? store.get() : null;
      const phones = Array.isArray(settings?.pairedPhones) ? settings.pairedPhones : [];
      const phone =
        (activeSession?.phone &&
        (!relayDeviceId || activeSession.phone.deviceId === relayDeviceId) &&
        (!activeSession.infoHash || activeSession.infoHash === targetHash)
          ? activeSession.phone
          : null) ||
        (relayDeviceId ? phones.find((entry) => entry.deviceId === relayDeviceId) : null) ||
        activeSession?.phone ||
        phones[0] ||
        null;
      if (!phone) {
        return false;
      }
      let baseUrl = "";
      try {
        baseUrl = buildBaseUrl(phone.lastIp || phone.ip || "", phone.port ?? DEFAULT_RELAY_PORT);
      } catch (_) {
        return false;
      }
      const headers = { "Content-Type": "application/json" };
      const token = String(phone.token || "").trim();
      if (token) {
        headers["X-Nuvio-Token"] = token;
      }
      const body = { hash: targetHash };
      // Bug #18 fix: never send a sessionId belonging to a different infoHash.
      if (activeSession?.sessionId && activeSession.infoHash === targetHash) {
        body.sessionId = activeSession.sessionId;
      }
      const url = `${baseUrl}/api/v1/torrents/drop`;
      const fetchOptions = {
        method: "POST",
        headers,
        body: JSON.stringify(body),
        keepalive: true
      };
      try {
        const promise =
          typeof fetchImpl === "function"
            ? fetchImpl(url, fetchOptions)
            : typeof globalThis.fetch === "function"
              ? globalThis.fetch(url, fetchOptions)
              : null;
        if (promise && typeof promise.catch === "function") {
          promise.catch(() => null);
        }
        return Boolean(promise);
      } catch (_) {
        return false;
      }
    },

    async resolveTorrentStream(stream = {}, context = {}, deps = {}) {
      const operation = ++intent;
      if (isDirectHttpOrHlsStream(stream)) {
        return { action: "passthrough", stream };
      }

      const store = deps.store || RelaySettingsStore;
      const perfStore = deps.perfStore || RelayPerformanceStore;
      const settings = store.get();
      if (settings.engineMode === "INTERNAL") {
        return { action: "use-internal" };
      }

      const infoHash = getInfoHash(stream);
      const magnetUri = getMagnetUri(stream);
      if (!infoHash && !magnetUri) {
        return { action: "fallback-internal", reason: "Not a torrent stream" };
      }

      const explicitFileIdx = parseOptionalInt(
        stream.fileIdx ?? stream.raw?.fileIdx ?? stream.clientResolve?.fileIdx ?? stream.raw?.clientResolve?.fileIdx,
        { min: 0, fallback: -1 }
      );
      const fileIdx = explicitFileIdx >= 0 ? explicitFileIdx : -1;
      const season = parseOptionalInt(context?.season, { min: 0, fallback: null });
      const episode = parseOptionalInt(context?.episode, { min: 1, fallback: null });
      const trackers = getTrackers(stream, magnetUri);
      const hintFilename = getHintFilename(stream);
      const title = String(context?.title || stream.title || stream.name || "").trim();

      const findPhoneImpl = deps.findReadyPairedPhone || findReadyPairedPhone;
      const prepareImpl = deps.prepareTorrent || prepareTorrent;
      const pingImpl = deps.pingPhone || pingPhone;
      const statusImpl = deps.getStatus || getStatus;
      const fetchImpl = deps.fetchImpl;
      const sleepImpl = deps.sleep || ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));

      // Bugs #5 & #13 fix: clear stale stats/risks/prewarm when switching to a different movie or episode.
      const switchingContent = Boolean(
        activeSession &&
          (activeSession.infoHash !== infoHash ||
            (fileIdx >= 0 && activeSession.fileIdx !== fileIdx) ||
            (season !== null && activeSession.season !== season) ||
            (episode !== null && activeSession.episode !== episode))
      );
      if (switchingContent) {
        resetSessionTelemetry();
        clearPrewarmState({ drop: true, fetchImpl });
      }

      const fallbackOrError = (reason) => {
        if (settings.engineMode === "AUTO" || (settings.engineMode === "EXTERNAL" && settings.allowEngineFsFallback)) {
          return { action: "fallback-internal", reason };
        }
        return { action: "error", detail: reason };
      };

      // Build ordered candidate list: keep active pinned phone first (anti-flap), then ranked online phones
      const candidatePhones = [];
      const seenIds = new Set();
      if (activeSession?.phone) {
        const pinnedHealthy = await isPhoneHealthy(activeSession.phone, { pingImpl, statusImpl, fetchImpl });
        if (operation !== intent) return { action: "error", detail: "Superseded playback request" };
        if (pinnedHealthy) {
          candidatePhones.push(activeSession.phone);
          seenIds.add(activeSession.phone.deviceId);
        }
      }

      let discoveredOnline = [];
      if (candidatePhones.length === 0) {
        const discovery = await findPhoneImpl({
          fetchImpl,
          store,
          perfStore,
          pingImpl,
          statusImpl
        });
        if (operation !== intent) return { action: "error", detail: "Superseded playback request" };
        discoveredOnline = Array.isArray(discovery?.online) && discovery.online.length
          ? discovery.online
          : (discovery?.selected ? [discovery.selected] : []);
        discoveredOnline.forEach((p) => {
          if (eligiblePhone(p) && !seenIds.has(p.deviceId)) {
            seenIds.add(p.deviceId);
            candidatePhones.push(p);
          }
        });
        if (candidatePhones[0]?.status) {
          lastPhoneStatus = candidatePhones[0].status;
        }
      }

      if (!candidatePhones.length) {
        return fallbackOrError("No paired Nuvio Relay phone is reachable on the local network");
      }

      const sessionId = generateSessionId();

      // Prepare-failure cascade: try ranked phones in order before giving up
      let lastErrorMsg = "Failed to prepare torrent on relay phone";
      let triedMore = false;
      for (let i = 0; i < candidatePhones.length; i += 1) {
        const selectedPhone = candidatePhones[i];
        const prepStart = Date.now();
        let retriedMetadata = false;
        while (true) {
          if (operation !== intent) return { action: "error", detail: "Superseded playback request" };
          try {
            const prepared = await prepareImpl(
              selectedPhone,
              {
                infoHash,
                magnetUri,
                trackers,
                fileIdx,
                season,
                episode,
                title,
                hintFilename,
                sessionId,
                preload: true
              },
              { fetchImpl }
            );

            if (staleRequest(operation, selectedPhone, infoHash, sessionId, deps)) {
              return { action: "error", detail: "Superseded playback request" };
            }
            const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
            if (!streamUrl) {
              lastErrorMsg = "Relay phone did not return a playback stream URL";
              if (perfStore?.recordPrepareResult) {
                perfStore.recordPrepareResult(selectedPhone.deviceId, { ok: false });
              }
              break;
            }

            if (perfStore?.recordPrepareResult) {
              perfStore.recordPrepareResult(selectedPhone.deviceId, {
                ok: true,
                startupMs: Math.max(1, Date.now() - prepStart),
                latencyMs: Number(selectedPhone.latencyMs) || 0
              });
            }

            const resolvedStream = buildRelayResolvedStream(stream, selectedPhone, prepared, infoHash, fileIdx, sessionId, {
              season,
              episode,
              hintFilename,
              magnetUri,
              trackers
            });
            const resolvedFileId = preparedFileId(prepared);
            resetSessionTelemetry();
            if (activeSession) {
              clearPrewarmState({ drop: true, fetchImpl });
            }
            activeSession = {
              phone: { ...selectedPhone },
              infoHash: resolvedStream.infoHash,
              fileIdx: resolvedStream.fileIdx,
              activeFileId: resolvedFileId,
              season,
              episode,
              hintFilename,
              magnetUri,
              trackers,
              title,
              sessionId: resolvedStream.tizenP2p.sessionId || sessionId,
              streamToken: extractStreamToken(resolvedStream.url),
              playbackUrl: resolvedStream.url,
              startedAt: Date.now(),
              lastStatus: selectedPhone.status || null
            };

            return {
              action: "resolved",
              stream: resolvedStream,
              phone: {
                deviceId: selectedPhone.deviceId,
                name: selectedPhone.name,
                lastIp: selectedPhone.lastIp,
                port: selectedPhone.port
              }
            };
          } catch (error) {
            if (operation !== intent) return { action: "error", detail: "Superseded playback request" };
            // Bug #8 fix: retry once when relay reports 503 METADATA_TIMEOUT before failing over.
            if (!retriedMetadata && error?.status === 503 && error?.serverCode === "METADATA_TIMEOUT") {
              retriedMetadata = true;
              const waitMs = Math.min(5000, Math.max(500, (Number(error.retryAfterSec) || 2) * 1000));
              await sleepImpl(waitMs);
              continue;
            }
            lastErrorMsg = error?.message || lastErrorMsg;
            if (perfStore?.recordPrepareResult) {
              perfStore.recordPrepareResult(selectedPhone.deviceId, { ok: false });
            }
            // If pinned phone failed prepare, discover backups once and keep cascading
            if (i === candidatePhones.length - 1 && !triedMore && candidatePhones.length === 1) {
              triedMore = true;
              try {
                const extra = await findPhoneImpl({
                  excludeDeviceIds: Array.from(seenIds),
                  fetchImpl,
                  store,
                  perfStore,
                  pingImpl,
                  statusImpl
                });
                if (operation !== intent) return { action: "error", detail: "Superseded playback request" };
                const more = Array.isArray(extra?.online) ? extra.online : (extra?.selected ? [extra.selected] : []);
                more.forEach((p) => {
                  if (eligiblePhone(p) && !seenIds.has(p.deviceId)) {
                    seenIds.add(p.deviceId);
                    candidatePhones.push(p);
                  }
                });
              } catch (_) {}
            }
            break;
          }
        }
      }

      return fallbackOrError(lastErrorMsg);
    },

    async tryFailoverOnDisconnect(streamCandidate = {}, currentSeconds = 0, deps = {}) {
      const store = deps.store || RelaySettingsStore;
      const perfStore = deps.perfStore || RelayPerformanceStore;
      const settings = store.get();
      if (!settings.autoFailoverEnabled) {
        return { status: "unavailable" };
      }

      const p2p = streamCandidate?.tizenP2p || streamCandidate?.raw?.tizenP2p || null;
      if (!p2p || p2p.baseUrlKind !== "nuvio-relay") {
        return { status: "unavailable" };
      }

      const pingImpl = deps.pingPhone || pingPhone;
      const statusImpl = deps.getStatus || getStatus;
      const findPhoneImpl = deps.findReadyPairedPhone || findReadyPairedPhone;
      const prepareImpl = deps.prepareTorrent || prepareTorrent;
      const fetchImpl = deps.fetchImpl;

      const currentDeviceId = String(p2p.relayDeviceId || activeSession?.phone?.deviceId || "").trim();
      if (activeSession && (activeSession.phone.deviceId !== currentDeviceId ||
          (p2p.sessionId && p2p.sessionId !== activeSession.sessionId) ||
          (p2p.infoHash && normalizeInfoHash(p2p.infoHash) !== activeSession.infoHash))) {
        return { status: "unavailable", reason: "superseded" };
      }
      const operation = ++intent;
      const currentPhone =
        activeSession?.phone?.deviceId === currentDeviceId
          ? activeSession.phone
          : (settings.pairedPhones || []).find((entry) => entry.deviceId === currentDeviceId) || null;
      const fromDeviceName = String(p2p.relayDeviceName || currentPhone?.name || "Primary phone").trim();

      // Double-probe verification to avoid flapping on a single dropped Wi-Fi packet
      if (currentPhone && !deps.skipHealthCheck) {
        const definitelyDisconnected = await verifyPhoneDisconnected(currentPhone, { pingImpl, statusImpl, fetchImpl });
        if (operation !== intent) return { status: "unavailable", reason: "superseded" };
        if (!definitelyDisconnected) {
          return { status: "unavailable", reason: "primary_still_healthy" };
        }
      }

      const infoHash = normalizeInfoHash(p2p.infoHash || getInfoHash(streamCandidate));
      const sameSessionHash = Boolean(activeSession && activeSession.infoHash === infoHash);
      const magnetUri = getMagnetUri(streamCandidate) || (sameSessionHash ? activeSession.magnetUri || "" : "");
      const trackers = getTrackers(streamCandidate, magnetUri);
      const finalTrackers = trackers.length ? trackers : (sameSessionHash && Array.isArray(activeSession.trackers) ? [...activeSession.trackers] : []);
      const fileIdx = parseOptionalInt(p2p.fileIdx, {
        min: 0,
        fallback: sameSessionHash ? parseOptionalInt(activeSession.fileIdx, { min: 0, fallback: -1 }) : -1
      });
      const season = parseOptionalInt(p2p.season ?? (sameSessionHash ? activeSession.season : null), { min: 0, fallback: null });
      const episode = parseOptionalInt(p2p.episode ?? (sameSessionHash ? activeSession.episode : null), { min: 1, fallback: null });
      const hintFilename = String(p2p.hintFilename || (sameSessionHash ? activeSession.hintFilename : "") || getHintFilename(streamCandidate) || "").trim();
      const title = String(streamCandidate.title || streamCandidate.name || (sameSessionHash ? activeSession.title : "") || "").trim();

      if (prewarmedState) {
        const warm = prewarmedState;
        let usable = eligiblePhone(warm.phone, currentDeviceId) &&
          settings.pairedPhones?.some((entry) => entry.deviceId === warm.phone.deviceId);
        if (usable) {
          try {
            const ping = await pingImpl(warm.phone.lastIp, warm.phone.port || DEFAULT_RELAY_PORT, { timeoutMs: 900, fetchImpl });
            usable = ping?.deviceId === warm.phone.deviceId && eligiblePhone(ping, currentDeviceId);
          } catch (_) {
            usable = false;
          }
        }
        if (operation !== intent) return { status: "unavailable", reason: "superseded" };
        if (!usable && prewarmedState === warm) clearPrewarmState({ drop: true, fetchImpl });
      }

      // Bugs #5 & #6 fix: reuse pre-warmed backup only when both infoHash and fileIdx match.
      if (
        prewarmedState?.phone &&
        prewarmedState.infoHash === infoHash &&
        (fileIdx < 0 || prewarmedState.fileIdx === fileIdx) &&
        prewarmedState.prepared?.streamUrl
      ) {
        const readyWarm = prewarmedState;
        clearPrewarmState({ drop: false });
        resetSessionTelemetry();
        const resolvedStream = buildRelayResolvedStream(streamCandidate, readyWarm.phone, readyWarm.prepared, infoHash, fileIdx, readyWarm.sessionId, {
          season,
          episode,
          hintFilename,
          magnetUri,
          trackers: finalTrackers
        });
        const resolvedFileId = preparedFileId(readyWarm.prepared);
        activeSession = {
          phone: { ...readyWarm.phone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
          activeFileId: resolvedFileId,
          season,
          episode,
          hintFilename,
          magnetUri,
          trackers: finalTrackers,
          title,
          sessionId: readyWarm.sessionId,
          streamToken: extractStreamToken(resolvedStream.url),
          playbackUrl: resolvedStream.url,
          startedAt: Date.now(),
          lastStatus: readyWarm.phone.status || null
        };
        return {
          status: "failover",
          prewarmed: true,
          stream: resolvedStream,
          resumeSeconds: Math.max(0, Number(currentSeconds) || 0),
          fromDeviceName,
          toDeviceName: String(readyWarm.phone.name || readyWarm.phone.deviceId)
        };
      }

      const discovery = await findPhoneImpl({
        excludeDeviceIds: currentDeviceId ? [currentDeviceId] : [],
        fetchImpl,
        store,
        perfStore,
        pingImpl,
        statusImpl
      });
      if (operation !== intent) return { status: "unavailable", reason: "superseded" };
      // Bug #17 fix: cascade through ALL ready backup phones instead of stopping at the first failure.
      const backups = [];
      const seenBackupIds = new Set();
      const rawCandidates = Array.isArray(discovery?.online) && discovery.online.length
        ? discovery.online
        : (discovery?.selected ? [discovery.selected] : []);
      if (eligiblePhone(discovery?.selected, currentDeviceId)) {
        seenBackupIds.add(discovery.selected.deviceId);
        backups.push(discovery.selected);
      }
      rawCandidates.forEach((p) => {
        if (eligiblePhone(p, currentDeviceId) && !seenBackupIds.has(p.deviceId)) {
          seenBackupIds.add(p.deviceId);
          backups.push(p);
        }
      });
      if (!backups.length) {
        return { status: "unavailable" };
      }

      for (const backupPhone of backups) {
        if (operation !== intent) return { status: "unavailable", reason: "superseded" };
        const sessionId = generateSessionId();
        try {
          const prepared = await prepareImpl(
            backupPhone,
            {
              infoHash,
              magnetUri,
              trackers: finalTrackers,
              fileIdx,
              season,
              episode,
              hintFilename,
              sessionId,
              title,
              preload: true
            },
            { fetchImpl }
          );
          if (staleRequest(operation, backupPhone, infoHash, sessionId, deps)) {
            return { status: "unavailable", reason: "superseded" };
          }
          const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
          if (!streamUrl) {
            if (perfStore?.recordPrepareResult) {
              perfStore.recordPrepareResult(backupPhone.deviceId, { ok: false });
            }
            continue;
          }

          clearPrewarmState({ drop: true, fetchImpl });
          resetSessionTelemetry();
          const resolvedStream = buildRelayResolvedStream(streamCandidate, backupPhone, prepared, infoHash, fileIdx, sessionId, {
            season,
            episode,
            hintFilename,
            magnetUri,
            trackers: finalTrackers
          });
          const resolvedFileId = preparedFileId(prepared);
          activeSession = {
            phone: { ...backupPhone },
            infoHash: resolvedStream.infoHash,
            fileIdx: resolvedStream.fileIdx,
            activeFileId: resolvedFileId,
            season,
            episode,
            hintFilename,
            magnetUri,
            trackers: finalTrackers,
            title,
            sessionId: resolvedStream.tizenP2p.sessionId || sessionId,
            streamToken: extractStreamToken(resolvedStream.url),
            playbackUrl: resolvedStream.url,
            startedAt: Date.now(),
            lastStatus: backupPhone.status || null
          };

          return {
            status: "failover",
            stream: resolvedStream,
            resumeSeconds: Math.max(0, Number(currentSeconds) || 0),
            fromDeviceName,
            toDeviceName: String(backupPhone.name || backupPhone.deviceId)
          };
        } catch (_) {
          if (operation !== intent) return { status: "unavailable", reason: "superseded" };
          if (perfStore?.recordPrepareResult) {
            perfStore.recordPrepareResult(backupPhone.deviceId, { ok: false });
          }
        }
      }

      return { status: "unavailable" };
    },

    async checkActivePhoneHealth(streamCandidate = {}, deps = {}) {
      const store = deps.store || RelaySettingsStore;
      const settings = store.get();
      const p2p = streamCandidate?.tizenP2p || streamCandidate?.raw?.tizenP2p || null;
      const currentDeviceId = String(p2p?.relayDeviceId || activeSession?.phone?.deviceId || "").trim();
      const currentPhone =
        activeSession?.phone?.deviceId === currentDeviceId
          ? activeSession.phone
          : (settings.pairedPhones || []).find((entry) => entry.deviceId === currentDeviceId) || activeSession?.phone || null;
      if (!currentPhone) {
        return false;
      }
      return isPhoneHealthy(currentPhone, {
        pingImpl: deps.pingPhone || pingPhone,
        statusImpl: deps.getStatus || getStatus,
        fetchImpl: deps.fetchImpl
      });
    },

    async reconnectSamePhone(streamCandidate = {}, currentSeconds = 0, deps = {}) {
      const store = deps.store || RelaySettingsStore;
      const settings = store.get();
      const p2p = streamCandidate?.tizenP2p || streamCandidate?.raw?.tizenP2p || null;
      if (!p2p || p2p.baseUrlKind !== "nuvio-relay") {
        return { status: "unavailable" };
      }
      const currentDeviceId = String(p2p.relayDeviceId || activeSession?.phone?.deviceId || "").trim();
      if (activeSession && (activeSession.phone.deviceId !== currentDeviceId ||
          (p2p.sessionId && p2p.sessionId !== activeSession.sessionId) ||
          (p2p.infoHash && normalizeInfoHash(p2p.infoHash) !== activeSession.infoHash))) {
        return { status: "unavailable", reason: "superseded" };
      }
      const operation = ++intent;
      const currentPhone =
        activeSession?.phone?.deviceId === currentDeviceId
          ? activeSession.phone
          : (settings.pairedPhones || []).find((entry) => entry.deviceId === currentDeviceId) || activeSession?.phone || null;
      if (!currentPhone) {
        return { status: "unavailable" };
      }
      const healthy = await isPhoneHealthy(currentPhone, {
        pingImpl: deps.pingPhone || pingPhone,
        statusImpl: deps.getStatus || getStatus,
        fetchImpl: deps.fetchImpl
      });
      if (operation !== intent) return { status: "unavailable", reason: "superseded" };
      if (!healthy) {
        return { status: "unavailable", reason: "phone_unhealthy" };
      }
      const infoHash = normalizeInfoHash(p2p.infoHash || getInfoHash(streamCandidate));
      const sameSessionHash = Boolean(activeSession && activeSession.infoHash === infoHash);
      const magnetUri = getMagnetUri(streamCandidate) || (sameSessionHash ? activeSession.magnetUri || "" : "");
      const trackers = getTrackers(streamCandidate, magnetUri);
      const finalTrackers = trackers.length ? trackers : (sameSessionHash && Array.isArray(activeSession.trackers) ? [...activeSession.trackers] : []);
      const fileIdx = parseOptionalInt(p2p.fileIdx, {
        min: 0,
        fallback: sameSessionHash ? parseOptionalInt(activeSession.fileIdx, { min: 0, fallback: -1 }) : -1
      });
      const season = parseOptionalInt(p2p.season ?? (sameSessionHash ? activeSession.season : null), { min: 0, fallback: null });
      const episode = parseOptionalInt(p2p.episode ?? (sameSessionHash ? activeSession.episode : null), { min: 1, fallback: null });
      const hintFilename = String(p2p.hintFilename || (sameSessionHash ? activeSession.hintFilename : "") || getHintFilename(streamCandidate) || "").trim();
      const title = String(streamCandidate.title || streamCandidate.name || (sameSessionHash ? activeSession.title : "") || "").trim();
      if (!infoHash && !magnetUri) {
        return { status: "unavailable" };
      }
      const prepareImpl = deps.prepareTorrent || prepareTorrent;
      const sessionId = generateSessionId();
      try {
        const prepared = await prepareImpl(
          currentPhone,
          {
            infoHash,
            magnetUri,
            trackers: finalTrackers,
            fileIdx,
            season,
            episode,
            hintFilename,
            sessionId,
            title,
            preload: true
          },
          { timeoutMs: 15000, fetchImpl: deps.fetchImpl }
        );
        if (staleRequest(operation, currentPhone, infoHash, sessionId, deps)) {
          return { status: "unavailable", reason: "superseded" };
        }
        clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
        resetSessionTelemetry();
        const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
        if (!streamUrl) {
          return { status: "unavailable" };
        }
        const resolvedStream = buildRelayResolvedStream(streamCandidate, currentPhone, prepared, infoHash, fileIdx, sessionId, {
          season,
          episode,
          hintFilename,
          magnetUri,
          trackers: finalTrackers
        });
        const resolvedFileId = preparedFileId(prepared);
        activeSession = {
          phone: { ...currentPhone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
          activeFileId: resolvedFileId,
          season,
          episode,
          hintFilename,
          magnetUri,
          trackers: finalTrackers,
          title,
          sessionId: resolvedStream.tizenP2p.sessionId || sessionId,
          streamToken: extractStreamToken(resolvedStream.url),
          playbackUrl: resolvedStream.url,
          startedAt: Date.now(),
          lastStatus: currentPhone.status || lastPhoneStatus || null
        };
        return {
          status: "reconnected",
          stream: resolvedStream,
          resumeSeconds: Math.max(0, Number(currentSeconds) || 0)
        };
      } catch (_) {
        if (operation !== intent) return { status: "unavailable", reason: "superseded" };
        return { status: "unavailable" };
      }
    },

    async releaseActiveTorrent(infoHash = "", deps = {}) {
      const targetHash = normalizeInfoHash(infoHash || activeSession?.infoHash || "");
      if (!activeSession || !activeSession.phone) {
        intent += 1;
        clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
        return { status: "noop" };
      }
      if (targetHash && activeSession.infoHash && targetHash !== activeSession.infoHash) {
        return { status: "noop" };
      }
      intent += 1;
      const sessionToDrop = activeSession;
      activeSession = null;
      resetSessionTelemetry();
      clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
      const dropImpl = deps.dropTorrent || dropTorrent;
      try {
        await dropImpl(sessionToDrop.phone, sessionToDrop.infoHash, {
          sessionId: sessionToDrop.sessionId || "",
          fetchImpl: deps.fetchImpl
        });
        return { status: "success", infoHash: sessionToDrop.infoHash };
      } catch (error) {
        return { status: "unavailable", detail: error?.message || "Failed to drop relay torrent" };
      }
    }
  };
}

export const RelayPlaybackCoordinator = createRelayPlaybackCoordinator();
