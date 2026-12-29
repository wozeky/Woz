import assert from "node:assert/strict";
import test from "node:test";
import { createRelaySettingsStore } from "./relaySettingsStore.js";

test("RelaySettingsStore preserves paired phones on transient getItem throw without wiping storage", () => {
  const backing = new Map();
  let failGet = false;
  let removeCalls = 0;
  const setCalls = [];
  const storage = {
    getItem(key) {
      if (failGet) {
        throw new Error("transient storage read failure");
      }
      return backing.has(key) ? backing.get(key) : null;
    },
    setItem(key, value) {
      setCalls.push(key);
      backing.set(key, String(value));
    },
    removeItem(key) {
      removeCalls += 1;
      backing.delete(key);
    }
  };

  const store = createRelaySettingsStore({ storage, storageKey: "nuvioRelaySettingsTest" });
  store.upsertPairedPhone({
    deviceId: "phone-1",
    name: "Infinix GT 20 Pro",
    lastIp: "192.168.1.55",
    port: 8765,
    token: "tok-secret-1",
    priority: 0
  });
  const setsBeforeFailure = setCalls.length;
  const rawBefore = backing.get("nuvioRelaySettingsTest");

  failGet = true;
  const loaded = store.get();
  assert.equal(loaded.pairedPhones.length, 1);
  assert.equal(loaded.pairedPhones[0].deviceId, "phone-1");
  assert.equal(setCalls.length, setsBeforeFailure, "must not overwrite storage during read failure");
  assert.equal(removeCalls, 0);
  assert.equal(backing.get("nuvioRelaySettingsTest"), rawBefore);

  failGet = false;
  assert.equal(store.get().pairedPhones.length, 1);
});

test("RelaySettingsStore mirrors paired phones in memory when localStorage.setItem throws quota error", () => {
  const backing = new Map();
  let failSet = false;
  const storage = {
    getItem: (key) => (backing.has(key) ? backing.get(key) : null),
    setItem(key, value) {
      if (failSet) {
        throw new Error("QuotaExceededError");
      }
      backing.set(key, String(value));
    },
    removeItem: (key) => backing.delete(key)
  };

  const store = createRelaySettingsStore({ storage, storageKey: "nuvioRelayQuotaTest" });
  failSet = true;
  store.upsertPairedPhone({
    deviceId: "phone-quota",
    name: "Backup Phone",
    lastIp: "192.168.1.66",
    port: 8765,
    token: "tok-quota-1",
    priority: 1
  });

  const current = store.get();
  assert.equal(current.pairedPhones.length, 1);
  assert.equal(current.pairedPhones[0].deviceId, "phone-quota");
  assert.equal(current.pairedPhones[0].token, "tok-quota-1");
});
