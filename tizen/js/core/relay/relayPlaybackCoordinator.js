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
    stream.raw?.torrentMagnetUri,
    stream.raw?.magnetUri,
    stream.raw?.url,
    stream.raw?.externalUrl,
    stream.raw?.clientResolve?.magnetUri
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
    stream.raw?.sources,
    stream.raw?.announce,
    stream.raw?.trackers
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

function buildRelayResolvedStream(stream, phone, prepared, infoHash, fallbackFileIdx, sessionId = "") {
  const playbackUrl = resolveAbsoluteStreamUrl(prepared?.streamUrl || prepared?.playbackUrl || "", phone);
  const resolvedFileIdx = Number.isFinite(Number(prepared?.fileIdx))
    ? Number(prepared.fileIdx)
    : Number.isFinite(Number(fallbackFileIdx))
      ? Number(fallbackFileIdx)
      : 0;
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
    stream.behaviorHints?.filename || stream.raw?.behaviorHints?.filename || getHintFilename(stream) || ""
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

  const tizenP2p = {
    kind: "tizen-streaming-server",
    baseUrlKind: "nuvio-relay",
    baseUrl,
    infoHash,
    fileIdx: resolvedFileIdx,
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

export function createRelayPlaybackCoordinator() {
  let activeSession = null;
  let lastLanSpeedResult = null;
  let lastPhoneStatus = null;
  let lastTorrentStat = null;
  let lastPlaybackRisks = [];
  let standbyPhone = null;
  let lastStandbyPingAt = 0;
  let prewarmedState = null;
  let prewarmCleanupTimer = null;

  function clearPrewarmState({ drop = false, fetchImpl } = {}) {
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
      if (phone.token && typeof statusImpl === "function") {
        try {
          const status = await statusImpl(phone, { timeoutMs: 2000, fetchImpl });
          lastPhoneStatus = status;
          if (activeSession && activeSession.phone?.deviceId === phone.deviceId) {
            activeSession.lastStatus = status;
          }
          if (status && status.engineReady === false) {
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
    const now = Date.now();
    if (now - lastStandbyPingAt < STANDBY_PING_INTERVAL_MS) {
      return standbyPhone;
    }
    lastStandbyPingAt = now;
    const store = deps.store || RelaySettingsStore;
    const settings = store.get();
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
        if (ping?.deviceId === candidate.deviceId && ping.engineReady !== false) {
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
    standbyPhone = null;
    return null;
  }

  async function maybePrewarmBackup(stat, deps = {}) {
    if (!activeSession || !standbyPhone || prewarmedState) return false;
    const thermal = String(activeSession.lastStatus?.thermalStatus || "").toUpperCase();
    const criticalThermal = thermal === "CRITICAL" || thermal === "EMERGENCY" || thermal === "SHUTDOWN";
    const imminentStallZeroPeers =
      Number(stat?.predictedStallSec) >= 0 &&
      Number(stat?.predictedStallSec) <= 8 &&
      Number(stat?.activePeers) === 0;
    if (!criticalThermal && !imminentStallZeroPeers) return false;

    const prepareImpl = deps.prepareTorrent || prepareTorrent;
    const sessionId = generateSessionId();
    try {
      const prepared = await prepareImpl(
        standbyPhone,
        {
          infoHash: activeSession.infoHash,
          fileIdx: activeSession.fileIdx,
          sessionId,
          preload: true
        },
        { timeoutMs: 12000, fetchImpl: deps.fetchImpl }
      );
      if (prepared?.streamUrl) {
        prewarmedState = {
          phone: { ...standbyPhone },
          infoHash: activeSession.infoHash,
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
  }

  return {
    isTorrentStream,
    isDirectHttpOrHlsStream,

    getActiveSession() {
      return activeSession ? { ...activeSession, phone: { ...activeSession.phone } } : null;
    },

    getStandbyPhone() {
      return standbyPhone ? { ...standbyPhone } : null;
    },

    clearActiveSession() {
      activeSession = null;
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
      return lastPhoneStatus;
    },

    getLastTorrentStat() {
      return lastTorrentStat ? { ...lastTorrentStat } : null;
    },

    getLastDiscovery() {
      return getLastDiscovery();
    },

    async getActiveTorrentStat({ timeoutMs = 3000, fetchImpl, getTorrentStatImpl = getTorrentStat, pingImpl = pingPhone, prepareImpl = prepareTorrent, store = RelaySettingsStore, perfStore = RelayPerformanceStore } = {}) {
      if (!activeSession?.phone || !activeSession?.infoHash) {
        return null;
      }
      try {
        const stat = await getTorrentStatImpl(activeSession.phone, activeSession.infoHash, { timeoutMs, fetchImpl });
        if (!stat || typeof stat !== "object") {
          return null;
        }
        const preloadedBytes = Number(stat.preloadedBytes ?? 0) || 0;
        const preloadSize = Number(stat.preloadSize ?? stat.preloadSizeBytes ?? 0) || 0;
        const mapped = {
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
          runwaySec: Number(stat.runwaySec ?? 0) || 0,
          predictedStallSec: Number.isFinite(Number(stat.predictedStallSec)) ? Number(stat.predictedStallSec) : -1,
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
          perfStore.recordDownloadSample(activeSession.phone.deviceId, (mapped.downloadSpeed * 8) / 1000000);
        }
        if (mapped.diagnosis?.cause === "PHONE_THERMAL_THROTTLE" && perfStore?.recordThermalEvent) {
          perfStore.recordThermalEvent(activeSession.phone.deviceId);
        }
        // Lightweight background warm standby check + predictive pre-warm only on critical signals
        void maybeCheckStandby({ store, pingPhone: pingImpl, fetchImpl })
          .then(() => maybePrewarmBackup(mapped, { prepareTorrent: prepareImpl, fetchImpl }))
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
      if (activeSession?.sessionId) {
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

      const findPhoneImpl = deps.findReadyPairedPhone || findReadyPairedPhone;
      const prepareImpl = deps.prepareTorrent || prepareTorrent;
      const pingImpl = deps.pingPhone || pingPhone;
      const statusImpl = deps.getStatus || getStatus;
      const fetchImpl = deps.fetchImpl;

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
        discoveredOnline = Array.isArray(discovery?.online) && discovery.online.length
          ? discovery.online
          : (discovery?.selected ? [discovery.selected] : []);
        discoveredOnline.forEach((p) => {
          if (p?.deviceId && !seenIds.has(p.deviceId) && p.engineReady !== false) {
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

      const explicitFileIdx = Number(
        stream.fileIdx ?? stream.raw?.fileIdx ?? stream.clientResolve?.fileIdx ?? stream.raw?.clientResolve?.fileIdx
      );
      const fileIdx = Number.isFinite(explicitFileIdx) && explicitFileIdx >= 0 ? explicitFileIdx : -1;
      const trackers = getTrackers(stream, magnetUri);
      const hintFilename = getHintFilename(stream);
      const sessionId = generateSessionId();

      // Prepare-failure cascade: try ranked phones in order before giving up
      let lastErrorMsg = "Failed to prepare torrent on relay phone";
      let triedMore = false;
      for (let i = 0; i < candidatePhones.length; i += 1) {
        const selectedPhone = candidatePhones[i];
        const prepStart = Date.now();
        try {
          const prepared = await prepareImpl(
            selectedPhone,
            {
              infoHash,
              magnetUri,
              trackers,
              fileIdx,
              season: Number.isFinite(Number(context?.season)) ? Number(context.season) : null,
              episode: Number.isFinite(Number(context?.episode)) ? Number(context.episode) : null,
              title: String(context?.title || stream.title || stream.name || "").trim(),
              hintFilename,
              sessionId,
              preload: true
            },
            { fetchImpl }
          );

          const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
          if (!streamUrl) {
            lastErrorMsg = "Relay phone did not return a playback stream URL";
            if (perfStore?.recordPrepareResult) {
              perfStore.recordPrepareResult(selectedPhone.deviceId, { ok: false });
            }
            continue;
          }

          if (perfStore?.recordPrepareResult) {
            perfStore.recordPrepareResult(selectedPhone.deviceId, {
              ok: true,
              startupMs: Math.max(1, Date.now() - prepStart),
              latencyMs: Number(selectedPhone.latencyMs) || 0
            });
          }

          const resolvedStream = buildRelayResolvedStream(stream, selectedPhone, prepared, infoHash, fileIdx, sessionId);
          activeSession = {
            phone: { ...selectedPhone },
            infoHash: resolvedStream.infoHash,
            fileIdx: resolvedStream.fileIdx,
            sessionId: resolvedStream.tizenP2p.sessionId || sessionId,
            streamToken: extractStreamToken(resolvedStream.url),
            playbackUrl: resolvedStream.url,
            startedAt: Date.now(),
            lastStatus: selectedPhone.status || lastPhoneStatus || null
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
              const more = Array.isArray(extra?.online) ? extra.online : (extra?.selected ? [extra.selected] : []);
              more.forEach((p) => {
                if (p?.deviceId && !seenIds.has(p.deviceId) && p.engineReady !== false) {
                  seenIds.add(p.deviceId);
                  candidatePhones.push(p);
                }
              });
            } catch (_) {}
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
      const currentPhone =
        activeSession?.phone?.deviceId === currentDeviceId
          ? activeSession.phone
          : (settings.pairedPhones || []).find((entry) => entry.deviceId === currentDeviceId) || null;
      const fromDeviceName = String(p2p.relayDeviceName || currentPhone?.name || "Primary phone").trim();

      // Double-probe verification to avoid flapping on a single dropped Wi-Fi packet
      if (currentPhone && !deps.skipHealthCheck) {
        const definitelyDisconnected = await verifyPhoneDisconnected(currentPhone, { pingImpl, statusImpl, fetchImpl });
        if (!definitelyDisconnected) {
          return { status: "unavailable", reason: "primary_still_healthy" };
        }
      }

      const infoHash = normalizeInfoHash(p2p.infoHash || getInfoHash(streamCandidate));
      const magnetUri = getMagnetUri(streamCandidate);
      const fileIdx = Number.isFinite(Number(p2p.fileIdx)) ? Number(p2p.fileIdx) : -1;

      // Use pre-warmed backup instantly if available and matching the current stream
      if (prewarmedState?.phone && prewarmedState.infoHash === infoHash && prewarmedState.prepared?.streamUrl) {
        const readyWarm = prewarmedState;
        clearPrewarmState({ drop: false });
        const resolvedStream = buildRelayResolvedStream(streamCandidate, readyWarm.phone, readyWarm.prepared, infoHash, fileIdx, readyWarm.sessionId);
        activeSession = {
          phone: { ...readyWarm.phone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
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
      const backupPhone = discovery?.selected || null;
      if (!backupPhone) {
        return { status: "unavailable" };
      }

      const sessionId = generateSessionId();
      try {
        const prepared = await prepareImpl(
          backupPhone,
          {
            infoHash,
            magnetUri,
            trackers: getTrackers(streamCandidate, magnetUri),
            fileIdx,
            hintFilename: getHintFilename(streamCandidate),
            sessionId,
            title: String(streamCandidate.title || streamCandidate.name || "").trim(),
            preload: true
          },
          { fetchImpl }
        );
        const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
        if (!streamUrl) {
          return { status: "unavailable" };
        }

        const resolvedStream = buildRelayResolvedStream(streamCandidate, backupPhone, prepared, infoHash, fileIdx, sessionId);
        activeSession = {
          phone: { ...backupPhone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
          sessionId: resolvedStream.tizenP2p.sessionId || sessionId,
          streamToken: extractStreamToken(resolvedStream.url),
          playbackUrl: resolvedStream.url,
          startedAt: Date.now(),
          lastStatus: backupPhone.status || lastPhoneStatus || null
        };

        return {
          status: "failover",
          stream: resolvedStream,
          resumeSeconds: Math.max(0, Number(currentSeconds) || 0),
          fromDeviceName,
          toDeviceName: String(backupPhone.name || backupPhone.deviceId)
        };
      } catch (_) {
        return { status: "unavailable" };
      }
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
      if (!healthy) {
        return { status: "unavailable", reason: "phone_unhealthy" };
      }
      const infoHash = normalizeInfoHash(p2p.infoHash || getInfoHash(streamCandidate));
      const magnetUri = getMagnetUri(streamCandidate);
      const fileIdx = Number.isFinite(Number(p2p.fileIdx)) ? Number(p2p.fileIdx) : -1;
      if (!infoHash && !magnetUri) {
        return { status: "unavailable" };
      }
      const prepareImpl = deps.prepareTorrent || prepareTorrent;
      const sessionId = activeSession?.sessionId || p2p.sessionId || generateSessionId();
      try {
        const prepared = await prepareImpl(
          currentPhone,
          {
            infoHash,
            magnetUri,
            trackers: getTrackers(streamCandidate, magnetUri),
            fileIdx,
            hintFilename: getHintFilename(streamCandidate),
            sessionId,
            title: String(streamCandidate.title || streamCandidate.name || "").trim(),
            preload: true
          },
          { timeoutMs: 15000, fetchImpl: deps.fetchImpl }
        );
        const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
        if (!streamUrl) {
          return { status: "unavailable" };
        }
        const resolvedStream = buildRelayResolvedStream(streamCandidate, currentPhone, prepared, infoHash, fileIdx, sessionId);
        activeSession = {
          phone: { ...currentPhone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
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
        return { status: "unavailable" };
      }
    },

    async releaseActiveTorrent(infoHash = "", deps = {}) {
      const targetHash = normalizeInfoHash(infoHash || activeSession?.infoHash || "");
      if (!activeSession || !activeSession.phone) {
        clearPrewarmState({ drop: true, fetchImpl: deps.fetchImpl });
        return { status: "noop" };
      }
      if (targetHash && activeSession.infoHash && targetHash !== activeSession.infoHash) {
        return { status: "noop" };
      }
      const sessionToDrop = activeSession;
      activeSession = null;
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
