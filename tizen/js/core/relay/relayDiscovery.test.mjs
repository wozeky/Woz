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
