export const DEFAULT_RELAY_PORT = 8765;
const API_PREFIX = "/api/v1";
const SPEEDTEST_DEFAULT_BYTES = 16777216;

export function redactRelaySecret(value, secret = "") {
  let text = String(value ?? "");
  if (secret && String(secret).trim()) {
    const escaped = String(secret)
      .trim()
      .replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    text = text.replace(new RegExp(escaped, "g"), "[REDACTED]");
  }
  return text
    .replace(/(\/stream\/)[^/?#\s]+(\/?)/gi, "$1[REDACTED]$2")
    .replace(/(x-nuvio-token["']?\s*[:=]\s*["']?)[^\s"',;}\]]+/gi, "$1[REDACTED]")
    .replace(/(authorization["']?\s*[:=]\s*["']?(?:bearer\s+)?)[^\s"',;}\]]+/gi, "$1[REDACTED]");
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

async function fetchWithTimeout(url, options = {}, { timeoutMs = 5000, fetchImpl = null, signal: externalSignal = null, token = "" } = {}) {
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

  const fetchPromise = Promise.resolve().then(() =>
    typeof fetchImpl === "function" ? fetchImpl(url, fetchOptions) : globalThis.fetch(url, fetchOptions)
  );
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
    return await Promise.race([fetchPromise, timeoutPromise]);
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

async function parseJsonResponse(response, { token = "", context = "Relay request" } = {}) {
  if (!response || !response.ok) {
    let serverMessage = "";
    try {
      const body = await response.json();
      serverMessage = body?.error || body?.message || "";
    } catch (_) {}
    const suffix = serverMessage ? `: ${serverMessage}` : "";
    throw createSafeError(`${context} failed with HTTP ${response?.status || 0}${suffix}`, {
      status: Number(response?.status || 0),
      token
    });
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
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/ping`,
    { method: "GET", cache: "no-cache" },
    { timeoutMs, signal, fetchImpl }
  );
  const payload = await parseJsonResponse(response, { context: "Relay ping" });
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
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/pair/request`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body)
    },
    { timeoutMs, fetchImpl }
  );
  return parseJsonResponse(response, { context: "Relay pairing request" });
}

export async function pollPairingStatus(
  ip,
  port = DEFAULT_RELAY_PORT,
  requestId = "",
  { timeoutMs = 5000, signal = null, fetchImpl } = {}
) {
  const baseUrl = buildBaseUrl(ip, port);
  const cleanId = encodeURIComponent(String(requestId || "").trim());
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/pair/status?requestId=${cleanId}`,
    { method: "GET", cache: "no-cache" },
    { timeoutMs, signal, fetchImpl }
  );
  return parseJsonResponse(response, { context: "Relay pairing status" });
}

export async function getStatus(phone = {}, { timeoutMs = 3000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/status`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay status" });
}

export async function prepareTorrent(
  phone = {},
  { infoHash = "", magnetUri = "", trackers = [], fileIdx = -1, season = null, episode = null, title = "", preload = true } = {},
  { timeoutMs = 30000, fetchImpl } = {}
) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const payload = {
    infoHash: String(infoHash || "").trim().toLowerCase(),
    magnetUri: String(magnetUri || "").trim(),
    trackers: Array.isArray(trackers) ? trackers : [],
    fileIdx: Number.isFinite(Number(fileIdx)) ? Number(fileIdx) : -1,
    season: Number.isFinite(Number(season)) ? Number(season) : null,
    episode: Number.isFinite(Number(episode)) ? Number(episode) : null,
    title: String(title || "").trim(),
    preload: preload !== false
  };
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/prepare`,
    {
      method: "POST",
      headers: buildAuthHeaders(phone, { "Content-Type": "application/json" }),
      body: JSON.stringify(payload)
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay prepare torrent" });
}

export async function getTorrentStat(phone = {}, infoHash = "", { timeoutMs = 3000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const cleanHash = encodeURIComponent(String(infoHash || "").trim().toLowerCase());
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/stat?hash=${cleanHash}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay torrent stat" });
}

export async function dropTorrent(phone = {}, infoHash = "", { timeoutMs = 3000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/torrents/drop`,
    {
      method: "POST",
      headers: buildAuthHeaders(phone, { "Content-Type": "application/json" }),
      body: JSON.stringify({ hash: String(infoHash || "").trim().toLowerCase() })
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay drop torrent" });
}

export async function probeMediaAudio(phone = {}, infoHash = "", fileIdx = -1, { timeoutMs = 10000, fetchImpl } = {}) {
  const baseUrl = getPhoneBaseUrl(phone);
  const token = String(phone?.token || "").trim();
  const cleanHash = encodeURIComponent(String(infoHash || "").trim().toLowerCase());
  const cleanIdx = encodeURIComponent(String(Number.isFinite(Number(fileIdx)) ? Number(fileIdx) : -1));
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/media/probe?hash=${cleanHash}&index=${cleanIdx}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay media audio probe" });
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
  { bytes = SPEEDTEST_DEFAULT_BYTES, onProgress = null, signal = null, timeoutMs = 20000, fetchImpl } = {}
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
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/speedtest?bytes=${encodeURIComponent(String(requestedBytes))}`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs, fetchImpl, signal, token }
  );
  if (!response || !response.ok) {
    throw createSafeError(`Relay speedtest download failed with HTTP ${response?.status || 0}`, {
      status: Number(response?.status || 0),
      token
    });
  }

  let bytesTransferred = 0;
  if (response.body && typeof response.body.getReader === "function") {
    const reader = response.body.getReader();
    while (true) {
      if (signal?.aborted) {
        try {
          await reader.cancel();
        } catch (_) {}
        throw createSafeError("LAN speed test aborted", { code: "ABORTED", token });
      }
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      if (value && typeof value.byteLength === "number") {
        bytesTransferred += value.byteLength;
      }
      if (typeof onProgress === "function") {
        const elapsed = Math.max(1, Date.now() - downloadStartedAt);
        const currentMbps = (bytesTransferred * 8) / (elapsed * 1000);
        onProgress({
          bytesTransferred,
          totalBytes: requestedBytes,
          percent: Math.min(100, Math.round((bytesTransferred / requestedBytes) * 100)),
          mbps: Math.round(currentMbps * 10) / 10
        });
      }
    }
  } else {
    const buffer = await response.arrayBuffer();
    bytesTransferred = buffer ? buffer.byteLength : 0;
    if (typeof onProgress === "function") {
      const elapsed = Math.max(1, Date.now() - downloadStartedAt);
      const currentMbps = (bytesTransferred * 8) / (elapsed * 1000);
      onProgress({
        bytesTransferred,
        totalBytes: requestedBytes,
        percent: Math.min(100, Math.round((bytesTransferred / requestedBytes) * 100)),
        mbps: Math.round(currentMbps * 10) / 10
      });
    }
  }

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
  const response = await fetchWithTimeout(
    `${baseUrl}${API_PREFIX}/diagnostics`,
    {
      method: "GET",
      cache: "no-cache",
      headers: buildAuthHeaders(phone)
    },
    { timeoutMs, fetchImpl, token }
  );
  return parseJsonResponse(response, { token, context: "Relay diagnostics" });
}
