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
  assert.equal(mapped.downloadSpeed, 5000000);
  assert.equal(mapped.uploadSpeed, 120000);
  assert.equal(mapped.peers, 9);
  assert.equal(mapped.seeds, 4);
  assert.equal(mapped.downloaded, 12000000);
  assert.equal(mapped.streamProgress, 1);
  assert.equal(mapped.activePeers, 9);
  assert.equal(mapped.totalPeers, 24);
  assert.equal(mapped.cacheUsedBytes, 50000000);
  assert.equal(mapped.cacheCapacityBytes, 200000000);
  assert.equal(mapped.predictedStallSec, -1);
  assert.equal(mapped.headOfLineBlocked, false);
  assert.deepEqual(coordinator.getLastTorrentStat(), mapped);
});

test("dropOnPageExit sends authenticated keepalive POST with sessionId and recordPlaybackRisks stores copy", async () => {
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
  const parsedBody = JSON.parse(calls[0].options.body);
  assert.equal(parsedBody.hash, SAMPLE_HASH);
  assert.equal(typeof parsedBody.sessionId, "string");
  assert.ok(parsedBody.sessionId.startsWith("sess-"));

  const inputRisks = [{ category: "CODEC_AUDIO_UNSUPPORTED", severity: "warning", title: "TrueHD" }];
  coordinator.recordPlaybackRisks(inputRisks);
  inputRisks.push({ category: "EXTRA" });
  assert.deepEqual(coordinator.getLastPlaybackRisks(), [
    { category: "CODEC_AUDIO_UNSUPPORTED", severity: "warning", title: "TrueHD" }
  ]);
});

test("resolveTorrentStream cascades to backup phone when primary prepare fails", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const phones = store.get().pairedPhones;
  const tried = [];
  const res = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0, behaviorHints: { filename: "Movie.2160p.mkv" } },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: phones[0], online: phones.map((p) => ({ ...p, engineReady: true })) }),
      prepareTorrent: async (phone, req) => {
        tried.push(phone.deviceId);
        assert.equal(req.hintFilename, "Movie.2160p.mkv");
        assert.ok(String(req.sessionId || "").startsWith("sess-"));
        if (phone.deviceId === "p1") {
          throw new Error("primary prepare 502");
        }
        return { streamUrl: `http://${phone.lastIp}:8765/stream/tok2/${SAMPLE_HASH}/1/Movie.2160p.mkv`, fileIdx: 0, sessionId: req.sessionId };
      }
    }
  );
  assert.equal(res.action, "resolved");
  assert.equal(res.phone.deviceId, "p2");
  assert.deepEqual(tried, ["p1", "p2"]);
});

test("tryFailoverOnDisconnect requires two failed health probes before switching", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const p1 = store.get().pairedPhones[0];
  let pingCalls = 0;
  const res = await coordinator.tryFailoverOnDisconnect(
    {
      infoHash: SAMPLE_HASH,
      tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: p1.deviceId, relayDeviceName: p1.name, infoHash: SAMPLE_HASH, fileIdx: 0 }
    },
    120,
    {
      store,
      pingPhone: async () => {
        pingCalls += 1;
        if (pingCalls === 1) throw new Error("transient drop");
        return { deviceId: p1.deviceId, engineReady: true };
      },
      findReadyPairedPhone: async () => {
        throw new Error("should not failover when second probe succeeds");
      }
    }
  );
  assert.equal(res.status, "unavailable");
  assert.equal(res.reason, "primary_still_healthy");
  assert.equal(pingCalls, 2);
});

test("buildRelayResolvedStream preserves HDR/4K filename metadata when phone returns generic or incomplete name", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const res = await coordinator.resolveTorrentStream(
    {
      infoHash: SAMPLE_HASH,
      fileIdx: 0,
      behaviorHints: { filename: "Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX.HDR10+.HEVC.mkv" }
    },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({
        streamUrl: `http://${phone.lastIp}:8765/stream/tok1/${SAMPLE_HASH}/1/video.mkv`,
        fileIdx: 0,
        filename: "video.mkv",
        metadataReady: false
      })
    }
  );
  assert.equal(res.action, "resolved");
  assert.equal(
    res.stream.behaviorHints.filename,
    "Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX.HDR10+.HEVC.mkv"
  );
});

test("checkActivePhoneHealth and reconnectSamePhone refresh stream token on healthy primary phone", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const resolved = await coordinator.resolveTorrentStream(
    {
      infoHash: SAMPLE_HASH,
      fileIdx: 0,
      behaviorHints: { filename: "Interstellar.2160p.HDR10.mkv" }
    },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone) => ({
        streamUrl: `http://${phone.lastIp}:8765/stream/tok-old/${SAMPLE_HASH}/1/Interstellar.2160p.HDR10.mkv`,
        fileIdx: 0
      })
    }
  );
  assert.equal(resolved.action, "resolved");

  const healthy = await coordinator.checkActivePhoneHealth(resolved.stream, {
    store,
    pingPhone: async () => ({ deviceId: "p1", engineReady: true }),
    getStatus: async () => ({ engineReady: true })
  });
  assert.equal(healthy, true);

  const reconnected = await coordinator.reconnectSamePhone(resolved.stream, 600, {
    store,
    pingPhone: async () => ({ deviceId: "p1", engineReady: true }),
    getStatus: async () => ({ engineReady: true }),
    prepareTorrent: async (phone) => ({
      streamUrl: `http://${phone.lastIp}:8765/stream/tok-fresh/${SAMPLE_HASH}/1/Interstellar.2160p.HDR10.mkv`,
      fileIdx: 0
    })
  });
  assert.equal(reconnected.status, "reconnected");
  assert.equal(reconnected.resumeSeconds, 600);
  assert.ok(reconnected.stream.url.includes("/tok-fresh/"));
  assert.equal(reconnected.stream.behaviorHints.filename, "Interstellar.2160p.HDR10.mkv");
});

test("checkActivePhoneHealth returns false when ping reports engineReady=false (Bug #4)", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const healthy = await coordinator.checkActivePhoneHealth(
    { tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: "p1", infoHash: SAMPLE_HASH, fileIdx: 0 } },
    {
      store,
      pingPhone: async () => ({ deviceId: "p1", engineReady: false }),
      getStatus: async () => ({ engineReady: true })
    }
  );
  assert.equal(healthy, false);
});

test("resolveTorrentStream retries once on 503 METADATA_TIMEOUT and preserves null/empty fileIdx (Bugs #6, #8)", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  let calls = 0;
  const seenFileIdx = [];
  const res = await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: "", raw: { fileIdx: null } },
    { season: 2, episode: 5 },
    {
      store,
      sleep: async () => {},
      findReadyPairedPhone: async () => ({ selected: store.get().pairedPhones[0] }),
      prepareTorrent: async (phone, req) => {
        calls += 1;
        seenFileIdx.push(req.fileIdx);
        assert.equal(req.season, 2);
        assert.equal(req.episode, 5);
        if (calls === 1) {
          const err = new Error("metadata timeout");
          err.status = 503;
          err.serverCode = "METADATA_TIMEOUT";
          err.retryAfterSec = 1;
          throw err;
        }
        return {
          streamUrl: `http://${phone.lastIp}:8765/stream/tok-meta/${SAMPLE_HASH}/3/ep5.mkv`,
          fileIdx: 2
        };
      }
    }
  );
  assert.equal(res.action, "resolved");
  assert.equal(calls, 2);
  assert.deepEqual(seenFileIdx, [-1, -1]);
  assert.equal(res.stream.fileIdx, 2);
});

test("in-flight prewarm is deduplicated, gated by autoFailoverEnabled, drops if movie changes, and ignores critical standby (Bugs #5, #14, #15, #21)", async () => {
  const otherHash = "fedcba9876543210fedcba9876543210fedcba98";
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  store.set({ autoFailoverEnabled: false });

  let standbyPings = 0;
  let prewarmCalls = 0;
  const p1 = store.get().pairedPhones[0];
  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0, behaviorHints: { filename: "Ep1.mkv" } },
    { season: 1, episode: 1 },
    { store, findReadyPairedPhone: async () => ({ selected: p1 }) , prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/t1/${SAMPLE_HASH}/1/Ep1.mkv`, fileIdx: 0 }) }
  );

  // Bug #14: autoFailoverEnabled=false skips standby ping & prewarm
  await coordinator.getActiveTorrentStat({
    store,
    getTorrentStatImpl: async () => ({ thermalStatus: "CRITICAL", activePeers: 0, predictedStallSec: 2 }),
    pingImpl: async () => { standbyPings += 1; return { deviceId: "p2", engineReady: true }; },
    prepareImpl: async () => { prewarmCalls += 1; return { streamUrl: "http://192.168.1.20:8765/stream/w/h/1/a.mkv" }; }
  });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(standbyPings, 0);
  assert.equal(prewarmCalls, 0);

  // Bug #21 + #15 + #5: enable failover, trigger overlapping polls with CRITICAL thermal in stat
  store.set({ autoFailoverEnabled: true });
  let releasePrewarm = null;
  let prewarmDropCalled = false;
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes("/api/v1/torrents/drop")) {
      prewarmDropCalled = true;
    }
    return { ok: true, status: 200, json: async () => ({ ok: true }) };
  };
  try {
    const prepareImpl = () => {
      prewarmCalls += 1;
      return new Promise((resolve) => {
        releasePrewarm = () => resolve({ streamUrl: `http://192.168.1.20:8765/stream/warm/${SAMPLE_HASH}/1/Ep1.mkv`, fileIdx: 0 });
      });
    };
    const pingImpl = async (ip) => {
      if (ip === "192.168.1.20") return { deviceId: "p2", engineReady: true, thermalStatus: "OK", latencyMs: 5 };
      return { deviceId: "p1", engineReady: true, thermalStatus: "OK", latencyMs: 5 };
    };
    const statImpl = async () => ({ thermalStatus: "CRITICAL", activePeers: 5, predictedStallSec: 20 });

    await Promise.all([
      coordinator.getActiveTorrentStat({ store, getTorrentStatImpl: statImpl, pingImpl, prepareImpl }),
      coordinator.getActiveTorrentStat({ store, getTorrentStatImpl: statImpl, pingImpl, prepareImpl })
    ]);
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(prewarmCalls, 1, "Overlapping polls must trigger only one concurrent prewarm");

    // Switch movie BEFORE in-flight prewarm resolves -> stale prewarm must be dropped and not reused
    await coordinator.resolveTorrentStream(
      { infoHash: otherHash, fileIdx: 0, behaviorHints: { filename: "Other.mkv" } },
      {},
      {
        store,
        findReadyPairedPhone: async () => ({ selected: p1 }),
        pingPhone: async () => ({ deviceId: "p1", engineReady: true }),
        getStatus: async () => ({ engineReady: true }),
        prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/t2/${otherHash}/1/Other.mkv`, fileIdx: 0 })
      }
    );
    releasePrewarm();
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(prewarmDropCalled, true, "Stale in-flight prewarm must be dropped after movie switch");
    assert.equal(coordinator.getLastTorrentStat(), null, "Switching movies must clear lastTorrentStat");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("switching movies discards late getActiveTorrentStat and dropOnPageExit omits mismatched sessionId (Bugs #13, #18)", async () => {
  const otherHash = "fedcba9876543210fedcba9876543210fedcba98";
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const p1 = store.get().pairedPhones[0];
  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: p1 }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/t1/${SAMPLE_HASH}/1/a.mkv`, fileIdx: 0 })
    }
  );
  coordinator.recordPlaybackRisks([{ category: "SWARM", severity: "warning", title: "Low", detail: "d" }]);

  let resolveLateStat = null;
  const statPromise = coordinator.getActiveTorrentStat({
    store,
    getTorrentStatImpl: () => new Promise((resolve) => { resolveLateStat = resolve; })
  });

  // Switch to another movie while old stat request is still pending
  await coordinator.resolveTorrentStream(
    { infoHash: otherHash, fileIdx: 0 },
    {},
    {
      store,
      findReadyPairedPhone: async () => ({ selected: p1 }),
      pingPhone: async () => ({ deviceId: "p1", engineReady: true }),
      getStatus: async () => ({ engineReady: true }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/t2/${otherHash}/1/b.mkv`, fileIdx: 0 })
    }
  );
  assert.deepEqual(coordinator.getLastPlaybackRisks(), []);
  resolveLateStat({ downloadBps: 999999 });
  assert.equal(await statPromise, null);
  assert.equal(coordinator.getLastTorrentStat(), null);

  // Bug #18: dropOnPageExit for a DIFFERENT hash must not send activeSession.sessionId
  let sentBody = null;
  coordinator.dropOnPageExit(SAMPLE_HASH, {
    store,
    fetchImpl: async (_url, opts) => {
      sentBody = JSON.parse(opts.body);
      return { ok: true, status: 200 };
    }
  });
  assert.equal(sentBody.hash, SAMPLE_HASH);
  assert.equal("sessionId" in sentBody, false);
});

test("tryFailoverOnDisconnect cascades past failing backup B to ready backup C and preserves episode metadata (Bugs #6, #17)", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  store.set({
    pairedPhones: [
      { deviceId: "p1", name: "Phone 1", lastIp: "192.168.1.10", port: 8765, token: "t1", priority: 0 },
      { deviceId: "p2", name: "Phone 2", lastIp: "192.168.1.20", port: 8765, token: "t2", priority: 1 },
      { deviceId: "p3", name: "Phone 3", lastIp: "192.168.1.30", port: 8765, token: "t3", priority: 2 }
    ]
  });
  const tried = [];
  const res = await coordinator.tryFailoverOnDisconnect(
    {
      infoHash: SAMPLE_HASH,
      tizenP2p: {
        baseUrlKind: "nuvio-relay",
        relayDeviceId: "p1",
        relayDeviceName: "Phone 1",
        infoHash: SAMPLE_HASH,
        fileIdx: 2,
        season: 2,
        episode: 5,
        hintFilename: "Season 2/05.mkv"
      }
    },
    300,
    {
      store,
      skipHealthCheck: true,
      findReadyPairedPhone: async () => ({
        selected: store.get().pairedPhones[1],
        online: [store.get().pairedPhones[1], store.get().pairedPhones[2]]
      }),
      prepareTorrent: async (phone, req) => {
        tried.push(phone.deviceId);
        assert.equal(req.season, 2);
        assert.equal(req.episode, 5);
        assert.equal(req.hintFilename, "Season 2/05.mkv");
        if (phone.deviceId === "p2") {
          throw new Error("backup B failed");
        }
        return {
          streamUrl: `http://${phone.lastIp}:8765/stream/t3/${SAMPLE_HASH}/3/05.mkv`,
          fileIdx: 2
        };
      }
    }
  );
  assert.equal(res.status, "failover");
  assert.equal(res.stream.tizenP2p.relayDeviceId, "p3");
  assert.deepEqual(tried, ["p2", "p3"]);
});

test("getActiveTorrentStat edge-triggers thermal/HOL events and recordPlaybackStall debounces real stalls (Bug #25)", async () => {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const p1 = store.get().pairedPhones[0];
  let thermalCalls = 0;
  let stallCalls = 0;
  const perfStore = {
    recordPrepareResult: () => {},
    recordDownloadSample: () => {},
    recordThermalEvent: () => { thermalCalls += 1; },
    recordStall: () => { stallCalls += 1; }
  };

  await coordinator.resolveTorrentStream(
    { infoHash: SAMPLE_HASH, fileIdx: 0 },
    {},
    {
      store,
      perfStore,
      findReadyPairedPhone: async () => ({ selected: p1 }),
      prepareTorrent: async (phone) => ({ streamUrl: `http://${phone.lastIp}:8765/stream/t1/${SAMPLE_HASH}/1/a.mkv`, fileIdx: 0 })
    }
  );

  // Two consecutive thermal+HOL polls count once each
  const hotHolStat = async () => ({
    thermalStatus: "CRITICAL",
    headOfLineBlocked: true,
    diagnosis: { cause: "PHONE_THERMAL_THROTTLE", severity: "critical" }
  });
  await coordinator.getActiveTorrentStat({ store, perfStore, getTorrentStatImpl: hotHolStat });
  await coordinator.getActiveTorrentStat({ store, perfStore, getTorrentStatImpl: hotHolStat });
  assert.equal(thermalCalls, 1);
  assert.equal(stallCalls, 1);

  // Manual playback stall records once and debounces duplicates within 15s
  assert.equal(coordinator.recordPlaybackStall("p1", { perfStore }), true);
  assert.equal(coordinator.recordPlaybackStall("p1", { perfStore }), false);
  assert.equal(stallCalls, 2);
});

function simulation() {
  const coordinator = createRelayPlaybackCoordinator();
  const store = makeStore();
  const [first, second] = store.get().pairedPhones;
  const prepared = (phone, request) => ({
    streamUrl: `http://${phone.deviceId}.invalid/stream/test/${request.infoHash}/7/movie.mkv`,
    torrServerFileId: 7, fileIdx: 2, sessionId: request.sessionId
  });
  const deps = {
    store, skipHealthCheck: true,
    pingPhone: async (ip) => ({ deviceId: ip === first.lastIp ? first.deviceId : second.deviceId, engineReady: true }),
    getStatus: async () => ({ engineReady: true }),
    findReadyPairedPhone: async ({ excludeDeviceIds }) => ({ selected: excludeDeviceIds ? second : first }),
    prepareTorrent: async (...args) => prepared(...args),
    dropTorrent: async () => {}
  };
  const start = (hash = SAMPLE_HASH) => coordinator.resolveTorrentStream({ infoHash: hash, fileIdx: 2 }, {}, deps);
  return { coordinator, deps, first, second, prepared, start };
}

test("Android torrServerFileId reaches the very first stats request", async () => {
  const { coordinator, deps, start } = simulation();
  const { stream } = await start();
  assert.equal(stream.tizenP2p.fileId, 7);
  let id;
  await coordinator.getActiveTorrentStat({ store: deps.store, getTorrentStatImpl: async (_, __, options) => {
    id = options.fileId;
    return null;
  } });
  assert.equal(id, 7);
});

test("cold failover rejects both the active device and a critical backup", async () => {
  const { coordinator, deps, start, first, second } = simulation();
  const { stream } = await start();
  const hot = { ...second, thermalStatus: "CRITICAL" };
  const result = await coordinator.tryFailoverOnDisconnect(stream, 5, {
    ...deps, findReadyPairedPhone: async () => ({ selected: hot, online: [first, hot] })
  });
  assert.equal(result.status, "unavailable");
  assert.equal(coordinator.getActiveSession().phone.deviceId, first.deviceId);
});

test("promoting standby invalidates the standby cache immediately", async () => {
  const { coordinator, deps, first, second, start } = simulation();
  const { stream } = await start();
  const poll = async () => {
    await coordinator.getActiveTorrentStat({
      store: deps.store, pingImpl: deps.pingPhone, prepareImpl: deps.prepareTorrent,
      getTorrentStatImpl: async () => ({ thermalStatus: "CRITICAL", activePeers: 5 })
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
  };
  try {
    await poll();
    assert.equal(coordinator.getStandbyPhone().deviceId, second.deviceId);
    const result = await coordinator.tryFailoverOnDisconnect(stream, 13, deps);
    assert.equal(result.prewarmed, true);
    assert.equal(coordinator.getStandbyPhone(), null);
    await poll();
    assert.equal(coordinator.getStandbyPhone().deviceId, first.deviceId);
  } finally {
    coordinator.clearActiveSession();
  }
});

for (const method of ["tryFailoverOnDisconnect", "reconnectSamePhone"]) {
  test(`late ${method} cannot replace the next movie`, async () => {
    const { coordinator, deps, start, prepared } = simulation();
    const { stream } = await start();
    let finish;
    let dropped;
    let signal;
    const started = new Promise((resolve) => { signal = resolve; });
    const pending = coordinator[method](stream, 32, {
      ...deps,
      prepareTorrent: (phone, request) => new Promise((resolve) => {
        finish = () => resolve(prepared(phone, request));
        signal();
      }),
      dropTorrent: async (_, hash, opts) => { dropped = { hash, id: opts.sessionId }; }
    });
    await started;
    const next = await start("b".repeat(40));
    finish();
    assert.equal((await pending).reason, "superseded");
    assert.equal(coordinator.getActiveSession().infoHash, next.stream.infoHash);
    assert.equal(dropped.hash, SAMPLE_HASH);
    assert.ok(dropped.id && dropped.id !== next.stream.tizenP2p.sessionId);
  });
}

test("prewarm carries only the active URL's playback fraction", async () => {
  const { coordinator, deps, start } = simulation();
  const { stream } = await start();
  coordinator.updatePlaybackPosition(stream.url, 600, 2400);
  coordinator.updatePlaybackPosition("unrelated", 10, 100);
  let fraction;
  try {
    await coordinator.getActiveTorrentStat({
      store: deps.store, pingImpl: deps.pingPhone,
      getTorrentStatImpl: async () => ({ thermalStatus: "SEVERE", activePeers: 3 }),
      prepareImpl: async (phone, request) => {
        fraction = request.playbackFraction;
        return deps.prepareTorrent(phone, request);
      }
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
    assert.equal(fraction, 0.25);
  } finally {
    coordinator.clearActiveSession();
  }
});
