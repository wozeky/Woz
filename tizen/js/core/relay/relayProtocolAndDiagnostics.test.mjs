import assert from "node:assert/strict";
import test from "node:test";
import { buildDiagnosticReport, formatDiagnosticText, redactSensitiveData } from "./relayDiagnostics.js";
import {
  buildBaseUrl,
  classifyLanReadiness,
  pingPhone,
  pollPairingStatus,
  redactRelaySecret,
  requestPairing,
  runLanSpeedTest
} from "./relayProtocol.js";
import { createMemoryStorage, createRelaySettingsStore } from "./relaySettingsStore.js";

test("PIN pairing and 1-tap approval polling send exact v1 contract payloads", async () => {
  const calls = [];
  const fetchImpl = async (url, options = {}) => {
    calls.push({ url, method: options.method, body: options.body ? JSON.parse(options.body) : null });
    if (url.endsWith("/api/v1/pair/request")) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ requestId: "req-42", status: "pending" })
      };
    }
    if (url.includes("/api/v1/pair/status?requestId=req-42")) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ status: "approved", token: "super-secret-token", deviceId: "phone-99", deviceName: "Pixel 9" })
      };
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const req = await requestPairing("192.168.1.50", 8765, {
    tvId: "tv-1",
    tvName: "Samsung QN90C",
    pin: "654321",
    fetchImpl
  });
  assert.equal(req.requestId, "req-42");
  assert.equal(calls[0].method, "POST");
  assert.deepEqual(calls[0].body, { tvId: "tv-1", tvName: "Samsung QN90C", pin: "654321" });

  const status = await pollPairingStatus("192.168.1.50", 8765, req.requestId, { fetchImpl });
  assert.equal(status.status, "approved");
  assert.equal(status.deviceId, "phone-99");
});

test("runLanSpeedTest computes RTT, Mbps, bytesTransferred, and readiness", async () => {
  const progressEvents = [];
  const chunk = new Uint8Array(512 * 1024);
  const fetchImpl = async (url, options = {}) => {
    assert.equal(options.headers["X-Nuvio-Token"], "secret-tok");
    if (url.includes("/api/v1/speedtest/ping")) {
      return { ok: true, status: 200 };
    }
    if (url.includes("/api/v1/speedtest?bytes=")) {
      let sent = 0;
      return {
        ok: true,
        status: 200,
        body: {
          getReader() {
            return {
              async read() {
                if (sent >= 4) {
                  return { done: true, value: undefined };
                }
                sent += 1;
                return { done: false, value: chunk };
              }
            };
          }
        }
      };
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const result = await runLanSpeedTest(
    { lastIp: "192.168.1.50", port: 8765, token: "secret-tok" },
    {
      bytes: 2 * 1024 * 1024,
      onProgress: (ev) => progressEvents.push(ev),
      fetchImpl
    }
  );
  assert.equal(result.bytesTransferred, 2 * 1024 * 1024);
  assert.equal(result.downloadMbps > 0, true);
  assert.equal(result.rttMs >= 0, true);
  assert.equal(typeof result.readiness, "string");
  assert.equal(progressEvents.length, 4);
  assert.equal(progressEvents[3].percent, 100);

  assert.equal(classifyLanReadiness(140), "REMUX_4K_READY");
  assert.equal(classifyLanReadiness(65), "UHD_READY");
  assert.equal(classifyLanReadiness(20), "HD_ONLY");
  assert.equal(classifyLanReadiness(5), "BOTTLENECK");
});

test("diagnostics and error redaction never leak tokens, PINs, or stream tokens", () => {
  const secretToken = "TOP_SECRET_NUVIO_TOKEN_98765";
  const redactedMessage = redactRelaySecret(
    `Error with X-Nuvio-Token: ${secretToken} on http://192.168.1.50:8765/stream/STREAM_TOK_XYZ/movie.mkv`,
    secretToken
  );
  assert.equal(redactedMessage.includes(secretToken), false);
  assert.equal(redactedMessage.includes("STREAM_TOK_XYZ"), false);

  const store = createRelaySettingsStore({ storage: createMemoryStorage(), storageKey: "testDiag" });
  store.upsertPairedPhone({
    deviceId: "p1",
    name: "Galaxy",
    lastIp: "192.168.1.50",
    port: 8765,
    token: secretToken,
    priority: 0
  });

  const report = buildDiagnosticReport({
    store,
    activeSession: {
      phone: store.get().pairedPhones[0],
      infoHash: "0123456789abcdef0123456789abcdef01234567",
      fileIdx: 0,
      playbackUrl: "http://192.168.1.50:8765/stream/STREAM_TOK_XYZ/movie.mkv",
      startedAt: Date.now(),
      lastStatus: { engineReady: true, pin: "112233", authorization: "Bearer abcdef" }
    },
    lastLanTest: { rttMs: 4, downloadMbps: 185.2, bytesTransferred: 16777216, durationMs: 720, readiness: "REMUX_4K_READY" },
    risks: [{ category: "CODEC_AUDIO_UNSUPPORTED", severity: "warning", title: "Unsupported audio codec (TrueHD)", detail: "Silent" }]
  });

  const serialized = JSON.stringify(report);
  const formatted = formatDiagnosticText(report);
  assert.equal(serialized.includes(secretToken), false);
  assert.equal(serialized.includes("STREAM_TOK_XYZ"), false);
  assert.equal(serialized.includes("112233"), false);
  assert.equal(formatted.includes(secretToken), false);
  assert.equal(formatted.includes("STREAM_TOK_XYZ"), false);
  assert.equal(formatted.includes("185.2 Mbps"), true);
  assert.equal(formatted.includes("Codec/AVPlay: Unsupported audio codec (TrueHD)"), true);

  const deep = redactSensitiveData({ nested: { token: "t", pin: "999999", ok: "keep" } });
  assert.equal(deep.nested.token, "[REDACTED]");
  assert.equal(deep.nested.pin, "[REDACTED]");
  assert.equal(deep.nested.ok, "keep");
});

test("buildBaseUrl strips BiDi/control chars, avoids double ports, validates ports and URLs", () => {
  assert.equal(buildBaseUrl("\u200E192\u200F,168\u200B,1\uFEFF,45\u00A0"), "http://192.168.1.45:8765");
  assert.equal(buildBaseUrl("http://\u200E192,168,1,45:9000/api/v1/ping"), "http://192.168.1.45:9000");
  assert.equal(buildBaseUrl("https://\u200F192.168.1.45\u200B"), "https://192.168.1.45:8765");
  assert.equal(buildBaseUrl("192.168.1.45:8765", 8765), "http://192.168.1.45:8765");
  assert.equal(buildBaseUrl("192.168.1.45:8123", 8765), "http://192.168.1.45:8123");
  assert.equal(buildBaseUrl("192.168.1.45", 9090), "http://192.168.1.45:9090");

  assert.throws(() => buildBaseUrl("192.168.1.45:0"), /Invalid relay port/);
  assert.throws(() => buildBaseUrl("192.168.1.45:65536"), /Invalid relay port/);
  assert.throws(() => buildBaseUrl("192.168.1.45:abc"), /Invalid relay port/);
  assert.throws(() => buildBaseUrl("192.168.1.45", 70000), /Invalid relay port/);
  assert.throws(() => buildBaseUrl("192.168.1.45:8765:8765"), /Invalid relay/);
  assert.throws(() => buildBaseUrl("\u200E\u200F\u200B"), /Missing relay/);
});

test("pingPhone invokes globalThis.fetch with globalThis receiver (no Illegal invocation)", async () => {
  const originalFetch = globalThis.fetch;
  let capturedReceiver = null;
  let capturedUrl = "";
  globalThis.fetch = function mockGlobalFetch(url) {
    capturedReceiver = this;
    capturedUrl = url;
    return Promise.resolve({
      ok: true,
      status: 200,
      json: async () => ({ deviceId: "p1", deviceName: "Phone", port: 8765, engineReady: true })
    });
  };
  try {
    const res = await pingPhone("192.168.1.77", 8765, { timeoutMs: 1000 });
    assert.equal(capturedReceiver, globalThis);
    assert.equal(capturedUrl, "http://192.168.1.77:8765/api/v1/ping");
    assert.equal(res.deviceId, "p1");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("fetchWithTimeout aborts hung response.json() body reads and chunkTimeoutMs aborts stalled speedtest", async () => {
  await assert.rejects(
    () =>
      pingPhone("192.168.1.77", 8765, {
        timeoutMs: 120,
        fetchImpl: async () => ({
          ok: true,
          status: 200,
          json: () => new Promise(() => {}) // never resolves
        })
      }),
    /timed out/i
  );

  await assert.rejects(
    () =>
      runLanSpeedTest(
        { lastIp: "192.168.1.77", port: 8765, token: "test-token-12345" },
        {
          bytes: 1024 * 1024,
          timeoutMs: 3000,
          chunkTimeoutMs: 500,
          fetchImpl: async (url) => {
            if (url.includes("/speedtest/ping")) return { ok: true, status: 200 };
            return {
              ok: true,
              status: 200,
              body: {
                getReader: () => ({
                  read: () => new Promise(() => {}),
                  cancel: async () => {}
                })
              }
            };
          }
        }
      ),
    /timed out/i
  );

  // Short (<4 char) dummy secret must not corrupt error prose, while real tokens/PINs are masked.
  assert.equal(redactRelaySecret("LAN speed test timed out", "t"), "LAN speed test timed out");
  assert.equal(redactRelaySecret("Token test-token-12345 rejected", "test-token-12345"), "Token [REDACTED] rejected");
  assert.equal(redactRelaySecret("PIN 482913 expired", "482913"), "PIN [REDACTED] expired");
});

test("redactRelaySecret masks tracker passkeys, announce hashes, and magnet tr=", () => {
  const raw = "https://pt.example/announce/0123456789abcdef0123456789abcdef?passkey=PK99&key=K88&tr=udp://tracker.foo:1337";
  const redacted = redactRelaySecret(raw);
  assert.equal(redacted.includes("0123456789abcdef0123456789abcdef"), false);
  assert.equal(redacted.includes("PK99"), false);
  assert.equal(redacted.includes("K88"), false);
  assert.equal(redacted.includes("tracker.foo"), false);
});
