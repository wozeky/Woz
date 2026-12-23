import { findReadyPairedPhone, getLastDiscovery } from "./relayDiscovery.js";
import { buildBaseUrl, DEFAULT_RELAY_PORT, dropTorrent, getStatus, getTorrentStat, pingPhone, prepareTorrent } from "./relayProtocol.js";
import { RelaySettingsStore } from "./relaySettingsStore.js";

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
  // Never hijack an already-resolved nuvio-relay stream as a generic direct stream.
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

function buildRelayResolvedStream(stream, phone, prepared, infoHash, fallbackFileIdx) {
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
  const filename = String(prepared?.filename || prepared?.fileName || stream.behaviorHints?.filename || "").trim();

  const tizenP2p = {
    kind: "tizen-streaming-server",
    baseUrlKind: "nuvio-relay",
    baseUrl,
    infoHash,
    fileIdx: resolvedFileIdx,
    playbackUrl,
    relayDeviceId: phone.deviceId,
    relayDeviceName: phone.name || "Android Phone",
    fileSizeBytes,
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

  return {
    isTorrentStream,
    isDirectHttpOrHlsStream,

    getActiveSession() {
      return activeSession ? { ...activeSession, phone: { ...activeSession.phone } } : null;
    },

    clearActiveSession() {
      activeSession = null;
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

    async getActiveTorrentStat({ timeoutMs = 3000, fetchImpl, getTorrentStatImpl = getTorrentStat } = {}) {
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
          cacheCapacityBytes: Number(stat.cacheCapacityBytes ?? 0) || 0
        };
        lastTorrentStat = mapped;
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
      const url = `${baseUrl}/api/v1/torrents/drop`;
      const fetchOptions = {
        method: "POST",
        headers,
        body: JSON.stringify({ hash: targetHash }),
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

      // Keep the active phone pinned so another phone coming online never interrupts playback.
      let selectedPhone = null;
      if (activeSession?.phone) {
        const pinnedHealthy = await isPhoneHealthy(activeSession.phone, { pingImpl, statusImpl, fetchImpl });
        if (pinnedHealthy) {
          selectedPhone = activeSession.phone;
        }
      }

      if (!selectedPhone) {
        const discovery = await findPhoneImpl({
          fetchImpl,
          store,
          pingImpl,
          statusImpl
        });
        selectedPhone = discovery?.selected || null;
        if (selectedPhone?.status) {
          lastPhoneStatus = selectedPhone.status;
        }
      }

      if (!selectedPhone) {
        return fallbackOrError("No paired Nuvio Relay phone is reachable on the local network");
      }

      const explicitFileIdx = Number(
        stream.fileIdx ?? stream.raw?.fileIdx ?? stream.clientResolve?.fileIdx ?? stream.raw?.clientResolve?.fileIdx
      );
      const fileIdx = Number.isFinite(explicitFileIdx) && explicitFileIdx >= 0 ? explicitFileIdx : -1;
      const trackers = getTrackers(stream, magnetUri);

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
            preload: true
          },
          { fetchImpl }
        );

        const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
        if (!streamUrl) {
          return fallbackOrError("Relay phone did not return a playback stream URL");
        }

        const resolvedStream = buildRelayResolvedStream(stream, selectedPhone, prepared, infoHash, fileIdx);
        activeSession = {
          phone: { ...selectedPhone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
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
        return fallbackOrError(error?.message || "Failed to prepare torrent on relay phone");
      }
    },

    async tryFailoverOnDisconnect(streamCandidate = {}, currentSeconds = 0, deps = {}) {
      const store = deps.store || RelaySettingsStore;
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

      if (currentPhone) {
        const stillHealthy = await isPhoneHealthy(currentPhone, { pingImpl, statusImpl, fetchImpl });
        if (stillHealthy) {
          return { status: "unavailable" };
        }
      }

      const discovery = await findPhoneImpl({
        excludeDeviceIds: currentDeviceId ? [currentDeviceId] : [],
        fetchImpl,
        store,
        pingImpl,
        statusImpl
      });
      const backupPhone = discovery?.selected || null;
      if (!backupPhone) {
        return { status: "unavailable" };
      }

      const infoHash = normalizeInfoHash(p2p.infoHash || getInfoHash(streamCandidate));
      const magnetUri = getMagnetUri(streamCandidate);
      const fileIdx = Number.isFinite(Number(p2p.fileIdx)) ? Number(p2p.fileIdx) : -1;

      try {
        const prepared = await prepareImpl(
          backupPhone,
          {
            infoHash,
            magnetUri,
            trackers: getTrackers(streamCandidate, magnetUri),
            fileIdx,
            title: String(streamCandidate.title || streamCandidate.name || "").trim(),
            preload: true
          },
          { fetchImpl }
        );
        const streamUrl = String(prepared?.streamUrl || prepared?.playbackUrl || "").trim();
        if (!streamUrl) {
          return { status: "unavailable" };
        }

        const resolvedStream = buildRelayResolvedStream(streamCandidate, backupPhone, prepared, infoHash, fileIdx);
        activeSession = {
          phone: { ...backupPhone },
          infoHash: resolvedStream.infoHash,
          fileIdx: resolvedStream.fileIdx,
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

    async releaseActiveTorrent(infoHash = "", deps = {}) {
      const targetHash = normalizeInfoHash(infoHash || activeSession?.infoHash || "");
      if (!activeSession || !activeSession.phone) {
        return { status: "noop" };
      }
      if (targetHash && activeSession.infoHash && targetHash !== activeSession.infoHash) {
        return { status: "noop" };
      }
      const sessionToDrop = activeSession;
      activeSession = null;
      const dropImpl = deps.dropTorrent || dropTorrent;
      try {
        await dropImpl(sessionToDrop.phone, sessionToDrop.infoHash, { fetchImpl: deps.fetchImpl });
        return { status: "success", infoHash: sessionToDrop.infoHash };
      } catch (error) {
        return { status: "unavailable", detail: error?.message || "Failed to drop relay torrent" };
      }
    }
  };
}

export const RelayPlaybackCoordinator = createRelayPlaybackCoordinator();
