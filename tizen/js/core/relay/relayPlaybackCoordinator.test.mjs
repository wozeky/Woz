import assert from "node:assert/strict";
import test from "node:test";
import { createRelayPlaybackCoordinator } from "./relayPlaybackCoordinator.js";
import { createMemoryStorage, createRelaySettingsStore } from "./relaySettingsStore.js";

const SAMPLE_HASH = "0123456789abcdef0123456789abcdef01234567";

function makeStore(partial = {}) {
  const store = createRelaySettingsStore({ storage: createMemoryStorage(), storageKey: "testRelayCoord" });
  store.set({
    engineMode: "AUTO",
    allowEngineFsFallback: true,
    autoFailoverEnabled: true,
    pairedPhones: [
      { deviceId: "p1", name: "Primary Phone", lastIp: "192.168.1.10", port: 8765, token: "tok-1", priority: 0 },
      { deviceId: "p2", name: "Backup Phone", lastIp: "192.168.1.20", port: 8765, token: "tok-2", priority: 1 }
    ],
    ...partial
  });
  return store;
}

test("direct HTTP and HLS streams always pass through untouched", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  let discoveryCalls = 0;

  const hlsStream = { id: "hls-1", url: "https://cdn.example.com/live/master.m3u8" };
  const result = await coordinator.resolveTorrentStream(hlsStream, {}, {
    store,
    findReadyPairedPhone: async () => {
      discoveryCalls += 1;
      return { selected: null };
    }
  });
  assert.equal(result.action, "passthrough");
  assert.equal(result.stream.url, hlsStream.url);
  assert.equal(discoveryCalls, 0);
});

test("INTERNAL mode skips relay phone discovery completely", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore({ engineMode: "INTERNAL" });
  const result = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => {
        throw new Error("should not be called");
      }
    }
  );
  assert.equal(result.action, "use-internal");
});

test("AUTO mode falls back to internal EngineFS when no phone is reachable", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore({ engineMode: "AUTO", allowEngineFsFallback: false });
  const result = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: null, online: [] })
    }
  );
  assert.equal(result.action, "fallback-internal");
});

test("EXTERNAL mode honors allowEngineFsFallback flag", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const noFallbackStore = makeStore({ engineMode: "EXTERNAL", allowEngineFsFallback: false });
  const errorRes = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH },
    {},
    {
      store: noFallbackStore,
      findReadyPairedPhone: async () => ({ selected: null, online: [] })
    }
  );
  assert.equal(errorRes.action, "error");

  const withFallbackStore = makeStore({ engineMode: "EXTERNAL", allowEngineFsFallback: true });
  const fallbackRes = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH },
    {},
    {
      store: withFallbackStore,
      findReadyPairedPhone: async () => ({ selected: null, online: [] })
    }
  );
  assert.equal(fallbackRes.action, "fallback-internal");
});

test("active session stays pinned to healthy phone even when another phone turns on", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  let discoveryCalls = 0;

  const first = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 1, title: "Movie 1" },
    {},
    {
      store,
      findReadyPairedPhone: async () => {
        discoveryCalls += 1;
        return { selected: store.get().pairedPhones[1] }; // Backup started first
      },
      prepareTorrent: async (phone) => ({
        streamUrl: `http://${phone.lastIp}:8765/stream/abc123/video.mkv`,
        fileIdx: 1
      })
    }
  );
  assert.equal(first.action, "resolved");
  assert.equal(first.stream.tizenP2p.relayDeviceId, "p2");
  assert.equal(discoveryCalls, 1);

  // Now Primary Phone comes online, but active session stays pinned to Backup Phone.
  const second = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 1, title: "Movie 1" },
    {},
    {
      store,
      pingPhone: async (ip) => ({ deviceId: "p2", engineReady: true, ip }),
      getStatus: async () => ({ engineReady: true }),
      findReadyPairedPhone: async () => {
        discoveryCalls += 1;
        return { selected: store.get().pairedPhones[0] };
      },
      prepareTorrent: async (phone) => ({
        streamUrl: `http://${phone.lastIp}:8765/stream/def456/video.mkv`,
        fileIdx: 1
      })
    }
  );
  assert.equal(second.action, "resolved");
  assert.equal(second.stream.tizenP2p.relayDeviceId, "p2");
  assert.equal(discoveryCalls, 1);
});

test("tryFailoverOnDisconnect switches to backup phone and preserves resumeSeconds", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore({ autoFailoverEnabled: true });

  const resolved = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 2, title: "Show S01E01" },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({
        streamUrl: `http://${phone.lastIp}:8765/stream/tok1/ep.mkv`,
        fileIdx: 2
      })
    }
  );
  assert.equal(resolved.action, "resolved");

  const excluded = [];
  const failover = await coordinator.tryFailoverOnDisconnect(resolved.stream, 1842.5, {
    store,
    pingPhone: async (ip) => {
      if (ip === "192.168.1.10") {
        throw new Error("phone disconnected");
      }
      return { deviceId: "p2", engineReady: true };
    },
    findReadyPairedPhone: async ({ excludeDeviceIds }) => {
      excluded.push(...excludeDeviceIds);
      return { selected: store.get().pairedPhones[1] };
    },
    prepareTorrent: async (phone) => ({
      streamUrl: `http://${phone.lastIp}:8765/stream/tok2/ep.mkv`,
      fileIdx: 2
    })
  });

  assert.deepEqual(excluded, ["p1"]);
  assert.equal(failover.status, "failover");
  assert.equal(failover.resumeSeconds, 1842.5);
  assert.equal(failover.fromDeviceName, "Primary Phone");
  assert.equal(failover.toDeviceName, "Backup Phone");
  assert.equal(failover.stream.tizenP2p.relayDeviceId, "p2");
  assert.equal(failover.stream.url, "http://192.168.1.20:8765/stream/tok2/ep.mkv");
});

test("tryFailoverOnDisconnect skips non-relay streams and when disabled", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const disabledStore = makeStore({ autoFailoverEnabled: false });
  const relayStream = { tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: "p1", infoHash: SAMPLE_HASH, fileIdx: 0 } };
  assert.equal((await coordinator.tryFailoverOnDisconnect(relayStream, 100, { store: disabledStore })).status, "unavailable");

  const engineFsStream = { tizenP2p: { baseUrlKind: "local-service", infoHash: SAMPLE_HASH, fileIdx: 0 } };
  assert.equal((await coordinator.tryFailoverOnDisconnect(engineFsStream, 100, { store: makeStore() })).status, "unavailable");
});

test("releaseActiveTorrent calls dropTorrent on owning phone and clears session", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  let droppedHash = "";
  let droppedDevice = "";

  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/tok/movie.mkv`, fileIdx: 0 })
    }
  );
  assert.ok(coordinator.getActiveSession());

  const release = await coordinator.releaseActiveTorrent(SAMPLE_HASH, {
    dropTorrent: async (phone, hash) => {
      droppedDevice = phone.deviceId;
      droppedHash = hash;
    }
  });
  assert.equal(release.status, "success");
  assert.equal(droppedDevice, "p1");
  assert.equal(droppedHash, SAMPLE_HASH);
  assert.equal(coordinator.getActiveSession(), null);
});

test("relative /stream/... URLs resolve to absolute http:// phone URLs", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const res = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 1 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({
        selected: { deviceId: "p1", name: "Infinix", lastIp: "192.168.1.128", port: 8765, token: "tok" }
      }),
      prepareTorrent: async () => ({
        streamUrl: `/stream/ephemeral123/${SAMPLE_HASH}/1/sample.mkv`,
        fileIdx: 1
      })
    }
  );
  assert.equal(res.action, "resolved");
  assert.equal(res.stream.url, `http://192.168.1.128:8765/stream/ephemeral123/${SAMPLE_HASH}/1/sample.mkv`);
  assert.equal(coordinator.getActiveSession().playbackUrl, res.stream.url);
  assert.equal(coordinator.getActiveSession().streamToken, "ephemeral123");
});

test("getActiveTorrentStat maps Relay stats to EngineFS shape and clamps streamProgress", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/tok/movie.mkv`, fileIdx: 0 })
    }
  );

  const mapped = await coordinator.getActiveTorrentStat({
    getTorrentStatImpl: async (phone, hash) => {
      assert.equal(phone.deviceId, "p1");
      assert.equal(hash, SAMPLE_HASH);
      return {
        downloadBps: 5000000,
        uploadBps: 120000,
        activePeers: 9,
        connectedSeeders: 4,
        preloadedBytes: 12000000,
        preloadSize: 8000000,
        totalPeers: 24,
        cacheUsedBytes: 50000000,
        cacheCapacityBytes: 200000000
      };
    }
  });
  assert.deepEqual(mapped, {
    downloadSpeed: 5000000,
    uploadSpeed: 120000,
    peers: 9,
    seeds: 4,
    downloaded: 12000000,
    streamProgress: 1,
    activePeers: 9,
    totalPeers: 24,
    cacheUsedBytes: 50000000,
    cacheCapacityBytes: 200000000
  });
  assert.deepEqual(coordinator.getLastTorrentStat(), mapped);
});

test("dropOnPageExit sends authenticated keepalive POST and recordPlaybackRisks stores copy", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/tok/movie.mkv`, fileIdx: 0 })
    }
  );

  const calls = [];
  const sent = coordinator.dropOnPageExit(SAMPLE_HASH, {
    store,
    fetchImpl: async (url, options) => {
      calls.push({ url, options });
      return { ok: true };
    }
  });
  assert.equal(sent, true);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "http://192.168.1.10:8765/api/v1/torrents/drop");
  assert.equal(calls[0].options.method, "POST");
  assert.equal(calls[0].options.keepalive, true);
  assert.equal(calls[0].options.headers["X-Nuvio-Token"], "tok-1");
  assert.equal(calls[0].options.headers["Content-Type"], "application/json");
  assert.deepEqual(JSON.parse(calls[0].options.body), { hash: SAMPLE_HASH });

  const inputRisks = [{ category: "CODEC_AUDIO_UNSUPPORTED", severity: "warning", title: "TrueHD" }];
  coordinator.recordPlaybackRisks(inputRisks);
  inputRisks.push({ category: "EXTRA" });
  assert.deepEqual(coordinator.getLastPlaybackRisks(), [
    { category: "CODEC_AUDIO_UNSUPPORTED", severity: "warning", title: "TrueHD" }
  ]);
});
