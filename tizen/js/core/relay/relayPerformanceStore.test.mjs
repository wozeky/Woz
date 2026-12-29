import assert from "node:assert/strict";
import test from "node:test";
import { createRelayPerformanceStore } from "./relayPerformanceStore.js";

function memStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k)
  };
}

test("RelayPerformanceStore tracks EWMA reliability and caps stored profiles at 16", () => {
  const store = createRelayPerformanceStore({ storage: memStorage(), storageKey: "perfTest" });
  store.recordPrepareResult("good-phone", { ok: true, startupMs: 400, latencyMs: 10 });
  store.recordDownloadSample("good-phone", 65, 12);
  store.recordPrepareResult("flaky-phone", { ok: false });
  store.recordStall("flaky-phone");
  store.recordStall("flaky-phone");
  store.recordThermalEvent("flaky-phone");

  assert.ok(store.getReliabilityScore("good-phone") > store.getReliabilityScore("flaky-phone"));

  for (let i = 0; i < 20; i += 1) {
    store.recordPrepareResult(`dev-${i}`, { ok: true, latencyMs: 15 });
  }
  assert.equal(Object.keys(store.getSnapshot()).length, 16);
});

test("RelayPerformanceStore preserves profiles across transient getItem and setItem errors (Bug #24)", () => {
  const map = new Map();
  let failGet = false;
  let failSet = false;
  const storage = {
    getItem(k) {
      if (failGet) throw new Error("read fail");
      return map.has(k) ? map.get(k) : null;
    },
    setItem(k, v) {
      if (failSet) throw new Error("quota fail");
      map.set(k, String(v));
    },
    removeItem: (k) => map.delete(k)
  };
  const store = createRelayPerformanceStore({ storage, storageKey: "perfResilientTest" });
  store.recordPrepareResult("p1", { ok: true, startupMs: 300, latencyMs: 10 });
  const baselineScore = store.getReliabilityScore("p1");
  assert.ok(baselineScore > 0);

  failGet = true;
  assert.equal(store.getReliabilityScore("p1"), baselineScore);

  failGet = false;
  failSet = true;
  store.recordStall("p1");
  assert.ok(store.getReliabilityScore("p1") < baselineScore);
});
