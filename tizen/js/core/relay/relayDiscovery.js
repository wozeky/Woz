import { DEFAULT_RELAY_PORT, getStatus, pingPhone } from "./relayProtocol.js";
import { RelaySettingsStore, extractIpv4SubnetPrefix } from "./relaySettingsStore.js";

const WARMUP_DEBOUNCE_MS = 10000;
const DEFAULT_SUBNET_PREFIXES = ["192.168.1", "192.168.0"];

let lastDiscoveryResult = null;
let lastWarmUpAt = 0;
let warmUpInFlight = null;

function isValidIpv4Prefix(value) {
  const parts = String(value || "")
    .trim()
    .split(".");
  if (parts.length !== 3) {
    return false;
  }
  const nums = parts.map((part) => Number(part));
  if (nums.some((num, idx) => !Number.isInteger(num) || num < 0 || num > 255 || !/^\d{1,3}$/.test(parts[idx]))) {
    return false;
  }
  const [first, second] = nums;
  if (first === 10) {
    return true;
  }
  if (first === 172 && second >= 16 && second <= 31) {
    return true;
  }
  if (first === 192 && second === 168) {
    return true;
  }
  return false;
}

export function buildPrioritizedHostList(subnetPrefix) {
  const prefix = String(subnetPrefix || "").trim();
  if (!isValidIpv4Prefix(prefix)) {
    return [];
  }
  const hosts = [];
  for (let i = 100; i <= 199; i += 1) {
    hosts.push(`${prefix}.${i}`);
  }
  for (let i = 2; i <= 99; i += 1) {
    hosts.push(`${prefix}.${i}`);
  }
  for (let i = 200; i <= 254; i += 1) {
    hosts.push(`${prefix}.${i}`);
  }
  hosts.push(`${prefix}.1`);
  return hosts;
}

export function detectLocalSubnetPrefixes({ pairedPhones = [], store = RelaySettingsStore, runtime = globalThis } = {}) {
  const prefixes = [];
  const addPrefix = (candidate) => {
    const normalized = isValidIpv4Prefix(candidate) ? String(candidate).trim() : extractIpv4SubnetPrefix(candidate);
    if (normalized && !prefixes.includes(normalized)) {
      prefixes.push(normalized);
    }
  };

  try {
    const tvIp = runtime?.webapis?.network?.getIp?.();
    if (tvIp) {
      addPrefix(tvIp);
    }
  } catch (_) {}

  try {
    const settings = store && typeof store.get === "function" ? store.get() : null;
    if (settings?.lastSubnetPrefix) {
      addPrefix(settings.lastSubnetPrefix);
    }
    const phones = Array.isArray(pairedPhones) && pairedPhones.length ? pairedPhones : settings?.pairedPhones || [];
    phones.forEach((phone) => {
      if (phone?.lastIp) {
        addPrefix(phone.lastIp);
      }
    });
  } catch (_) {}

  DEFAULT_SUBNET_PREFIXES.forEach(addPrefix);
  return prefixes;
}

export function detectLocalSubnetPrefix(options = {}) {
  return detectLocalSubnetPrefixes(options)[0] || DEFAULT_SUBNET_PREFIXES[0];
}

export function rankOnlinePhones(phones = []) {
  return phones.slice().sort((a, b) => {
    const readyA = a?.engineReady ? 1 : 0;
    const readyB = b?.engineReady ? 1 : 0;
    if (readyA !== readyB) {
      return readyB - readyA;
    }
    const priorityA = Number.isFinite(Number(a?.priority)) ? Number(a.priority) : 9999;
    const priorityB = Number.isFinite(Number(b?.priority)) ? Number(b.priority) : 9999;
    if (priorityA !== priorityB) {
      return priorityA - priorityB;
    }
    const streamsA = Number.isFinite(Number(a?.activeStreams)) ? Number(a.activeStreams) : 0;
    const streamsB = Number.isFinite(Number(b?.activeStreams)) ? Number(b.activeStreams) : 0;
    if (streamsA !== streamsB) {
      return streamsA - streamsB;
    }
    const latencyA = Number.isFinite(Number(a?.latencyMs)) ? Number(a.latencyMs) : Number.MAX_SAFE_INTEGER;
    const latencyB = Number.isFinite(Number(b?.latencyMs)) ? Number(b.latencyMs) : Number.MAX_SAFE_INTEGER;
    if (latencyA !== latencyB) {
      return latencyA - latencyB;
    }
    return String(a?.deviceId || "").localeCompare(String(b?.deviceId || ""));
  });
}

async function runWithConcurrency(items, concurrency, worker) {
  const list = Array.isArray(items) ? items : [];
  const limit = Math.max(1, Math.trunc(Number(concurrency) || 24));
  let cursor = 0;

  async function next() {
    while (cursor < list.length) {
      const index = cursor;
      cursor += 1;
      await worker(list[index], index);
    }
  }

  const workers = [];
  for (let i = 0; i < Math.min(limit, list.length); i += 1) {
    workers.push(next());
  }
  await Promise.all(workers);
}

async function probePairedCandidate(pairedPhone, ip, port, { timeoutMs, fetchImpl, pingImpl = pingPhone, statusImpl = getStatus }) {
  try {
    const ping = await pingImpl(ip, port, { timeoutMs, fetchImpl });
    if (!ping || (ping.deviceId && String(ping.deviceId) !== pairedPhone.deviceId)) {
      return null;
    }
    let engineReady = typeof ping.engineReady === "boolean" ? ping.engineReady : null;
    let activeStreams = Number.isFinite(Number(ping.activeStreams)) ? Number(ping.activeStreams) : null;
    let statusPayload = null;

    if ((engineReady === null || activeStreams === null) && pairedPhone.token) {
      try {
        statusPayload = await statusImpl(
          { ...pairedPhone, lastIp: ip, port },
          { timeoutMs: Math.max(timeoutMs, 800), fetchImpl }
        );
        if (engineReady === null) {
          engineReady = Boolean(statusPayload?.engineReady ?? statusPayload?.torrServerReady ?? statusPayload?.ready);
        }
        if (activeStreams === null) {
          activeStreams = Number.isFinite(Number(statusPayload?.activeStreams)) ? Number(statusPayload.activeStreams) : 0;
        }
      } catch (_) {}
    }

    return {
      ...pairedPhone,
      name: String(ping.deviceName || ping.name || pairedPhone.name || "Android Phone").trim(),
      lastIp: ip,
      port: Number(ping.port || port || DEFAULT_RELAY_PORT),
      engineReady: engineReady === null ? true : Boolean(engineReady),
      activeStreams: activeStreams === null ? 0 : Math.max(0, activeStreams),
      latencyMs: Number.isFinite(Number(ping.latencyMs)) ? Number(ping.latencyMs) : 0,
      version: ping.version || statusPayload?.version || "",
      status: statusPayload || null
    };
  } catch (_) {
    return null;
  }
}

export async function findReadyPairedPhone({
  excludeDeviceIds = [],
  allowSubnetScan = true,
  pingTimeoutMs = 1200,
  scanTimeoutMs = 800,
  concurrency = 24,
  subnetPrefix = "",
  fetchImpl,
  store = RelaySettingsStore,
  runtime = globalThis,
  pingImpl = pingPhone,
  statusImpl = getStatus
} = {}) {
  const startedAt = Date.now();
  const settings = store && typeof store.get === "function" ? store.get() : { pairedPhones: [] };
  const excludeSet = new Set((Array.isArray(excludeDeviceIds) ? excludeDeviceIds : []).map((id) => String(id || "").trim()));
  const candidates = (settings.pairedPhones || []).filter((phone) => phone?.deviceId && !excludeSet.has(phone.deviceId));

  if (!candidates.length) {
    const emptyResult = {
      selected: null,
      online: [],
      scannedSubnet: null,
      elapsedMs: Math.max(0, Date.now() - startedAt)
    };
    lastDiscoveryResult = emptyResult;
    return emptyResult;
  }

  // Layer 1: Fast parallel ping to all paired phones' last-known IP:port.
  const layer1Matches = await Promise.all(
    candidates.map((phone) =>
      phone.lastIp
        ? probePairedCandidate(phone, phone.lastIp, phone.port || DEFAULT_RELAY_PORT, {
            timeoutMs: pingTimeoutMs,
            fetchImpl,
            pingImpl,
            statusImpl
          })
        : Promise.resolve(null)
    )
  );

  const onlineByDeviceId = new Map();
  layer1Matches.filter(Boolean).forEach((match) => {
    onlineByDeviceId.set(match.deviceId, match);
    if (store && typeof store.updatePhoneIp === "function") {
      store.updatePhoneIp(match.deviceId, match.lastIp, match.port);
    }
  });

  let scannedSubnet = null;

  // Layer 2: Bounded /24 subnet rediscovery if no paired phone responded at its last IP.
  if (onlineByDeviceId.size === 0 && allowSubnetScan) {
    const prefixes = subnetPrefix && isValidIpv4Prefix(subnetPrefix)
      ? [String(subnetPrefix).trim()]
      : detectLocalSubnetPrefixes({ pairedPhones: candidates, store, runtime });
    const pairedById = new Map(candidates.map((phone) => [phone.deviceId, phone]));
    const triedIps = new Set(candidates.map((phone) => phone.lastIp).filter(Boolean));

    for (const prefix of prefixes) {
      scannedSubnet = prefix;
      const hosts = buildPrioritizedHostList(prefix).filter((ip) => !triedIps.has(ip));
      await runWithConcurrency(hosts, concurrency, async (ip) => {
        try {
          const ping = await pingImpl(ip, DEFAULT_RELAY_PORT, { timeoutMs: scanTimeoutMs, fetchImpl });
          const deviceId = String(ping?.deviceId || "").trim();
          const paired = deviceId ? pairedById.get(deviceId) : null;
          if (!paired) {
            return;
          }
          const enriched = await probePairedCandidate(
            paired,
            ip,
            Number(ping.port || paired.port || DEFAULT_RELAY_PORT),
            {
              timeoutMs: scanTimeoutMs,
              fetchImpl,
              pingImpl: async () => ping,
              statusImpl
            }
          );
          if (!enriched) {
            return;
          }
          onlineByDeviceId.set(enriched.deviceId, enriched);
          if (store && typeof store.updatePhoneIp === "function") {
            store.updatePhoneIp(enriched.deviceId, enriched.lastIp, enriched.port);
          }
        } catch (_) {}
      });
      if (onlineByDeviceId.size > 0) {
        break;
      }
    }
  }

  const online = rankOnlinePhones(Array.from(onlineByDeviceId.values()));
  const result = {
    selected: online[0] || null,
    online,
    scannedSubnet,
    elapsedMs: Math.max(0, Date.now() - startedAt)
  };
  lastDiscoveryResult = result;
  return result;
}

export async function discoverAllLanPhones({
  subnetPrefix = "",
  concurrency = 12,
  scanTimeoutMs = 900,
  onProgress = null,
  signal = null,
  fetchImpl,
  store = RelaySettingsStore,
  runtime = globalThis,
  pingImpl = pingPhone
} = {}) {
  const settings = store && typeof store.get === "function" ? store.get() : { pairedPhones: [] };
  const pairedIds = new Set((settings.pairedPhones || []).map((phone) => String(phone?.deviceId || "").trim()));
  const prefixes =
    subnetPrefix && isValidIpv4Prefix(subnetPrefix)
      ? [String(subnetPrefix).trim()]
      : detectLocalSubnetPrefixes({ pairedPhones: settings.pairedPhones || [], store, runtime });

  const foundById = new Map();
  let matchedSubnetPrefix = "";

  for (const prefix of prefixes) {
    if (signal?.aborted || foundById.size > 0) {
      break;
    }
    const hosts = buildPrioritizedHostList(prefix);
    let scanned = 0;

    await runWithConcurrency(hosts, concurrency, async (ip) => {
      if (signal?.aborted) {
        return;
      }
      try {
        const ping = await pingImpl(ip, DEFAULT_RELAY_PORT, { timeoutMs: scanTimeoutMs, fetchImpl, signal });
        const deviceId = String(ping?.deviceId || "").trim();
        if (deviceId) {
          if (!matchedSubnetPrefix) {
            matchedSubnetPrefix = prefix;
          }
          foundById.set(deviceId, {
            deviceId,
            name: String(ping.deviceName || ping.name || "Android Phone").trim(),
            ip,
            lastIp: ip,
            port: Number(ping.port || DEFAULT_RELAY_PORT),
            engineReady: Boolean(ping.engineReady),
            activeStreams: Number.isFinite(Number(ping.activeStreams)) ? Number(ping.activeStreams) : 0,
            latencyMs: Number.isFinite(Number(ping.latencyMs)) ? Number(ping.latencyMs) : 0,
            pairingRequired: ping.pairingRequired !== false,
            paired: pairedIds.has(deviceId),
            version: ping.version || ""
          });
        }
      } catch (_) {}
      scanned += 1;
      if (!signal?.aborted && typeof onProgress === "function") {
        onProgress({ scanned, total: hosts.length, foundCount: foundById.size, subnetPrefix: prefix });
      }
    });
  }

  if (foundById.size > 0 && !signal?.aborted && matchedSubnetPrefix && store && typeof store.set === "function") {
    store.set({ lastSubnetPrefix: matchedSubnetPrefix });
  }

  return Array.from(foundById.values()).sort((a, b) => a.latencyMs - b.latencyMs);
}

export function warmUp(options = {}) {
  const now = Date.now();
  const force = options?.force === true;
  if (!force && warmUpInFlight) {
    return warmUpInFlight;
  }
  if (!force && now - lastWarmUpAt < WARMUP_DEBOUNCE_MS) {
    return Promise.resolve(lastDiscoveryResult);
  }
  lastWarmUpAt = now;
  warmUpInFlight = findReadyPairedPhone({
    allowSubnetScan: false,
    ...options
  })
    .catch(() => lastDiscoveryResult)
    .finally(() => {
      warmUpInFlight = null;
    });
  return warmUpInFlight;
}

export function getLastDiscovery() {
  return lastDiscoveryResult;
}

export function resetDiscoveryState() {
  lastDiscoveryResult = null;
  lastWarmUpAt = 0;
  warmUpInFlight = null;
}
