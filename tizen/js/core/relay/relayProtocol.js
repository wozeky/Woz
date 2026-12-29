import { Platform } from "../../platform/index.js";
import { TizenPluginService } from "../../platform/tizen/tizenPluginService.js";

export const DEFAULT_RELAY_PORT = 8765;
const API_PREFIX = "/api/v1";
const SPEEDTEST_DEFAULT_BYTES = 16777216;
const DEFAULT_PLUGIN_SERVICE_URL = "http://127.0.0.1:2711";

async function resolveLocalPluginServiceUrl(serviceUrl = DEFAULT_PLUGIN_SERVICE_URL, fetchImpl = null) {
  const cleanBase = String(serviceUrl || DEFAULT_PLUGIN_SERVICE_URL).replace(/\/+$/, "");
  if (typeof fetchImpl === "function" || cleanBase !== DEFAULT_PLUGIN_SERVICE_URL) {
    return cleanBase;
  }
  try {
    if (Platform.isTizen?.() && typeof TizenPluginService?.ensureStarted === "function") {
      let timerId = 0;
      const started = await Promise.race([
        TizenPluginService.ensureStarted().catch(() => null),
        new Promise((resolve) => {
          timerId = setTimeout(() => resolve(null), 2500);
        })
      ]).finally(() => {
        if (timerId) clearTimeout(timerId);
      });
      if (started?.status === "success" && started.baseUrl) {
        return String(started.baseUrl).replace(/\/+$/, "");
      }
    }
  } catch (_) {}
  return cleanBase;
}

export function redactRelaySecret(value, secret = "") {
  let text = String(value ?? "");
  const trimmedSecret = secret ? String(secret).trim() : "";
  if (trimmedSecret.length >= 4) {
    const escaped = trimmedSecret.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    text = text.replace(new RegExp(escaped, "g"), "[REDACTED]");
  }
  return text
    .replace(/(\/stream\/)[^/?#\s]+(\/?)/gi, "$1[REDACTED]$2")
    .replace(/(x-nuvio-token["']?\s*[:=]\s*["']?)[^\s"',;}\]]+/gi, "$1[REDACTED]")
    .replace(/(authorization["']?\s*[:=]\s*["']?(?:bearer\s+)?)[^\s"',;}\]]+/gi, "$1[REDACTED]")
    .replace(/([?&](?:passkey|key|token|auth|pin|apikey)=)[^&\s"']+/gi, "$1[REDACTED]")
    .replace(/(\/announce\/)[a-f0-9]{16,}/gi, "$1[REDACTED]")
    .replace(/([?&]tr=)[^&\s"']+/gi, "$1[REDACTED]");
}

function stripInvisibleChars(value) {
  return String(value || "")
    .replace(/[^\x21-\x7E]/g, "")
    .replace(/,/g, ".")
    .trim();
}

function sanitizeHost(value) {
  return stripInvisibleChars(value)
    .replace(/[^a-zA-Z0-9.:[\]-]/g, "")
    .trim();
}

function parseValidatedPort(rawPort, contextLabel = "port") {
  const str = String(rawPort ?? "").trim();
  if (!/^\d{1,5}$/.test(str)) {
    throw new Error(`Invalid relay ${contextLabel}: "${str}"`);
  }
  const num = Number(str);
  if (!Number.isInteger(num) || num < 1 || num > 65535) {
    throw new Error(`Invalid relay ${contextLabel}: ${str} (must be 1-65535)`);
  }
  return num;
}

export function buildBaseUrl(ip, port = DEFAULT_RELAY_PORT) {
  const cleaned = stripInvisibleChars(ip);
  if (!cleaned) {
    throw new Error("Missing relay phone IP address");
  }

  let scheme = "http";
  let remainder = cleaned;
  const schemeMatch = cleaned.match(/^(https?):\/\/(.*)$/i);
  if (schemeMatch) {
    scheme = schemeMatch[1].toLowerCase();
    remainder = schemeMatch[2];
  }

  // Strip any path, query, or hash suffix after the authority.
  const authority = remainder.split(/[/?#]/)[0];
  if (!authority) {
    throw new Error("Invalid relay phone IP address");
  }

  let host = "";
  let resolvedPort = null;

  if (authority.startsWith("[")) {
    const closeBracket = authority.indexOf("]");
    if (closeBracket === -1) {
      throw new Error("Invalid relay phone IPv6 address");
    }
    host = sanitizeHost(authority.slice(0, closeBracket + 1));
    const afterBracket = authority.slice(closeBracket + 1);
    if (afterBracket) {
      if (!afterBracket.startsWith(":")) {
        throw new Error("Invalid relay phone IPv6 address");
      }
      const explicitPort = afterBracket.slice(1);
      if (explicitPort) {
        resolvedPort = parseValidatedPort(explicitPort, "port");
      }
    }
  } else {
    const sanitizedAuthority = sanitizeHost(authority);
    const colonParts = sanitizedAuthority.split(":");
    if (colonParts.length > 2) {
      throw new Error("Invalid relay phone host/port format");
    }
    host = colonParts[0];
    if (colonParts.length === 2 && colonParts[1] !== "") {
      resolvedPort = parseValidatedPort(colonParts[1], "port");
    }
  }

  if (!host) {
    throw new Error("Invalid relay phone IP address");
  }

  if (resolvedPort === null) {
    if (port === undefined || port === null || port === "") {
      resolvedPort = DEFAULT_RELAY_PORT;
    } else {
      resolvedPort = parseValidatedPort(port, "port");
    }
  }

  const assembled = `${scheme}://${host}:${resolvedPort}`;
  try {
    const parsed = new URL(assembled);
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      throw new Error("Unsupported protocol");
    }
    return assembled;
  } catch (error) {
    throw new Error(`Invalid relay URL "${assembled}": ${error?.message || "Failed to parse URL"}`, { cause: error });
  }
}

function getPhoneBaseUrl(phone = {}) {
  return buildBaseUrl(phone.lastIp || phone.ip || "", phone.port ?? DEFAULT_RELAY_PORT);
}

function createSafeError(message, { status = 0, code = "", token = "" } = {}) {
  const err = new Error(redactRelaySecret(message, token));
  if (status) {
    err.status = status;
  }
  if (code) {
    err.code = code;
  }
  return err;
}

async function raceWithTimeout(promise, timeoutMs, { onTimeout = null, token = "", label = "Relay request" } = {}) {
  let timerId = 0;
  try {
    return await Promise.race([
      promise,
      new Promise((_, reject) => {
        timerId = setTimeout(() => {
          if (typeof onTimeout === "function") {
            try {
              onTimeout();
            } catch (_) {}
          }
          reject(createSafeError(`${label} timed out after ${timeoutMs}ms`, { code: "TIMEOUT", token }));
        }, Math.max(100, Number(timeoutMs) || 5000));
      })
    ]);
  } finally {
    if (timerId) {
      clearTimeout(timerId);
    }
  }
}

async function fetchWithTimeout(
  url,
  options = {},
  { timeoutMs = 5000, fetchImpl = null, signal: externalSignal = null, token = "", readBody = null } = {}
) {
  if (typeof fetchImpl !== "function" && typeof globalThis.fetch !== "function") {
    throw createSafeError("Fetch API is unavailable", { code: "NO_FETCH", token });
  }
  const hasAbortController = typeof globalThis.AbortController === "function";
  const controller = hasAbortController ? new globalThis.AbortController() : null;
  let timerId = 0;
  let timedOut = false;

  const onExternalAbort = () => {
    if (controller) {
      try {
        controller.abort();
      } catch (_) {}
    }
  };
  if (externalSignal && typeof externalSignal.addEventListener === "function") {
    if (externalSignal.aborted) {
      throw createSafeError("Request aborted", { code: "ABORTED", token });
    }
    externalSignal.addEventListener("abort", onExternalAbort, { once: true });
  }

  const fetchOptions = {
    ...options,
    ...(controller ? { signal: controller.signal } : {})
  };

  const workPromise = Promise.resolve()
    .then(() => (typeof fetchImpl === "function" ? fetchImpl(url, fetchOptions) : globalThis.fetch(url, fetchOptions)))
    .then(async (response) => {
      if (typeof readBody === "function") {
        return readBody(response, controller);
      }
      return response;
    });

  const timeoutPromise = new Promise((_, reject) => {
    timerId = setTimeout(() => {
      timedOut = true;
      if (controller) {
        try {
          controller.abort();
        } catch (_) {}
      }
      reject(createSafeError(`Relay request timed out after ${timeoutMs}ms`, { code: "TIMEOUT", token }));
    }, Math.max(100, Number(timeoutMs) || 5000));
  });

  try {
    return await Promise.race([workPromise, timeoutPromise]);
  } catch (error) {
    if (timedOut) {
      throw createSafeError(`Relay request timed out after ${timeoutMs}ms`, { code: "TIMEOUT", token });
    }
    if (externalSignal?.aborted || error?.name === "AbortError") {
      throw createSafeError("Relay request aborted", { code: "ABORTED", token });
    }
    throw createSafeError(error?.message || "Relay network request failed", {
      code: error?.code || "NETWORK_ERROR",
      status: error?.status || 0,
      token
    });
  } finally {
    if (timerId) {
      clearTimeout(timerId);
    }
    if (externalSignal && typeof externalSignal.removeEventListener === "function") {
      externalSignal.removeEventListener("abort", onExternalAbort);
    }
  }
}

function parseOptionalInt(value, { min = -Infinity, fallback = null } = {}) {
  if (value === null || value === undefined) {
    return fallback;
  }
  const text = String(value).trim();
  if (!text) {
    return fallback;
  }
  const parsed = Number(text);
  if (!Number.isFinite(parsed) || !Number.isInteger(parsed) || parsed < min) {
    return fallback;
  }
  return parsed;
}

async function parseJsonResponse(response, { token = "", context = "Relay request" } = {}) {
  if (!response || !response.ok) {
    let serverMessage = "";
    let serverCode = "";
    let retryAfterSec = 0;
    try {
      const body = await response.json();
      serverMessage = body?.error || body?.message || "";
      serverCode = String(body?.code || "").trim();
      retryAfterSec = Number(body?.retryAfterSec) || 0;
    } catch (_) {}
    const suffix = serverMessage ? `: ${serverMessage}` : "";
    const err = createSafeError(`${context} failed with HTTP ${response?.status || 0}${suffix}`, {
      status: Number(response?.status || 0),
      token
    });
    if (serverCode) {
      err.serverCode = serverCode;
    }
    if (retryAfterSec > 0) {
      err.retryAfterSec = retryAfterSec;
    }
    throw err;
  }
  try {
    return await response.json();
  } catch (_) {
    throw createSafeError(`${context} returned invalid JSON`, { status: response.status, token });
  }
}

function buildAuthHeaders(phone = {}, extraHeaders = {}) {
  const token = String(phone?.token || "").trim();
  const headers = { ...extraHeaders };
  if (token) {
    headers["X-Nuvio-Token"] = token;
  }
  return headers;
}

export async function pingPhone(ip, port = DEFAULT_RELAY_PORT, { timeoutMs = 600, signal = null, fetchImpl } = {}) {
  const baseUrl = buildBaseUrl(ip, port);
  const startedAt = Date.now();
  const payload = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/ping`,
    { method: "GET", cache: "no-cache" },
    {
      timeoutMs,
      signal,
      fetchImpl,
      readBody: (response) => parseJsonResponse(response, { context: "Relay ping" })
    }
  );
  const latencyMs = Math.max(0, Date.now() - startedAt);
  return {
    ...payload,
    ip: String(ip || "").trim(),
    port: Number(port) || DEFAULT_RELAY_PORT,
    baseUrl,
    latencyMs
  };
}

export async function requestPairing(
  ip,
  port = DEFAULT_RELAY_PORT,
  { tvId = "", tvName = "Samsung Tizen TV", pin = "", timeoutMs = 8000, fetchImpl } = {}
) {
  const baseUrl = buildBaseUrl(ip, port);
  const body = {
    tvId: String(tvId || "").trim(),
    tvName: String(tvName || "Samsung Tizen TV").trim()
  };
  const cleanPin = String(pin || "").trim();
  if (cleanPin) {
    body.pin = cleanPin;
  }
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/pair/request`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body)
    },
    {
      timeoutMs,
      fetchImpl,
      readBody: (response) => parseJsonResponse(response, { context: "Relay pairing request" })
    }
  );
}

export async function pollPairingStatus(
  ip,
  port = DEFAULT_RELAY_PORT,
  requestId = "",
  { timeoutMs = 5000, signal = null, fetchImpl } = {}
) {
  const baseUrl = buildBaseUrl(ip, port);
  const cleanId = encodeURIComponent(String(requestId || "").trim());
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/pair/status?requestId=${cleanId}`,
    { method: "GET", cache: "no-cache" },
    {
      timeoutMs,
      signal,
      fetchImpl,
      readBody: (response) => parseJsonResponse(response, { context: "Relay pairing status" })
    }
  );
}

export async function getStatus(phone = {}, { timeoutMs = 3000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/status`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay status" })
    }
  );
}

export async function prepareTorrent(
  phone = {},
  {
    infoHash = "",
    magnetUri = "",
    trackers = [],
    fileIdx = -1,
    season = null,
    episode = null,
    title = "",
    hintFilename = "",
    sessionId = "",
    playbackFraction = null,
    preload = true
  } = {},
  { timeoutMs = 45000, fetchImpl } = {}
) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const payload = {
    infoHash: String(infoHash || "").trim().toLowerCase(),
    magnetUri: String(magnetUri || "").trim(),
    trackers: Array.isArray(trackers) ? trackers : [],
    fileIdx: parseOptionalInt(fileIdx, { min: 0, fallback: -1 }),
    season: parseOptionalInt(season, { min: 0, fallback: null }),
    episode: parseOptionalInt(episode, { min: 1, fallback: null }),
    title: String(title || "").trim(),
    preload: preload !== false
  };
  if (Number.isFinite(playbackFraction) && playbackFraction > 0 && playbackFraction < 1) {
    payload.playbackFraction = playbackFraction;
  }
  if (hintFilename && String(hintFilename).trim()) {
    payload.hintFilename = String(hintFilename).trim();
  }
  if (sessionId && String(sessionId).trim()) {
    payload.sessionId = String(sessionId).trim();
  }
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/prepare`,
    {
      method: "POST",
      headers: buildAuthHeaders(phone, { "Content-Type": "application/json" }),
      body: JSON.stringify(payload)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay prepare torrent" })
    }
  );
}

export async function getTorrentStat(phone = {}, infoHash = "", { timeoutMs = 3000, fileId = -1, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const cleanHash = encodeURIComponent(String(infoHash || "").trim().toLowerCase());
  const parsedFileId = parseOptionalInt(fileId, { min: 1, fallback: -1 });
  const fileParam = parsedFileId > 0 ? `&fileId=${encodeURIComponent(String(parsedFileId))}` : "";
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/stat?hash=${cleanHash}${fileParam}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay torrent stat" })
    }
  );
}

export async function dropTorrent(phone = {}, infoHash = "", { timeoutMs = 3000, sessionId = "", force = false, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const body = { hash: String(infoHash || "").trim().toLowerCase() };
  if (sessionId && String(sessionId).trim()) {
    body.sessionId = String(sessionId).trim();
  }
  if (force === true) {
    body.force = true;
  }
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/drop`,
    {
      method: "POST",
      headers: buildAuthHeaders(phone, { "Content-Type": "application/json" }),
      body: JSON.stringify(body)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay drop torrent" })
    }
  );
}

export async function probeMediaAudio(phone = {}, infoHash = "", fileIdx = -1, { timeoutMs = 10000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const cleanHash = encodeURIComponent(String(infoHash || "").trim().toLowerCase());
  const cleanIdx = encodeURIComponent(String(parseOptionalInt(fileIdx, { min: 0, fallback: -1 })));
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/media/probe?hash=${cleanHash}&index=${cleanIdx}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay media audio probe" })
    }
  );
}

export function classifyLanReadiness(downloadMbps) {
  const mbps = Number(downloadMbps) || 0;
  if (mbps >= 100) {
    return "REMUX_4K_READY";
  }
  if (mbps >= 40) {
    return "UHD_READY";
  }
  if (mbps >= 12) {
    return "HD_ONLY";
  }
  return "BOTTLENECK";
}

export async function runLanSpeedTest(
  phone = {},
  { bytes = SPEEDTEST_DEFAULT_BYTES, onProgress = null, signal = null, timeoutMs = 20000, chunkTimeoutMs = 5000, fetchImpl } = {}
) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const requestedBytes = Math.max(1024, Math.trunc(Number(bytes) || SPEEDTEST_DEFAULT_BYTES));

  const pingStartedAt = Date.now();
  const pingResponse = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/speedtest/ping`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs: Math.min(5000, timeoutMs), fetchImpl, signal, token }
  );
  if (!pingResponse || !pingResponse.ok) {
    throw createSafeError(`Relay speedtest ping failed with HTTP ${pingResponse?.status || 0}`, {
      status: Number(pingResponse?.status || 0),
      token
    });
  }
  const rttMs = Math.max(0, Date.now() - pingStartedAt);

  const downloadStartedAt = Date.now();
  const bytesTransferred = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/speedtest?bytes=${encodeURIComponent(String(requestedBytes))}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    {
      timeoutMs,
      fetchImpl,
      signal,
      token,
      readBody: async (response, controller) => {
        if (!response || !response.ok) {
          throw createSafeError(`Relay speedtest download failed with HTTP ${response?.status || 0}`, {
            status: Number(response?.status || 0),
            token
          });
        }
        let transferred = 0;
        if (response.body && typeof response.body.getReader === "function") {
          const reader = response.body.getReader();
          while (true) {
            if (signal?.aborted) {
              try {
                await reader.cancel();
              } catch (_) {}
              throw createSafeError("LAN speed test aborted", { code: "ABORTED", token });
            }
            const { done, value } = await raceWithTimeout(reader.read(), Math.max(500, Number(chunkTimeoutMs) || 5000), {
              token,
              label: "LAN speed test stream",
              onTimeout: () => {
                try {
                  reader.cancel();
                } catch (_) {}
                try {
                  controller?.abort();
                } catch (_) {}
              }
            });
            if (done) {
              break;
            }
            if (value && typeof value.byteLength === "number") {
              transferred += value.byteLength;
            }
            if (typeof onProgress === "function") {
              const elapsed = Math.max(1, Date.now() - downloadStartedAt);
              const currentMbps = (transferred * 8) / (elapsed * 1000);
              onProgress({
                bytesTransferred: transferred,
                totalBytes: requestedBytes,
                percent: Math.min(100, Math.round((transferred / requestedBytes) * 100)),
                mbps: Math.round(currentMbps * 10) / 10
              });
            }
          }
        } else {
          const buffer = await raceWithTimeout(response.arrayBuffer(), timeoutMs, {
            token,
            label: "LAN speed test body",
            onTimeout: () => {
              try {
                controller?.abort();
              } catch (_) {}
            }
          });
          transferred = buffer ? buffer.byteLength : 0;
          if (typeof onProgress === "function") {
            const elapsed = Math.max(1, Date.now() - downloadStartedAt);
            const currentMbps = (transferred * 8) / (elapsed * 1000);
            onProgress({
              bytesTransferred: transferred,
              totalBytes: requestedBytes,
              percent: Math.min(100, Math.round((transferred / requestedBytes) * 100)),
              mbps: Math.round(currentMbps * 10) / 10
            });
          }
        }
        return transferred;
      }
    }
  );

  const durationMs = Math.max(1, Date.now() - downloadStartedAt);
  const rawMbps = (bytesTransferred * 8) / (durationMs * 1000);
  const downloadMbps = Math.round(rawMbps * 10) / 10;

  return {
    rttMs,
    downloadMbps,
    bytesTransferred,
    durationMs,
    readiness: classifyLanReadiness(downloadMbps),
    testedAt: Date.now()
  };
}

export async function fetchPhoneDiagnostics(phone = {}, { timeoutMs = 5000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  return fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/diagnostics`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    {
      timeoutMs,
      fetchImpl,
      token,
      readBody: (response) => parseJsonResponse(response, { token, context: "Relay diagnostics" })
    }
  );
}

export async function discoverViaLocalUdpService({
  serviceUrl = DEFAULT_PLUGIN_SERVICE_URL,
  timeoutMs = 1200,
  udpPort = 8766,
  targets = [],
  fetchImpl
} = {}) {
  const cleanBase = await resolveLocalPluginServiceUrl(serviceUrl, fetchImpl);
  const boundedTimeout = Math.max(300, Math.min(2000, Number(timeoutMs) || 1200));
  const payload = await fetchWithTimeout(
    `${cleanBase}/relay-discover`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        timeoutMs: boundedTimeout,
        port: Number(udpPort) || 8766,
        targets: Array.isArray(targets) ? targets : []
      })
    },
    {
      timeoutMs: boundedTimeout + 800,
      fetchImpl,
      readBody: (response) => parseJsonResponse(response, { context: "Local UDP discovery" })
    }
  );
  return Array.isArray(payload?.devices) ? payload.devices : [];
}

export async function fetchLocalNetworkInfo({ serviceUrl = DEFAULT_PLUGIN_SERVICE_URL, timeoutMs = 1000, fetchImpl } = {}) {
  const cleanBase = await resolveLocalPluginServiceUrl(serviceUrl, fetchImpl);
  return fetchWithTimeout(
    `${cleanBase}/relay-network-info`,
    { method: "GET", cache: "no-cache" },
    {
      timeoutMs,
      fetchImpl,
      readBody: (response) => parseJsonResponse(response, { context: "Local network info" })
    }
  );
}
