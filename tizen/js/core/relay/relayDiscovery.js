import {
  DEFAULT_RELAY_PORT,
  discoverViaLocalUdpService,
  fetchLocalNetworkInfo,
  getStatus,
  pingPhone
} from "./relayProtocol.js";
import { RelayPerformanceStore } from "./relayPerformanceStore.js";
import { RelaySettingsStore, extractIpv4SubnetPrefix } from "./relaySettingsStore.js";

const WARMUP_DEBOUNCE_MS = 10000;
const DEFAULT_SUBNET_PREFIXES = ["192.168.1", "192.168.0"];
const MAX_SMART_SCAN_HOSTS = 1022;

let lastDiscoveryResult = null;
let lastWarmUpAt = 0;
let warmUpInFlight = null;

function isPrivateIpv4Octets(first, second) {
  if (first === 10) return true;
  if (first === 172 && second >= 16 && second <= 31) return true;
  if (first === 192 && second === 168) return true;
  return false;
}

function parseIpv4(ip) {
  const parts = String(ip || "")
    .trim()
    .split(".");
  if (parts.length !== 4) return null;
  const nums = parts.map((p) => Number(p));
  if (nums.some((n, i) => !Number.isInteger(n) || n < 0 || n > 255 || !/^\d{1,3}$/.test(parts[i]))) {
    return null;
  }
  return nums;
}

function ipv4ToUint(parts) {
  return (((parts[0] << 24) >>> 0) + ((parts[1] << 16) >>> 0) + ((parts[2] << 8) >>> 0) + (parts[3] >>> 0)) >>> 0;
}

function uintToIpv4(val) {
  return `${(val >>> 24) & 255}.${(val >>> 16) & 255}.${(val >>> 8) & 255}.${val & 255}`;
}

function netmaskToPrefixLength(netmask) {
  const parts = parseIpv4(netmask);
  if (!parts) return 24;
  let bits = ipv4ToUint(parts);
  let len = 0;
  let seenZero = false;
  for (let i = 31; i >= 0; i -= 1) {
    const bit = (bits >>> i) & 1;
    if (bit === 1) {
      if (seenZero) return 24;
      len += 1;
    } else {
      seenZero = true;
    }
  }
  return len >= 8 && len <= 30 ? len : 24;
}

function isValidIpv4Prefix(value) {
  const parts = String(value || "")
    .trim()
    .split(".");
  if (parts.length !== 3) return false;
  const nums = parts.map((part) => Number(part));
  if (nums.some((num, idx) => !Number.isInteger(num) || num < 0 || num > 255 || !/^\d{1,3}$/.test(parts[idx]))) {
    return false;
  }
  return isPrivateIpv4Octets(nums[0], nums[1]);
}

function computeNetworkBroadcast(ip, subnetMask = "255.255.255.0") {
  const ipP = parseIpv4(ip);
  const maskP = parseIpv4(subnetMask) || [255, 255, 255, 0];
  if (!ipP) return "";
  const ipU = ipv4ToUint(ipP);
  const maskU = ipv4ToUint(maskP);
  return uintToIpv4((ipU & maskU) | (~maskU >>> 0));
}

export function getTvNetworkProfile({ runtime = globalThis, store = RelaySettingsStore } = {}) {
  const netApi = runtime?.webapis?.network || null;
  let ip = "";
  let subnetMask = "";
  let gateway = "";
  let tvName = "";
  let connectionType = -1;
  let wifiFrequency = null;
  let wifiSignalLevel = null;
  let connectedToGateway = null;

  try { ip = String(netApi?.getIp?.() || "").trim(); } catch (_) {}
  try { subnetMask = String(netApi?.getSubnetMask?.() || "").trim(); } catch (_) {}
  try { gateway = String(netApi?.getGateway?.() || "").trim(); } catch (_) {}
  try { tvName = String(netApi?.getTVName?.() || "").trim(); } catch (_) {}
  try {
    const ct = netApi?.getActiveConnectionType?.();
    if (ct !== undefined && ct !== null) connectionType = Number(ct);
  } catch (_) {}
  try {
    const freq = netApi?.getWiFiFrequency?.();
    if (freq !== undefined && freq !== null && freq !== "") wifiFrequency = freq;
  } catch (_) {}
  try {
    const lvl = netApi?.getWiFiSignalStrengthLevel?.();
    if (lvl !== undefined && lvl !== null && Number.isFinite(Number(lvl))) wifiSignalLevel = Number(lvl);
  } catch (_) {}
  try {
    const cg = netApi?.isConnectedToGateway?.();
    if (typeof cg === "boolean") connectedToGateway = cg;
  } catch (_) {}

  const settings = store && typeof store.get === "function" ? store.get() : null;
  const livePrefix = extractIpv4SubnetPrefix(ip);
  const sameAsSavedSubnet = !livePrefix || (settings?.lastSubnetPrefix && livePrefix === settings.lastSubnetPrefix);
  // Bug #1 fix: never reuse a saved subnet mask or gateway from a different subnet on a live TV IP.
  if (!subnetMask && sameAsSavedSubnet && settings?.lastSubnetMask) subnetMask = settings.lastSubnetMask;
  if (!gateway && sameAsSavedSubnet && settings?.lastGateway) gateway = settings.lastGateway;

  const prefix = livePrefix || settings?.lastSubnetPrefix || "";
  const prefixLength = subnetMask ? netmaskToPrefixLength(subnetMask) : 24;
  const broadcast = ip ? computeNetworkBroadcast(ip, subnetMask || "255.255.255.0") : "";

  return {
    ip,
    subnetMask: subnetMask || "255.255.255.0",
    prefixLength,
    prefix,
    gateway,
    broadcast,
    tvName: tvName || settings?.tvName || "Samsung Tizen TV",
    connectionType,
    wifiFrequency,
    wifiSignalLevel,
    connectedToGateway
  };
}

export function buildPrioritizedHostList(subnetPrefix) {
  const prefix = String(subnetPrefix || "").trim();
  if (!isValidIpv4Prefix(prefix)) return [];
  const hosts = [];
  for (let i = 100; i <= 199; i += 1) hosts.push(`${prefix}.${i}`);
  for (let i = 2; i <= 99; i += 1) hosts.push(`${prefix}.${i}`);
  for (let i = 200; i <= 254; i += 1) hosts.push(`${prefix}.${i}`);
  hosts.push(`${prefix}.1`);
  return hosts;
}

/**
 * Builds a CIDR-aware scan list capped at MAX_SMART_SCAN_HOSTS (1022),
 * strictly obeying /22, /23, /24, /25..30 host boundaries and prioritizing DHCP ranges across slices.
 */
export function buildSmartHostList(tvProfile = {}, { pairedPhones = [], maxHosts = MAX_SMART_SCAN_HOSTS } = {}) {
  const cap = Math.max(16, Math.min(MAX_SMART_SCAN_HOSTS, Number(maxHosts) || MAX_SMART_SCAN_HOSTS));
  const skip = new Set();
  if (tvProfile?.ip) skip.add(String(tvProfile.ip).trim());
  if (tvProfile?.gateway) skip.add(String(tvProfile.gateway).trim());

  const out = [];
  const seen = new Set();
  const pushIp = (ip) => {
    const clean = String(ip || "").trim();
    if (!clean || skip.has(clean) || seen.has(clean)) return false;
    if (out.length >= cap) return false;
    seen.add(clean);
    out.push(clean);
    return true;
  };

  const tvPrefix = tvProfile?.prefix || extractIpv4SubnetPrefix(tvProfile?.ip || "");
  const ipP = parseIpv4(tvProfile?.ip || "");
  const prefixLen = Math.max(8, Math.min(30, Number(tvProfile?.prefixLength) || 24));

  if (ipP && isPrivateIpv4Octets(ipP[0], ipP[1])) {
    const maskU = (0xffffffff << (32 - prefixLen)) >>> 0;
    const tvU = ipv4ToUint(ipP);
    const netU = (tvU & maskU) >>> 0;
    const bcastU = (netU | (~maskU >>> 0)) >>> 0;
    const pushIfHost = (hostU) => {
      if (hostU > netU && hostU < bcastU) {
        pushIp(uintToIpv4(hostU >>> 0));
      }
    };

    // Stale DHCP history must not consume the scan budget or escape this subnet.
    const addKnown = (ip) => {
      const parts = parseIpv4(ip);
      if (parts && isPrivateIpv4Octets(parts[0], parts[1])) pushIfHost(ipv4ToUint(parts));
    };
    for (const phone of pairedPhones || []) {
      addKnown(phone?.lastIp);
      if (Array.isArray(phone?.ipHistory)) phone.ipHistory.forEach(addKnown);
    }

    if (prefixLen > 24) {
      // Bug #3 fix: for /25../30 strictly stay inside (netU, bcastU) and exclude subnet network/broadcast.
      const basePrefix = `${ipP[0]}.${ipP[1]}.${ipP[2]}`;
      if (isValidIpv4Prefix(basePrefix)) {
        const netLast = netU & 255;
        const bcastLast = bcastU & 255;
        for (let i = 100; i <= 199 && out.length < cap; i += 1) {
          if (i > netLast && i < bcastLast) pushIp(`${basePrefix}.${i}`);
        }
        for (let i = 2; i <= 99 && out.length < cap; i += 1) {
          if (i > netLast && i < bcastLast) pushIp(`${basePrefix}.${i}`);
        }
        for (let i = 200; i <= 254 && out.length < cap; i += 1) {
          if (i > netLast && i < bcastLast) pushIp(`${basePrefix}.${i}`);
        }
        if (1 > netLast && 1 < bcastLast) pushIp(`${basePrefix}.1`);
      }
      return out;
    }

    if (prefixLen === 24) {
      if (tvPrefix && isValidIpv4Prefix(tvPrefix)) {
        buildPrioritizedHostList(tvPrefix).forEach(pushIp);
      }
      return out;
    }

    // Bug #3 fix: for /22, /23 (prefixLen < 24), prioritize DHCP tiers across all slices outward from tvSlice
    // so /22 never starves its 4th slice, and include valid intermediate .0/.255 host addresses.
    const tvSlice = (tvU >>> 8) & 0xffffff;
    const firstSlice = (netU >>> 8) & 0xffffff;
    const lastSlice = (bcastU >>> 8) & 0xffffff;
    const slices = [tvSlice];
    for (let offset = 1; offset <= (lastSlice - firstSlice) && slices.length < 16; offset += 1) {
      if (tvSlice + offset <= lastSlice) slices.push(tvSlice + offset);
      if (tvSlice - offset >= firstSlice) slices.push(tvSlice - offset);
    }

    const validSlices = slices.filter((s) => isPrivateIpv4Octets((s >>> 16) & 255, (s >>> 8) & 255));
    // Tier 1: DHCP range (.100-.199) on every slice
    for (const s of validSlices) {
      if (out.length >= cap) break;
      const base = (s << 8) >>> 0;
      for (let i = 100; i <= 199 && out.length < cap; i += 1) pushIfHost((base + i) >>> 0);
    }
    // Tier 2: .2-.99 on every slice
    for (const s of validSlices) {
      if (out.length >= cap) break;
      const base = (s << 8) >>> 0;
      for (let i = 2; i <= 99 && out.length < cap; i += 1) pushIfHost((base + i) >>> 0);
    }
    // Tier 3: .200-.254, .1, and valid intermediate .0 / .255 hosts
    for (const s of validSlices) {
      if (out.length >= cap) break;
      const base = (s << 8) >>> 0;
      for (let i = 200; i <= 254 && out.length < cap; i += 1) pushIfHost((base + i) >>> 0);
      pushIfHost((base + 1) >>> 0);
      pushIfHost(base >>> 0);
      pushIfHost((base + 255) >>> 0);
    }
    return out;
  }

  // Seed with paired phones' lastIp & ipHistory first
  (Array.isArray(pairedPhones) ? pairedPhones : []).forEach((phone) => {
    if (phone?.lastIp) pushIp(phone.lastIp);
    if (Array.isArray(phone?.ipHistory)) {
      phone.ipHistory.forEach(pushIp);
    }
  });

  if (tvPrefix && isValidIpv4Prefix(tvPrefix)) {
    buildPrioritizedHostList(tvPrefix).forEach(pushIp);
  }
  return out;
}

export function detectLocalSubnetPrefixes({ pairedPhones = [], store = RelaySettingsStore, runtime = globalThis, tvProfile = null } = {}) {
  const prefixes = [];
  const addPrefix = (candidate) => {
    const normalized = isValidIpv4Prefix(candidate) ? String(candidate).trim() : extractIpv4SubnetPrefix(candidate);
    if (normalized && !prefixes.includes(normalized)) {
      prefixes.push(normalized);
    }
  };

  try {
    const tvIp = runtime?.webapis?.network?.getIp?.();
    if (tvIp) addPrefix(tvIp);
  } catch (_) {}

  // Bug #1 fix: honor live network-info tvProfile when webapis.network.getIp() is unavailable.
  if (tvProfile?.ip) addPrefix(tvProfile.ip);
  if (tvProfile?.prefix) addPrefix(tvProfile.prefix);

  try {
    const settings = store && typeof store.get === "function" ? store.get() : null;
    if (settings?.lastSubnetPrefix) addPrefix(settings.lastSubnetPrefix);
    const phones = Array.isArray(pairedPhones) && pairedPhones.length ? pairedPhones : settings?.pairedPhones || [];
    phones.forEach((phone) => {
      if (phone?.lastIp) addPrefix(phone.lastIp);
      if (Array.isArray(phone?.ipHistory)) phone.ipHistory.forEach(addPrefix);
    });
  } catch (_) {}

  DEFAULT_SUBNET_PREFIXES.forEach(addPrefix);
  return prefixes;
}

export function detectLocalSubnetPrefix(options = {}) {
  return detectLocalSubnetPrefixes(options)[0] || DEFAULT_SUBNET_PREFIXES[0];
}

export function isReadyRelay(phone) {
  return phone?.engineReady === true && ![phone.thermalStatus, phone.status?.thermalStatus]
    .some((value) => ["CRITICAL", "EMERGENCY", "SHUTDOWN"].includes(String(value || "").trim().toUpperCase()));
}

export function scorePhone(phone = {}, { perfStore = RelayPerformanceStore } = {}) {
  if (!phone) return -10000;
  let score = phone.engineReady ? 1000 : 0;

  // User priority (lower number = higher preference); kept dominant under normal 1-2 stream load
  const priority = Number.isFinite(Number(phone.priority)) ? Number(phone.priority) : 10;
  score += Math.max(0, 900 - priority * 150);

  // Active stream load penalty
  const streams = Math.max(0, Number(phone.activeStreams) || 0);
  score -= streams * 60;

  // Thermal penalty
  const thermal = String(phone.thermalStatus || phone.status?.thermalStatus || "OK").toUpperCase();
  if (thermal === "CRITICAL" || thermal === "EMERGENCY" || thermal === "SHUTDOWN") {
    score -= 350;
  } else if (thermal === "SEVERE") {
    score -= 200;
  } else if (thermal === "MODERATE") {
    score -= 60;
  }

  // Battery penalty when unplugged and low
  const batteryPct = Number(phone.batteryPct ?? phone.status?.batteryPct ?? -1);
  const charging = Boolean(phone.charging ?? phone.status?.charging ?? false);
  if (Number.isFinite(batteryPct) && batteryPct >= 0 && !charging) {
    if (batteryPct <= 15) score -= 180;
    else if (batteryPct <= 25) score -= 60;
  }

  // Latency penalty
  const latencyMs = Number(phone.latencyMs);
  if (Number.isFinite(latencyMs) && latencyMs > 0) {
    score -= Math.min(80, latencyMs / 5);
  }

  // Historical reliability bonus (0..100 -> -60..+60 points)
  if (perfStore && typeof perfStore.getReliabilityScore === "function" && phone.deviceId) {
    const reliability = Number(perfStore.getReliabilityScore(phone.deviceId));
    if (Number.isFinite(reliability)) {
      score += (Math.max(0, Math.min(100, reliability)) - 50) * 1.2;
    }
  }

  return Math.round(score);
}

export function rankOnlinePhones(phones = [], { perfStore = RelayPerformanceStore } = {}) {
  return phones.slice().sort((a, b) => {
    const scoreA = scorePhone(a, { perfStore });
    const scoreB = scorePhone(b, { perfStore });
    if (scoreA !== scoreB) return scoreB - scoreA;
    const latencyA = Number.isFinite(Number(a?.latencyMs)) ? Number(a.latencyMs) : Number.MAX_SAFE_INTEGER;
    const latencyB = Number.isFinite(Number(b?.latencyMs)) ? Number(b.latencyMs) : Number.MAX_SAFE_INTEGER;
    if (latencyA !== latencyB) return latencyA - latencyB;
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

async function enrichPairedMatch(pairedPhone, ping, ip, port, { timeoutMs, fetchImpl, statusImpl = getStatus }) {
  let engineReady = typeof ping.engineReady === "boolean" ? ping.engineReady : null;
  let activeStreams = Number.isFinite(Number(ping.activeStreams)) ? Number(ping.activeStreams) : null;
  let statusPayload = null;

  if ((engineReady === null || activeStreams === null) && pairedPhone.token && typeof statusImpl === "function") {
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
    thermalStatus: String(ping.thermalStatus || statusPayload?.thermalStatus || "OK"),
    batteryPct: Number.isFinite(Number(ping.batteryPct)) ? Number(ping.batteryPct) : (statusPayload?.batteryPct ?? -1),
    charging: Boolean(ping.charging ?? statusPayload?.charging ?? false),
    apiRevision: Number(ping.apiRevision) || 1,
    version: ping.relayVersion || ping.version || statusPayload?.appVersion || statusPayload?.version || "",
    capabilities: Array.isArray(ping.capabilities) ? ping.capabilities.slice() : [],
    status: statusPayload || null
  };
}

function createDiagnosticsSummary({ tvProfile, udpCount = 0, layer1Count = 0, layer2Scanned = 0, online = [], elapsedMs = 0 }) {
  const readyCount = online.filter(isReadyRelay).length;
  let reason = "OK";
  if (tvProfile && tvProfile.connectedToGateway === false) {
    reason = "TV_OFFLINE";
  } else if (online.length === 0) {
    reason = "NO_PHONES_FOUND";
  } else if (readyCount === 0) {
    reason = "PHONES_FOUND_ENGINE_NOT_READY";
  }
  return {
    reason,
    tvIp: tvProfile?.ip || "",
    subnetMask: tvProfile?.subnetMask || "",
    prefixLength: tvProfile?.prefixLength || 24,
    gateway: tvProfile?.gateway || "",
    wifiFrequency: tvProfile?.wifiFrequency ?? null,
    wifiSignalLevel: tvProfile?.wifiSignalLevel ?? null,
    udpFound: udpCount,
    layer1Matched: layer1Count,
    layer2Scanned,
    onlineCount: online.length,
    readyCount,
    elapsedMs
  };
}

export async function findReadyPairedPhone({
  excludeDeviceIds = [],
  allowSubnetScan = true,
  allowUdpDiscovery = true,
  pingTimeoutMs = 1200,
  scanTimeoutMs = 800,
  udpTimeoutMs = 900,
  concurrency = 24,
  subnetPrefix = "",
  onDeviceFound = null,
  fetchImpl,
  store = RelaySettingsStore,
  perfStore = RelayPerformanceStore,
  runtime = globalThis,
  pingImpl = pingPhone,
  statusImpl = getStatus,
  udpDiscoverImpl = discoverViaLocalUdpService,
  networkInfoImpl = fetchLocalNetworkInfo
} = {}) {
  const startedAt = Date.now();
  const settings = store && typeof store.get === "function" ? store.get() : { pairedPhones: [] };
  const excludeSet = new Set((Array.isArray(excludeDeviceIds) ? excludeDeviceIds : []).map((id) => String(id || "").trim()));
  const candidates = (settings.pairedPhones || []).filter((phone) => phone?.deviceId && !excludeSet.has(phone.deviceId));

  const tvProfile = getTvNetworkProfile({ runtime, store });
  if (!tvProfile.ip && typeof networkInfoImpl === "function") {
    try {
      const info = await networkInfoImpl({ fetchImpl, timeoutMs: 400 });
      if (info?.primary?.ip) {
        tvProfile.ip = info.primary.ip;
        tvProfile.subnetMask = info.primary.netmask || tvProfile.subnetMask;
        tvProfile.prefixLength = netmaskToPrefixLength(tvProfile.subnetMask);
        tvProfile.prefix = extractIpv4SubnetPrefix(info.primary.ip) || tvProfile.prefix;
        tvProfile.broadcast = computeNetworkBroadcast(tvProfile.ip, tvProfile.subnetMask);
      }
    } catch (_) {}
  }

  if (!candidates.length) {
    const emptyResult = {
      selected: null,
      online: [],
      scannedSubnet: null,
      elapsedMs: Math.max(0, Date.now() - startedAt),
      diagnostics: createDiagnosticsSummary({ tvProfile, elapsedMs: Math.max(0, Date.now() - startedAt) })
    };
    lastDiscoveryResult = emptyResult;
    return emptyResult;
  }

  const pairedById = new Map(candidates.map((phone) => [phone.deviceId, phone]));
  const onlineByDeviceId = new Map();
  const triedIps = new Set();

  const recordMatch = async (ping, ip, fallbackPort, timeoutMs) => {
    const deviceId = String(ping?.deviceId || "").trim();
    if (!deviceId || !pairedById.has(deviceId)) return null;
    const paired = pairedById.get(deviceId);
    const port = Number(ping.port || fallbackPort || paired.port || DEFAULT_RELAY_PORT);
    const enriched = await enrichPairedMatch(paired, ping, ip, port, { timeoutMs, fetchImpl, statusImpl });
    const prev = onlineByDeviceId.get(deviceId);
    if (!prev || (!prev.engineReady && enriched.engineReady) || enriched.latencyMs < prev.latencyMs) {
      onlineByDeviceId.set(deviceId, enriched);
      if (store && typeof store.updatePhoneIp === "function") {
        store.updatePhoneIp(enriched.deviceId, enriched.lastIp, enriched.port);
      }
      if (typeof onDeviceFound === "function") {
        try { onDeviceFound(enriched); } catch (_) {}
      }
    }
    return enriched;
  };

  // Layer 1: Fast parallel ping to ALL known IPs (lastIp + ipHistory) of all paired phones.
  // Crucially, match ANY paired deviceId that responds at an IP — fixes mutual DHCP IP swaps!
  const knownTargets = [];
  const seenTargetKey = new Set();
  candidates.forEach((phone) => {
    const ips = [];
    if (phone.lastIp) ips.push(phone.lastIp);
    if (Array.isArray(phone.ipHistory)) ips.push(...phone.ipHistory);
    const port = phone.port || DEFAULT_RELAY_PORT;
    ips.forEach((ip) => {
      const key = `${ip}:${port}`;
      if (!ip || seenTargetKey.has(key)) return;
      seenTargetKey.add(key);
      triedIps.add(ip);
      knownTargets.push({ ip, port });
    });
  });

  await Promise.all(
    knownTargets.map(async ({ ip, port }) => {
      try {
        const ping = await pingImpl(ip, port, { timeoutMs: pingTimeoutMs, fetchImpl });
        if (ping?.deviceId) {
          await recordMatch(ping, ip, port, pingTimeoutMs);
        }
      } catch (_) {}
    })
  );

  const layer1Count = onlineByDeviceId.size;
  const hasReadyPhone = () => Array.from(onlineByDeviceId.values()).some(isReadyRelay);

  // Layer 0 (fallback fast path): Local Node UDP v2 broadcast probe when no ready phone yet.
  let udpCount = 0;
  if (!hasReadyPhone() && allowUdpDiscovery && typeof udpDiscoverImpl === "function") {
    try {
      const udpDevices = await udpDiscoverImpl({
        timeoutMs: udpTimeoutMs,
        fetchImpl,
        targets: tvProfile.broadcast ? [tvProfile.broadcast] : []
      });
      if (Array.isArray(udpDevices)) {
        for (const dev of udpDevices) {
          const devId = String(dev?.deviceId || "").trim();
          if (!devId || !pairedById.has(devId) || !dev?.ip) continue;
          udpCount += 1;
          await recordMatch(dev, dev.ip, dev.port || DEFAULT_RELAY_PORT, pingTimeoutMs);
        }
      }
    } catch (_) {}
  }

  // Layer 2: Smart CIDR-aware subnet scan whenever NO *READY* phone has been found yet.
  // Fixes the bug where an unready phone blocked discovering a ready backup phone!
  let scannedSubnet = null;
  let layer2Scanned = 0;
  if (!hasReadyPhone() && allowSubnetScan) {
    let hosts =
      subnetPrefix && isValidIpv4Prefix(subnetPrefix)
        ? buildPrioritizedHostList(subnetPrefix).filter((ip) => !triedIps.has(ip))
        : buildSmartHostList(tvProfile, { pairedPhones: candidates }).filter((ip) => !triedIps.has(ip));

    if (!hosts.length) {
      const fallbackPrefix = detectLocalSubnetPrefix({ pairedPhones: candidates, store, runtime, tvProfile });
      hosts = buildPrioritizedHostList(fallbackPrefix).filter((ip) => !triedIps.has(ip));
    }

    scannedSubnet = subnetPrefix && isValidIpv4Prefix(subnetPrefix)
      ? subnetPrefix
      : (tvProfile.prefix ? `${tvProfile.prefix}.0/${tvProfile.prefixLength}` : detectLocalSubnetPrefix({ pairedPhones: candidates, store, runtime, tvProfile }));

    await runWithConcurrency(hosts, concurrency, async (ip) => {
      // Stop scanning as soon as any ready paired phone is found so an offline
      // backup phone never stalls discovery for 20-40 seconds across the whole subnet.
      if (hasReadyPhone()) {
        return;
      }
      layer2Scanned += 1;
      try {
        const ping = await pingImpl(ip, DEFAULT_RELAY_PORT, { timeoutMs: scanTimeoutMs, fetchImpl });
        if (ping?.deviceId) {
          await recordMatch(ping, ip, Number(ping.port || DEFAULT_RELAY_PORT), scanTimeoutMs);
        }
      } catch (_) {}
    });
  }

  const online = rankOnlinePhones(Array.from(onlineByDeviceId.values()), { perfStore });
  const elapsedMs = Math.max(0, Date.now() - startedAt);
  const result = {
    // Bug #4 fix: never select a phone whose torrent engine is not ready.
    selected: online.find(isReadyRelay) || null,
    online,
    scannedSubnet,
    elapsedMs,
    diagnostics: createDiagnosticsSummary({ tvProfile, udpCount, layer1Count, layer2Scanned, online, elapsedMs })
  };
  lastDiscoveryResult = result;
  return result;
}

export async function discoverAllLanPhones({
  subnetPrefix = "",
  concurrency = 16,
  scanTimeoutMs = 800,
  udpTimeoutMs = 1000,
  allowUdpDiscovery = true,
  onProgress = null,
  onDeviceFound = null,
  signal = null,
  fetchImpl,
  store = RelaySettingsStore,
  runtime = globalThis,
  pingImpl = pingPhone,
  udpDiscoverImpl = discoverViaLocalUdpService,
  networkInfoImpl = fetchLocalNetworkInfo
} = {}) {
  const settings = store && typeof store.get === "function" ? store.get() : { pairedPhones: [] };
  const pairedIds = new Set((settings.pairedPhones || []).map((phone) => String(phone?.deviceId || "").trim()));
  const tvProfile = getTvNetworkProfile({ runtime, store });
  if (!tvProfile.ip && typeof networkInfoImpl === "function") {
    try {
      const info = await networkInfoImpl({ fetchImpl, timeoutMs: 400 });
      if (info?.primary?.ip) {
        tvProfile.ip = info.primary.ip;
        tvProfile.subnetMask = info.primary.netmask || tvProfile.subnetMask;
        tvProfile.prefixLength = netmaskToPrefixLength(tvProfile.subnetMask);
        tvProfile.prefix = extractIpv4SubnetPrefix(info.primary.ip) || tvProfile.prefix;
        tvProfile.broadcast = computeNetworkBroadcast(tvProfile.ip, tvProfile.subnetMask);
      }
    } catch (_) {}
  }

  const foundById = new Map();
  const scannedIps = new Set();
  let matchedSubnetPrefix = "";

  const registerFound = (ping, ip) => {
    const deviceId = String(ping?.deviceId || "").trim();
    if (!deviceId) return;
    if (!matchedSubnetPrefix) {
      matchedSubnetPrefix = extractIpv4SubnetPrefix(ip) || tvProfile.prefix || "";
    }
    const item = {
      deviceId,
      name: String(ping.deviceName || ping.name || "Android Phone").trim(),
      ip,
      lastIp: ip,
      port: Number(ping.port || DEFAULT_RELAY_PORT),
      engineReady: Boolean(ping.engineReady),
      activeStreams: Number.isFinite(Number(ping.activeStreams)) ? Number(ping.activeStreams) : 0,
      latencyMs: Number.isFinite(Number(ping.latencyMs)) ? Number(ping.latencyMs) : 0,
      thermalStatus: String(ping.thermalStatus || "OK"),
      batteryPct: Number.isFinite(Number(ping.batteryPct)) ? Number(ping.batteryPct) : -1,
      pairingRequired: ping.pairingRequired !== false,
      paired: pairedIds.has(deviceId),
      apiRevision: Number(ping.apiRevision) || 1,
      version: ping.relayVersion || ping.version || ""
    };
    const isNew = !foundById.has(deviceId);
    foundById.set(deviceId, item);
    if (isNew && typeof onDeviceFound === "function") {
      try { onDeviceFound(item); } catch (_) {}
    }
  };

  // Layer 0: Fast UDP v2 discovery first (near-instant when Tizen local service is up)
  if (!signal?.aborted && allowUdpDiscovery && typeof udpDiscoverImpl === "function") {
    try {
      const udpDevices = await udpDiscoverImpl({
        timeoutMs: udpTimeoutMs,
        fetchImpl,
        targets: tvProfile.broadcast ? [tvProfile.broadcast] : []
      });
      if (Array.isArray(udpDevices)) {
        for (const dev of udpDevices) {
          if (signal?.aborted) break;
          if (!dev?.deviceId || !dev?.ip) continue;
          scannedIps.add(String(dev.ip).trim());
          registerFound(dev, dev.ip);
        }
      }
    } catch (_) {}
  }

  // Layer 2: Smart CIDR-aware HTTP scan with multi-subnet fallback (handles routers with broadcast isolation).
  // Bug #2 fix: always scan the primary subnet (prefixIndex === 0) even if UDP found a device so a second
  // phone whose UDP broadcast was dropped is still discovered; only stop before secondary fallback subnets.
  const prefixes =
    subnetPrefix && isValidIpv4Prefix(subnetPrefix)
      ? [String(subnetPrefix).trim()]
      : detectLocalSubnetPrefixes({ pairedPhones: settings.pairedPhones || [], store, runtime, tvProfile });

  for (let prefixIndex = 0; prefixIndex < prefixes.length; prefixIndex += 1) {
    const prefix = prefixes[prefixIndex];
    if (signal?.aborted || (prefixIndex > 0 && foundById.size > 0)) {
      break;
    }
    const rawHosts =
      !subnetPrefix && tvProfile.prefix && prefix === tvProfile.prefix
        ? buildSmartHostList(tvProfile, { pairedPhones: settings.pairedPhones || [] })
        : buildPrioritizedHostList(prefix);
    const hosts = rawHosts.filter((ip) => {
      if (scannedIps.has(ip)) return false;
      scannedIps.add(ip);
      return true;
    });

    let scanned = 0;
    await runWithConcurrency(hosts, concurrency, async (ip) => {
      if (signal?.aborted) return;
      try {
        const ping = await pingImpl(ip, DEFAULT_RELAY_PORT, { timeoutMs: scanTimeoutMs, fetchImpl, signal });
        if (ping?.deviceId) {
          registerFound(ping, ip);
        }
      } catch (_) {}
      scanned += 1;
      if (!signal?.aborted && typeof onProgress === "function") {
        onProgress({
          scanned,
          total: hosts.length,
          foundCount: foundById.size,
          subnetPrefix: prefix
        });
      }
    });
  }

  if (foundById.size > 0 && !signal?.aborted && matchedSubnetPrefix && store && typeof store.set === "function") {
    store.set({
      lastSubnetPrefix: matchedSubnetPrefix,
      lastSubnetMask: tvProfile.subnetMask || "",
      lastGateway: tvProfile.gateway || ""
    });
  }

  return Array.from(foundById.values()).sort((a, b) => a.latencyMs - b.latencyMs);
}

export async function diagnoseLanDiscovery(options = {}) {
  const result = await findReadyPairedPhone({ allowSubnetScan: true, allowUdpDiscovery: true, ...options });
  return result.diagnostics || {
    reason: result.selected ? "OK" : "NO_PHONES_FOUND",
    onlineCount: result.online?.length || 0,
    readyCount: result.online?.filter(isReadyRelay).length || 0,
    elapsedMs: result.elapsedMs || 0
  };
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
    allowUdpDiscovery: true,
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
