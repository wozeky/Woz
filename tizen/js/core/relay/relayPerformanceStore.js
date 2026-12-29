const PERF_STORAGE_KEY = "nuvioRelayPerfProfile";
const MAX_DEVICE_PROFILES = 16;

function getDefaultStorage() {
  try {
    if (typeof globalThis.localStorage !== "undefined" && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch (_) {}
  return null;
}

function createMemoryStorage() {
  const map = new Map();
  return {
    getItem(key) {
      return map.has(key) ? map.get(key) : null;
    },
    setItem(key, value) {
      map.set(key, String(value));
    },
    removeItem(key) {
      map.delete(key);
    }
  };
}

function ewma(prev, next, alpha = 0.25) {
  const val = Number(next);
  if (!Number.isFinite(val)) {
    return Number.isFinite(Number(prev)) ? Number(prev) : 0;
  }
  const old = Number(prev);
  if (!Number.isFinite(old) || old <= 0) {
    return val;
  }
  return old * (1 - alpha) + val * alpha;
}

function computeReliabilityScore(entry = {}) {
  const totalSessions = (Number(entry.prepareOk) || 0) + (Number(entry.prepareFail) || 0);
  const successRate = totalSessions > 0 ? (Number(entry.prepareOk) || 0) / totalSessions : 0.85;
  const stalls = Math.max(0, Number(entry.stalls) || 0);
  const thermalEvents = Math.max(0, Number(entry.thermalEvents) || 0);
  const avgLatencyMs = Math.max(0, Number(entry.ewmaLatencyMs) || 0);
  const avgDlMbps = Math.max(0, Number(entry.ewmaDownloadMbps) || 0);

  let score = 55 + successRate * 35;
  score -= Math.min(28, stalls * 3.5);
  score -= Math.min(20, thermalEvents * 5);
  if (avgLatencyMs > 0) {
    score -= Math.min(18, Math.max(0, avgLatencyMs - 20) / 15);
  }
  if (avgDlMbps >= 40) {
    score += 10;
  } else if (avgDlMbps >= 15) {
    score += 5;
  }
  return Math.max(0, Math.min(100, Math.round(score)));
}

export function createRelayPerformanceStore({ storage = null, storageKey = PERF_STORAGE_KEY } = {}) {
  const mem = createMemoryStorage();
  let lastKnownAll = {};
  let persistentWriteFailed = false;

  function resolveStorage() {
    return storage || getDefaultStorage() || mem;
  }

  function readAll() {
    if (persistentWriteFailed) {
      try {
        const memRaw = mem.getItem(storageKey);
        if (memRaw) {
          const parsedMem = JSON.parse(memRaw);
          if (parsedMem && typeof parsedMem === "object" && !Array.isArray(parsedMem)) {
            return parsedMem;
          }
        }
      } catch (_) {}
      return { ...lastKnownAll };
    }
    try {
      const raw = resolveStorage().getItem(storageKey);
      if (!raw) {
        return {};
      }
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        mem.setItem(storageKey, JSON.stringify(parsed));
        lastKnownAll = { ...parsed };
        return parsed;
      }
      return {};
    } catch (_) {
      try {
        const memRaw = mem.getItem(storageKey);
        if (memRaw) {
          const parsedMem = JSON.parse(memRaw);
          if (parsedMem && typeof parsedMem === "object" && !Array.isArray(parsedMem)) {
            return parsedMem;
          }
        }
      } catch (_) {}
      return { ...lastKnownAll };
    }
  }

  function writeAll(map) {
    const keys = Object.keys(map);
    if (keys.length > MAX_DEVICE_PROFILES) {
      keys.sort((a, b) => (Number(map[b]?.updatedAt) || 0) - (Number(map[a]?.updatedAt) || 0));
      const trimmed = {};
      keys.slice(0, MAX_DEVICE_PROFILES).forEach((k) => {
        trimmed[k] = map[k];
      });
      map = trimmed;
    }
    const serialized = JSON.stringify(map);
    mem.setItem(storageKey, serialized);
    lastKnownAll = { ...map };
    try {
      resolveStorage().setItem(storageKey, serialized);
      persistentWriteFailed = false;
    } catch (_) {
      persistentWriteFailed = true;
    }
  }

  function updateEntry(deviceId, updater) {
    const id = String(deviceId || "").trim();
    if (!id) {
      return null;
    }
    const all = readAll();
    const prev = all[id] && typeof all[id] === "object"
      ? all[id]
      : {
          prepareOk: 0,
          prepareFail: 0,
          stalls: 0,
          thermalEvents: 0,
          ewmaLatencyMs: 0,
          ewmaStartupMs: 0,
          ewmaDownloadMbps: 0,
          updatedAt: 0
        };
    const next = { ...prev, updatedAt: Date.now() };
    updater(next);
    next.reliabilityScore = computeReliabilityScore(next);
    all[id] = next;
    writeAll(all);
    return { ...next };
  }

  return {
    recordPrepareResult(deviceId, { ok = true, startupMs = 0, latencyMs = 0 } = {}) {
      return updateEntry(deviceId, (entry) => {
        if (ok) {
          entry.prepareOk = (Number(entry.prepareOk) || 0) + 1;
          if (startupMs > 0) {
            entry.ewmaStartupMs = Math.round(ewma(entry.ewmaStartupMs, startupMs, 0.25));
          }
        } else {
          entry.prepareFail = (Number(entry.prepareFail) || 0) + 1;
        }
        if (latencyMs > 0) {
          entry.ewmaLatencyMs = Math.round(ewma(entry.ewmaLatencyMs, latencyMs, 0.25));
        }
      });
    },

    recordStall(deviceId) {
      return updateEntry(deviceId, (entry) => {
        entry.stalls = (Number(entry.stalls) || 0) + 1;
      });
    },

    recordThermalEvent(deviceId) {
      return updateEntry(deviceId, (entry) => {
        entry.thermalEvents = (Number(entry.thermalEvents) || 0) + 1;
      });
    },

    recordDownloadSample(deviceId, mbps, latencyMs = 0) {
      return updateEntry(deviceId, (entry) => {
        if (mbps > 0) {
          entry.ewmaDownloadMbps = Math.round(ewma(entry.ewmaDownloadMbps, mbps, 0.2) * 10) / 10;
        }
        if (latencyMs > 0) {
          entry.ewmaLatencyMs = Math.round(ewma(entry.ewmaLatencyMs, latencyMs, 0.25));
        }
      });
    },

    getProfile(deviceId) {
      const id = String(deviceId || "").trim();
      if (!id) {
        return null;
      }
      const all = readAll();
      const entry = all[id];
      if (!entry) {
        return { reliabilityScore: 85, prepareOk: 0, prepareFail: 0, stalls: 0, thermalEvents: 0, ewmaLatencyMs: 0, ewmaStartupMs: 0, ewmaDownloadMbps: 0 };
      }
      return { ...entry, reliabilityScore: computeReliabilityScore(entry) };
    },

    getReliabilityScore(deviceId) {
      return this.getProfile(deviceId)?.reliabilityScore ?? 85;
    },

    getSnapshot() {
      return readAll();
    },

    clear() {
      try {
        resolveStorage().removeItem(storageKey);
      } catch (_) {}
      mem.removeItem(storageKey);
    }
  };
}

export const RelayPerformanceStore = createRelayPerformanceStore();
export { computeReliabilityScore, PERF_STORAGE_KEY };
