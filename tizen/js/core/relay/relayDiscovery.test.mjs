import assert from "node:assert/strict";
import test from "node:test";
import {
  buildPrioritizedHostList,
  detectLocalSubnetPrefix,
  discoverAllLanPhones,
  findReadyPairedPhone,
  rankOnlinePhones,
  resetDiscoveryState,
  warmUp
} from "./relayDiscovery.js";
import { createMemoryStorage, createRelaySettingsStore } from "./relaySettingsStore.js";

function makeStore(initialPhones = []) {
  const store = createRelaySettingsStore({ storage: createMemoryStorage(), storageKey: "testRelay" });
  store.set({ pairedPhones: initialPhones, engineMode: "AUTO" });
  return store;
}

test("detectLocalSubnetPrefix prefers webapis.network.getIp then settings then paired phone then default", () => {
  const store = makeStore([
    { deviceId: "p1", name: "Phone 1", lastIp: "10.0.0.25", port: 8765, token: "t1", priority: 0 }
  ]);
  assert.equal(
    detectLocalSubnetPrefix({
      store,
      runtime: { webapis: { network: { getIp: () => "172.16.4.12" } } }
    }),
    "172.16.4"
  );
  assert.equal(detectLocalSubnetPrefix({ store, runtime: {} }), "10.0.0");

  const emptyStore = makeStore([]);
  assert.equal(detectLocalSubnetPrefix({ store: emptyStore, runtime: {} }), "192.168.1");
});

test("buildPrioritizedHostList puts DHCP range .100-.199 first", () => {
  const hosts = buildPrioritizedHostList("192.168.1");
  assert.equal(hosts[0], "192.168.1.100");
  assert.equal(hosts[99], "192.168.1.199");
  assert.equal(hosts[100], "192.168.1.2");
  assert.equal(hosts.includes("192.168.1.254"), true);
  assert.equal(hosts.length, 254);
});

test("Layer 1 fast path hits last-known IP without scanning subnet", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-a", name: "Pixel 9", lastIp: "192.168.1.44", port: 8765, token: "secret-a", priority: 0 }
  ]);
  const pingedIps = [];
  const result = await findReadyPairedPhone({
    store,
    allowSubnetScan: true,
    pingImpl: async (ip, port) => {
      pingedIps.push(`${ip}:${port}`);
      if (ip === "192.168.1.44") {
        return { deviceId: "phone-a", deviceName: "Pixel 9", port: 8765, engineReady: true, activeStreams: 0, latencyMs: 7 };
      }
      throw new Error("unreachable");
    }
  });
  assert.equal(result.selected?.deviceId, "phone-a");
  assert.equal(result.scannedSubnet, null);
  assert.deepEqual(pingedIps, ["192.168.1.44:8765"]);
});

test("Layer 2 DHCP IP-change rediscovery updates stored phone IP automatically", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-a", name: "Galaxy S24", lastIp: "192.168.1.44", port: 8765, token: "secret-a", priority: 0 }
  ]);
  const result = await findReadyPairedPhone({
    store,
    subnetPrefix: "192.168.1",
    concurrency: 16,
    allowSubnetScan: true,
    pingImpl: async (ip) => {
      if (ip === "192.168.1.123") {
        return { deviceId: "phone-a", deviceName: "Galaxy S24", port: 8765, engineReady: true, activeStreams: 0, latencyMs: 11 };
      }
      throw new Error("timeout");
    }
  });
  assert.equal(result.selected?.deviceId, "phone-a");
  assert.equal(result.selected?.lastIp, "192.168.1.123");
  assert.equal(result.scannedSubnet, "192.168.1");
  assert.equal(store.get().pairedPhones[0].lastIp, "192.168.1.123");
});

test("rankOnlinePhones ranks engineReady > priority > activeStreams > latencyMs", () => {
  const ranked = rankOnlinePhones([
    { deviceId: "not-ready", engineReady: false, priority: 0, activeStreams: 0, latencyMs: 1 },
    { deviceId: "busy-high", engineReady: true, priority: 0, activeStreams: 2, latencyMs: 2 },
    { deviceId: "idle-high-slow", engineReady: true, priority: 0, activeStreams: 0, latencyMs: 40 },
    { deviceId: "idle-high-fast", engineReady: true, priority: 0, activeStreams: 0, latencyMs: 5 },
    { deviceId: "idle-low", engineReady: true, priority: 1, activeStreams: 0, latencyMs: 1 }
  ]);
  assert.deepEqual(
    ranked.map((entry) => entry.deviceId),
    ["idle-high-fast", "idle-high-slow", "busy-high", "idle-low", "not-ready"]
  );
});

test("discoverAllLanPhones marks paired and unpaired devices", async () => {
  const store = makeStore([
    { deviceId: "paired-1", name: "Main Phone", lastIp: "192.168.1.101", port: 8765, token: "tok", priority: 0 }
  ]);
  const found = await discoverAllLanPhones({
    store,
    subnetPrefix: "192.168.1",
    concurrency: 16,
    pingImpl: async (ip) => {
      if (ip === "192.168.1.101") {
        return { deviceId: "paired-1", deviceName: "Main Phone", port: 8765, engineReady: true, latencyMs: 8 };
      }
      if (ip === "192.168.1.108") {
        return { deviceId: "new-2", deviceName: "Spare Phone", port: 8765, engineReady: false, latencyMs: 14 };
      }
      throw new Error("timeout");
    }
  });
  assert.equal(found.length, 2);
  assert.equal(found.find((d) => d.deviceId === "paired-1")?.paired, true);
  assert.equal(found.find((d) => d.deviceId === "new-2")?.paired, false);
});

test("warmUp debounces repeated background checks within 10s", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-a", name: "Pixel 9", lastIp: "192.168.1.50", port: 8765, token: "tok", priority: 0 }
  ]);
  let pingCount = 0;
  const pingImpl = async () => {
    pingCount += 1;
    return { deviceId: "phone-a", deviceName: "Pixel 9", port: 8765, engineReady: true, activeStreams: 0, latencyMs: 5 };
  };
  await warmUp({ store, pingImpl });
  await warmUp({ store, pingImpl });
  assert.equal(pingCount, 1);
});

test("rejects 0.0.0.0, 127.0.0.1, 169.254.x, and 224+ prefixes everywhere", () => {
  const store = makeStore([]);
  store.set({ lastSubnetPrefix: "0.0.0" });
  assert.equal(store.get().lastSubnetPrefix, "");
  store.set({ lastSubnetPrefix: "127.0.0" });
  assert.equal(store.get().lastSubnetPrefix, "");
  store.set({ lastSubnetPrefix: "169.254.10" });
  assert.equal(store.get().lastSubnetPrefix, "");
  store.set({ lastSubnetPrefix: "224.0.0" });
  assert.equal(store.get().lastSubnetPrefix, "");
  store.set({ lastSubnetPrefix: "192.168.50" });
  assert.equal(store.get().lastSubnetPrefix, "192.168.50");

  for (const badIp of ["0.0.0.0", "127.0.0.1", "169.254.44.12", "224.0.0.1", "239.255.255.250", "8.8.8.8"]) {
    const cleanStore = makeStore([]);
    assert.equal(
      detectLocalSubnetPrefix({
        store: cleanStore,
        runtime: { webapis: { network: { getIp: () => badIp } } }
      }),
      "192.168.1"
    );
  }
});

test("discoverAllLanPhones scans multiple subnets and only persists lastSubnetPrefix when a phone is found and not aborted", async () => {
  const store = makeStore([]);
  const scannedSubnets = new Set();

  // No phones found -> does NOT overwrite lastSubnetPrefix.
  store.set({ lastSubnetPrefix: "10.0.0" });
  const emptyFound = await discoverAllLanPhones({
    store,
    runtime: {},
    concurrency: 32,
    pingImpl: async (ip) => {
      scannedSubnets.add(ip.split(".").slice(0, 3).join("."));
      throw new Error("timeout");
    }
  });
  assert.equal(emptyFound.length, 0);
  assert.deepEqual(Array.from(scannedSubnets).sort(), ["10.0.0", "192.168.0", "192.168.1"]);
  assert.equal(store.get().lastSubnetPrefix, "10.0.0");

  // Phone found on secondary subnet 192.168.0 -> stops scanning further and saves 192.168.0.
  const multiFound = await discoverAllLanPhones({
    store,
    runtime: { webapis: { network: { getIp: () => "192.168.1.22" } } },
    concurrency: 32,
    pingImpl: async (ip) => {
      if (ip === "192.168.0.105") {
        return { deviceId: "phone-0", deviceName: "Phone Zero", port: 8765, engineReady: true, latencyMs: 4 };
      }
      throw new Error("timeout");
    }
  });
  assert.equal(multiFound.length, 1);
  assert.equal(multiFound[0].ip, "192.168.0.105");
  assert.equal(store.get().lastSubnetPrefix, "192.168.0");

  // Aborted scan does NOT overwrite lastSubnetPrefix even if a phone responded before abort.
  const controller = new AbortController();
  const abortedFound = await discoverAllLanPhones({
    store,
    runtime: {},
    subnetPrefix: "10.10.10",
    concurrency: 1,
    signal: controller.signal,
    pingImpl: async (ip) => {
      controller.abort();
      if (ip === "10.10.10.100") {
        return { deviceId: "phone-aborted", deviceName: "Aborted", port: 8765, engineReady: true, latencyMs: 1 };
      }
      throw new Error("aborted");
    }
  });
  assert.equal(abortedFound.length, 1);
  assert.equal(store.get().lastSubnetPrefix, "192.168.0");
});

test("Layer 1 handles mutual DHCP IP swap without subnet scan", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-a", name: "Phone A", lastIp: "192.168.1.10", port: 8765, token: "ta", priority: 0 },
    { deviceId: "phone-b", name: "Phone B", lastIp: "192.168.1.20", port: 8765, token: "tb", priority: 1 }
  ]);
  const res = await findReadyPairedPhone({
    store,
    allowSubnetScan: true,
    allowUdpDiscovery: false,
    pingImpl: async (ip) => {
      if (ip === "192.168.1.10") return { deviceId: "phone-b", deviceName: "Phone B", port: 8765, engineReady: true, latencyMs: 5 };
      if (ip === "192.168.1.20") return { deviceId: "phone-a", deviceName: "Phone A", port: 8765, engineReady: true, latencyMs: 8 };
      throw new Error("should not scan subnet");
    }
  });
  assert.equal(res.scannedSubnet, null);
  assert.equal(res.online.length, 2);
  assert.equal(res.selected?.deviceId, "phone-a");
  assert.equal(res.selected?.lastIp, "192.168.1.20");
  assert.equal(store.get().pairedPhones.find((p) => p.deviceId === "phone-b")?.lastIp, "192.168.1.10");
});

test("unready phone in Layer 1 does not block discovering ready backup in Layer 2", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-unready", name: "Unready", lastIp: "192.168.1.10", port: 8765, token: "t1", priority: 0 },
    { deviceId: "phone-ready", name: "Ready Backup", lastIp: "192.168.1.20", port: 8765, token: "t2", priority: 1 }
  ]);
  const early = [];
  const res = await findReadyPairedPhone({
    store,
    subnetPrefix: "192.168.1",
    allowSubnetScan: true,
    allowUdpDiscovery: false,
    concurrency: 16,
    onDeviceFound: (dev) => early.push(dev.deviceId),
    pingImpl: async (ip) => {
      if (ip === "192.168.1.10") return { deviceId: "phone-unready", deviceName: "Unready", port: 8765, engineReady: false, latencyMs: 4 };
      if (ip === "192.168.1.150") return { deviceId: "phone-ready", deviceName: "Ready Backup", port: 8765, engineReady: true, latencyMs: 9 };
      throw new Error("timeout");
    }
  });
  assert.equal(res.selected?.deviceId, "phone-ready");
  assert.equal(res.selected?.lastIp, "192.168.1.150");
  assert.ok(early.includes("phone-ready"));
  assert.equal(res.diagnostics?.reason, "OK");
});

test("buildSmartHostList expands /23, skips TV IP and gateway, and caps at 768", async () => {
  const { buildSmartHostList, diagnoseLanDiscovery } = await import("./relayDiscovery.js");
  const list = buildSmartHostList({
    ip: "192.168.0.50",
    subnetMask: "255.255.254.0",
    prefixLength: 23,
    prefix: "192.168.0",
    gateway: "192.168.0.1"
  });
  assert.ok(list.length <= 768);
  assert.ok(!list.includes("192.168.0.50"));
  assert.ok(!list.includes("192.168.0.1"));
  assert.ok(list.some((ip) => ip.startsWith("192.168.1.")));

  const diag = await diagnoseLanDiscovery({
    store: makeStore([]),
    allowUdpDiscovery: false,
    runtime: { webapis: { network: { getIp: () => "192.168.1.50", isConnectedToGateway: () => false } } }
  });
  assert.equal(diag.reason, "TV_OFFLINE");
});

test("Layer 2 stops scanning immediately once any ready paired phone is found even if another paired phone is offline", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "phone-1", name: "Online Phone", lastIp: "192.168.1.10", port: 8765, token: "t1", priority: 0 },
    { deviceId: "phone-2", name: "Offline Backup", lastIp: "192.168.1.20", port: 8765, token: "t2", priority: 1 }
  ]);
  const res = await findReadyPairedPhone({
    store,
    subnetPrefix: "192.168.1",
    allowSubnetScan: true,
    allowUdpDiscovery: false,
    concurrency: 4,
    statusImpl: async () => ({ engineReady: true, activeStreams: 0 }),
    pingImpl: async (ip) => {
      if (ip === "192.168.1.100") {
        return {
          deviceId: "phone-1",
          deviceName: "Online Phone",
          port: 8765,
          engineReady: true,
          activeStreams: 0,
          latencyMs: 5
        };
      }
      throw new Error("timeout");
    }
  });
  assert.equal(res.selected?.deviceId, "phone-1");
  assert.equal(res.selected?.lastIp, "192.168.1.100");
  assert.ok(
    res.diagnostics.layer2Scanned < 20,
    `Expected Layer 2 to stop early after finding ready phone, scanned ${res.diagnostics.layer2Scanned}`
  );
});

test("getTvNetworkProfile rejects stale saved mask/gateway when TV moved to a different subnet (Bug #1)", async () => {
  const { getTvNetworkProfile, detectLocalSubnetPrefixes } = await import("./relayDiscovery.js");
  const store = makeStore([]);
  store.set({ lastSubnetPrefix: "10.0.0", lastSubnetMask: "255.255.0.0", lastGateway: "10.0.0.1" });
  const profile = getTvNetworkProfile({
    store,
    runtime: { webapis: { network: { getIp: () => "192.168.50.10" } } }
  });
  assert.equal(profile.prefix, "192.168.50");
  assert.equal(profile.subnetMask, "255.255.255.0");
  assert.equal(profile.gateway, "");

  const prefixes = detectLocalSubnetPrefixes({
    store,
    runtime: {},
    tvProfile: { ip: "172.16.8.20", prefix: "172.16.8" }
  });
  assert.equal(prefixes[0], "172.16.8");
});

test("discoverAllLanPhones scans primary subnet via HTTP even when UDP returns one phone, skipping UDP IP (Bug #2)", async () => {
  resetDiscoveryState();
  const store = makeStore([]);
  const scannedIps = [];
  const found = await discoverAllLanPhones({
    store,
    runtime: { webapis: { network: { getIp: () => "192.168.1.2" } } },
    allowUdpDiscovery: true,
    concurrency: 16,
    udpDiscoverImpl: async () => [
      { deviceId: "udp-1", deviceName: "Phone UDP", ip: "192.168.1.100", port: 8765, engineReady: true, latencyMs: 3 }
    ],
    pingImpl: async (ip) => {
      scannedIps.push(ip);
      if (ip === "192.168.1.150") {
        return { deviceId: "http-2", deviceName: "Phone HTTP", port: 8765, engineReady: true, latencyMs: 5 };
      }
      throw new Error("timeout");
    }
  });
  assert.equal(found.length, 2);
  assert.ok(found.some((d) => d.deviceId === "udp-1"));
  assert.ok(found.some((d) => d.deviceId === "http-2"));
  assert.ok(!scannedIps.includes("192.168.1.100"), "UDP-discovered IP must not be re-pinged over HTTP");
  assert.ok(scannedIps.every((ip) => ip.startsWith("192.168.1.")), "Secondary subnets must not be scanned once devices are found");
});

test("buildSmartHostList obeys /25 boundaries and covers all 4 slices of /22 including intermediate .0/.255 (Bug #3)", async () => {
  const { buildSmartHostList } = await import("./relayDiscovery.js");
  const slash25 = buildSmartHostList({
    ip: "192.168.1.140",
    subnetMask: "255.255.255.128",
    prefixLength: 25,
    prefix: "192.168.1",
    gateway: "192.168.1.129"
  });
  assert.ok(slash25.length > 0);
  assert.ok(slash25.every((ip) => {
    const last = Number(ip.split(".")[3]);
    return last >= 129 && last <= 254;
  }), "All /25 hosts must lie within 129..254");
  assert.ok(!slash25.includes("192.168.1.128"));
  assert.ok(!slash25.includes("192.168.1.255"));

  const slash22 = buildSmartHostList({
    ip: "10.0.0.50",
    subnetMask: "255.255.252.0",
    prefixLength: 22,
    prefix: "10.0.0",
    gateway: "10.0.0.1"
  });
  assert.equal(slash22.length, 1020);
  assert.equal(new Set(slash22).size, 1020);
  for (const ip of ["10.0.0.255", "10.0.1.0", "10.0.3.220", "10.0.3.254"]) assert.ok(slash22.includes(ip));
  const narrow = buildSmartHostList({ ip: "10.0.1.140", prefixLength: 25 }, {
    pairedPhones: [{ lastIp: "10.0.1.20", ipHistory: ["10.0.1.128", "10.0.1.255"] }]
  });
  assert.equal(narrow.length, 125);
  assert.ok(narrow.every((ip) => Number(ip.split(".").pop()) > 128 && !ip.endsWith(".255")));
  for (const third of [0, 1, 2, 3]) {
    assert.ok(slash22.some((ip) => ip.startsWith(`10.0.${third}.1`)), `Expected /22 slice 10.0.${third}.x to be represented`);
  }
  assert.ok(!slash22.includes("10.0.0.0"));
  assert.ok(!slash22.includes("10.0.3.255"));

  const slash23 = buildSmartHostList({
    ip: "192.168.0.50",
    subnetMask: "255.255.254.0",
    prefixLength: 23,
    prefix: "192.168.0",
    gateway: "192.168.0.1"
  });
  assert.ok(slash23.includes("192.168.0.255"), "Intermediate .255 host must be included in /23");
  assert.ok(slash23.includes("192.168.1.0"), "Intermediate .0 host must be included in /23");
  assert.ok(!slash23.includes("192.168.0.0"));
  assert.ok(!slash23.includes("192.168.1.255"));
});

test("findReadyPairedPhone returns selected=null when only online phone has engineReady=false (Bug #4)", async () => {
  resetDiscoveryState();
  const store = makeStore([
    { deviceId: "p-unready", name: "Unready", lastIp: "192.168.1.10", port: 8765, token: "t1", priority: 0 }
  ]);
  const res = await findReadyPairedPhone({
    store,
    allowSubnetScan: false,
    allowUdpDiscovery: false,
    pingImpl: async () => ({ deviceId: "p-unready", deviceName: "Unready", port: 8765, engineReady: false, latencyMs: 4 }),
    statusImpl: async () => ({ engineReady: false })
  });
  assert.equal(res.online.length, 1);
  assert.equal(res.selected, null);
  assert.equal(res.diagnostics?.reason, "PHONES_FOUND_ENGINE_NOT_READY");
});
