const STORAGE_KEY = "nuvioRelaySettings";
const DEFAULT_RELAY_PORT = 8765;
const VALID_ENGINE_MODES = new Set(["AUTO", "EXTERNAL", "INTERNAL"]);

const DEFAULT_SETTINGS = Object.freeze({
  engineMode: "AUTO",
  pairedPhones: [],
  allowEngineFsFallback: true,
  autoSelectCompatibleAudio: true,
  codecWarningsEnabled: true,
  autoFailoverEnabled: true,
  tvId: "",
  tvName: "Samsung Tizen TV",
  lastSubnetPrefix: ""
});

function generateUuid() {
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
    try {
      return globalThis.crypto.randomUUID();
    } catch (_) {}
  }
  const hex = [];
  for (let i = 0; i < 36; i += 1) {
    if (i === 8 || i === 13 || i === 18 || i === 23) {
      hex.push("-");
    } else if (i === 14) {
      hex.push("4");
    } else if (i === 19) {
      hex.push(((Math.floor(Math.random() * 16) & 0x3) | 0x8).toString(16));
    } else {
      hex.push(Math.floor(Math.random() * 16).toString(16));
    }
  }
  return hex.join("");
}

function normalizeEngineMode(mode) {
  const upper = String(mode || "")
    .trim()
    .toUpperCase();
  return VALID_ENGINE_MODES.has(upper) ? upper : "AUTO";
}

function normalizePort(port) {
  const numeric = Number(port);
  if (Number.isInteger(numeric) && numeric >= 1 && numeric <= 65535) {
    return numeric;
  }
  return DEFAULT_RELAY_PORT;
}

function normalizePriority(priority, fallback = 0) {
  const numeric = Number(priority);
  if (Number.isFinite(numeric)) {
    return Math.max(0, Math.trunc(numeric));
  }
  return Math.max(0, Math.trunc(Number(fallback) || 0));
}

function isPrivateLanPrefixOctets(first, second) {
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

function extractIpv4SubnetPrefix(ip) {
  const parts = String(ip || "")
    .trim()
    .split(".");
  if (parts.length !== 4) {
    return "";
  }
  const nums = parts.map((part) => Number(part));
  if (nums.some((num, idx) => !Number.isInteger(num) || num < 0 || num > 255 || !/^\d{1,3}$/.test(parts[idx]))) {
    return "";
  }
  if (!isPrivateLanPrefixOctets(nums[0], nums[1])) {
    return "";
  }
  return `${nums[0]}.${nums[1]}.${nums[2]}`;
}

function normalizeSubnetPrefix(value) {
  const fromIp = extractIpv4SubnetPrefix(value);
  if (fromIp) {
    return fromIp;
  }
  const parts = String(value || "")
    .trim()
    .split(".");
  if (parts.length !== 3) {
    return "";
  }
  const nums = parts.map((part) => Number(part));
  if (nums.some((num, idx) => !Number.isInteger(num) || num < 0 || num > 255 || !/^\d{1,3}$/.test(parts[idx]))) {
    return "";
  }
  if (!isPrivateLanPrefixOctets(nums[0], nums[1])) {
    return "";
  }
  return `${nums[0]}.${nums[1]}.${nums[2]}`;
}

function normalizePairedPhone(phone = {}, fallbackPriority = 0) {
  if (!phone || typeof phone !== "object") {
    return null;
  }
  const deviceId = String(phone.deviceId || "").trim();
  if (!deviceId) {
    return null;
  }
  return {
    deviceId,
    name: String(phone.name || "Android Phone").trim() || "Android Phone",
    lastIp: String(phone.lastIp || phone.ip || "").trim(),
    port: normalizePort(phone.port),
    token: String(phone.token || "").trim(),
    priority: normalizePriority(phone.priority, fallbackPriority),
    lastSeenAt: Number.isFinite(Number(phone.lastSeenAt)) ? Number(phone.lastSeenAt) : 0
  };
}

function normalizeSettings(raw = {}, existingTvId = "") {
  const source = raw && typeof raw === "object" ? raw : {};
  const seenIds = new Set();
  const phones = [];
  const rawPhones = Array.isArray(source.pairedPhones) ? source.pairedPhones : [];
  rawPhones.forEach((entry, index) => {
    const normalized = normalizePairedPhone(entry, index);
    if (normalized && !seenIds.has(normalized.deviceId)) {
      seenIds.add(normalized.deviceId);
      phones.push(normalized);
    }
  });
  const tvId = String(source.tvId || existingTvId || "").trim() || generateUuid();
  return {
    engineMode: normalizeEngineMode(source.engineMode),
    pairedPhones: phones,
    allowEngineFsFallback: source.allowEngineFsFallback !== false,
    autoSelectCompatibleAudio: source.autoSelectCompatibleAudio !== false,
    codecWarningsEnabled: source.codecWarningsEnabled !== false,
    autoFailoverEnabled: source.autoFailoverEnabled !== false,
    tvId,
    tvName: String(source.tvName || DEFAULT_SETTINGS.tvName).trim() || DEFAULT_SETTINGS.tvName,
    lastSubnetPrefix: normalizeSubnetPrefix(source.lastSubnetPrefix)
  };
}

function clonePhone(phone) {
  return { ...phone };
}

function cloneSettings(settings) {
  return {
    ...settings,
    pairedPhones: settings.pairedPhones.map(clonePhone)
  };
}

function getDefaultStorage() {
  try {
    if (typeof globalThis.localStorage !== "undefined" && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch (_) {}
  return null;
}

export function createMemoryStorage() {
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

export function createRelaySettingsStore({ storage = null, storageKey = STORAGE_KEY } = {}) {
  const memoryFallback = createMemoryStorage();

  function resolveStorage() {
    if (storage) {
      return storage;
    }
    return getDefaultStorage() || memoryFallback;
  }

  function readRaw() {
    const activeStorage = resolveStorage();
    try {
      const text = activeStorage.getItem(storageKey);
      if (!text) {
        return null;
      }
      const parsed = JSON.parse(text);
      return parsed && typeof parsed === "object" ? parsed : null;
    } catch (_) {
      return null;
    }
  }

  function writeRaw(settings) {
    const activeStorage = resolveStorage();
    try {
      activeStorage.setItem(storageKey, JSON.stringify(settings));
    } catch (_) {
      memoryFallback.setItem(storageKey, JSON.stringify(settings));
    }
  }

  let cachedTvId = "";

  function loadCurrent() {
    const raw = readRaw();
    const hadTvId = Boolean(raw && String(raw.tvId || "").trim());
    const normalized = normalizeSettings(raw || {}, cachedTvId);
    cachedTvId = normalized.tvId;
    if (!hadTvId && raw) {
      writeRaw(normalized);
    } else if (!raw) {
      writeRaw(normalized);
    }
    return normalized;
  }

  return {
    get() {
      return cloneSettings(loadCurrent());
    },

    set(partial = {}) {
      const current = loadCurrent();
      const next = normalizeSettings({ ...current, ...(partial && typeof partial === "object" ? partial : {}) }, current.tvId);
      writeRaw(next);
      return cloneSettings(next);
    },

    reset() {
      const current = loadCurrent();
      const next = normalizeSettings({ ...DEFAULT_SETTINGS, tvId: current.tvId }, current.tvId);
      writeRaw(next);
      return cloneSettings(next);
    },

    upsertPairedPhone(phone = {}) {
      const current = loadCurrent();
      const existingIndex = current.pairedPhones.findIndex(
        (entry) => entry.deviceId === String(phone?.deviceId || "").trim()
      );
      const fallbackPriority = existingIndex >= 0 ? current.pairedPhones[existingIndex].priority : current.pairedPhones.length;
      const mergedInput =
        existingIndex >= 0
          ? {
              ...current.pairedPhones[existingIndex],
              ...phone,
              token: phone.token !== undefined && String(phone.token).trim() ? phone.token : current.pairedPhones[existingIndex].token
            }
          : phone;
      const normalized = normalizePairedPhone(mergedInput, fallbackPriority);
      if (!normalized) {
        return cloneSettings(current);
      }
      const nextPhones = current.pairedPhones.slice();
      if (existingIndex >= 0) {
        nextPhones[existingIndex] = normalized;
      } else {
        nextPhones.push(normalized);
      }
      const prefix = extractIpv4SubnetPrefix(normalized.lastIp);
      const next = normalizeSettings(
        {
          ...current,
          pairedPhones: nextPhones,
          lastSubnetPrefix: prefix || current.lastSubnetPrefix
        },
        current.tvId
      );
      writeRaw(next);
      return cloneSettings(next);
    },

    removePairedPhone(deviceId) {
      const id = String(deviceId || "").trim();
      if (!id) {
        return cloneSettings(loadCurrent());
      }
      const current = loadCurrent();
      const nextPhones = current.pairedPhones.filter((entry) => entry.deviceId !== id);
      const next = normalizeSettings({ ...current, pairedPhones: nextPhones }, current.tvId);
      writeRaw(next);
      return cloneSettings(next);
    },

    setPhonePriority(deviceId, priority) {
      const id = String(deviceId || "").trim();
      if (!id) {
        return cloneSettings(loadCurrent());
      }
      const current = loadCurrent();
      const nextPriority = normalizePriority(priority, 0);
      const nextPhones = current.pairedPhones.map((entry) =>
        entry.deviceId === id ? { ...entry, priority: nextPriority } : entry
      );
      const next = normalizeSettings({ ...current, pairedPhones: nextPhones }, current.tvId);
      writeRaw(next);
      return cloneSettings(next);
    },

    updatePhoneIp(deviceId, ip, port) {
      const id = String(deviceId || "").trim();
      const cleanIp = String(ip || "").trim();
      if (!id || !cleanIp) {
        return cloneSettings(loadCurrent());
      }
      const current = loadCurrent();
      const nextPhones = current.pairedPhones.map((entry) =>
        entry.deviceId === id
          ? {
              ...entry,
              lastIp: cleanIp,
              port: port != null ? normalizePort(port) : entry.port,
              lastSeenAt: Date.now()
            }
          : entry
      );
      const prefix = extractIpv4SubnetPrefix(cleanIp);
      const next = normalizeSettings(
        {
          ...current,
          pairedPhones: nextPhones,
          lastSubnetPrefix: prefix || current.lastSubnetPrefix
        },
        current.tvId
      );
      writeRaw(next);
      return cloneSettings(next);
    },

    getRedactedSnapshot() {
      const current = loadCurrent();
      return {
        engineMode: current.engineMode,
        allowEngineFsFallback: current.allowEngineFsFallback,
        autoSelectCompatibleAudio: current.autoSelectCompatibleAudio,
        codecWarningsEnabled: current.codecWarningsEnabled,
        autoFailoverEnabled: current.autoFailoverEnabled,
        tvId: current.tvId,
        tvName: current.tvName,
        lastSubnetPrefix: current.lastSubnetPrefix,
        pairedPhones: current.pairedPhones.map((phone) => ({
          deviceId: phone.deviceId,
          name: phone.name,
          lastIp: phone.lastIp,
          port: phone.port,
          hasToken: Boolean(phone.token),
          priority: phone.priority,
          lastSeenAt: phone.lastSeenAt
        }))
      };
    }
  };
}

export const RelaySettingsStore = createRelaySettingsStore();
export { STORAGE_KEY as RELAY_SETTINGS_STORAGE_KEY, DEFAULT_RELAY_PORT, extractIpv4SubnetPrefix, normalizeEngineMode };
