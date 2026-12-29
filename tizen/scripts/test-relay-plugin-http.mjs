import assert from "node:assert/strict";
import dgram from "node:dgram";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import test from "node:test";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const pluginHttpPath = path.resolve(__dirname, "../services/plugin-http.cjs");
const { createPluginHttpServer } = require(pluginHttpPath);

function httpJson(url, { method = "GET", body = null } = {}) {
  return new Promise((resolve, reject) => {
    const parsed = new URL(url);
    const payload = body ? Buffer.from(JSON.stringify(body), "utf8") : null;
    const req = http.request(
      {
        hostname: parsed.hostname,
        port: parsed.port,
        path: parsed.pathname + parsed.search,
        method,
        headers: payload
          ? { "Content-Type": "application/json", "Content-Length": payload.length }
          : {}
      },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          try {
            resolve({ status: res.statusCode, json: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
          } catch (err) {
            reject(err);
          }
        });
      }
    );
    req.on("error", reject);
    if (payload) req.write(payload);
    req.end();
  });
}

test("plugin-http.cjs serves /relay-network-info and /relay-discover against real UDP v2 responder", async () => {
  const udpResponder = dgram.createSocket("udp4");
  await new Promise((resolve) => udpResponder.bind(0, "127.0.0.1", resolve));
  const udpPort = udpResponder.address().port;

  udpResponder.on("message", (msg, rinfo) => {
    if (msg.toString("utf8").trim() === "NUVIO_DISCOVER_V2") {
      const reply = Buffer.from(
        JSON.stringify({
          type: "nuvio-relay",
          deviceId: "udp-phone-1",
          deviceName: "Loopback Phone",
          port: 8765,
          protocolVersion: 1,
          apiRevision: 2,
          engineReady: true,
          activeStreams: 0,
          thermalStatus: "OK"
        }),
        "utf8"
      );
      udpResponder.send(reply, rinfo.port, rinfo.address);
    }
  });

  const server = createPluginHttpServer({ port: 0 });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const baseUrl = `http://127.0.0.1:${server.address().port}`;

  try {
    const netInfo = await httpJson(`${baseUrl}/relay-network-info`);
    assert.equal(netInfo.status, 200);
    assert.equal(netInfo.json.returnValue, true);
    assert.ok(Array.isArray(netInfo.json.interfaces));
    for (const iface of netInfo.json.interfaces) {
      assert.equal("_rank" in iface, false, "Internal _rank property must not leak in response");
    }

    const disc = await httpJson(`${baseUrl}/relay-discover`, {
      method: "POST",
      body: { timeoutMs: 400, port: udpPort, targets: ["127.0.0.1"] }
    });
    assert.equal(disc.status, 200);
    assert.equal(disc.json.returnValue, true);
    assert.equal(disc.json.devices.length, 1);
    assert.equal(disc.json.devices[0].deviceId, "udp-phone-1");
    assert.equal(disc.json.devices[0].apiRevision, 2);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    await new Promise((resolve) => udpResponder.close(resolve));
  }
});

test("plugin-http.cjs added relay discovery routes remain strict ES5 for Node 4.4.3", () => {
  const source = fs.readFileSync(pluginHttpPath, "utf8");
  const startIdx = source.indexOf('"/relay-network-info"');
  const endIdx = source.indexOf('"/health"', startIdx);
  assert.ok(startIdx > 0 && endIdx > startIdx);
  const block = source.slice(startIdx, endIdx);
  assert.equal(/\b(const|let)\s+/.test(block), false, "No const/let allowed in ES5 Node 4 block");
  assert.equal(/=>/.test(block), false, "No arrow functions allowed in ES5 Node 4 block");
  assert.equal(/\?\./.test(block), false, "No optional chaining allowed in ES5 Node 4 block");
  assert.equal(/`/.test(block), false, "No template literals allowed in ES5 Node 4 block");
});

test("plugin-http.cjs /relay-discover tolerates failing UDP targets without aborting discovery", async () => {
  const udpResponder = dgram.createSocket("udp4");
  await new Promise((resolve) => udpResponder.bind(0, "127.0.0.1", resolve));
  const udpPort = udpResponder.address().port;

  udpResponder.on("message", (msg, rinfo) => {
    if (msg.toString("utf8").trim() === "NUVIO_DISCOVER_V2") {
      const reply = Buffer.from(
        JSON.stringify({
          type: "nuvio-relay",
          deviceId: "udp-phone-resilient",
          deviceName: "Resilient Phone",
          port: 8765,
          protocolVersion: 1,
          apiRevision: 2,
          engineReady: true
        }),
        "utf8"
      );
      udpResponder.send(reply, rinfo.port, rinfo.address);
    }
  });

  const server = createPluginHttpServer({ port: 0 });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const baseUrl = `http://127.0.0.1:${server.address().port}`;

  try {
    const disc = await httpJson(`${baseUrl}/relay-discover`, {
      method: "POST",
      body: {
        timeoutMs: 450,
        port: udpPort,
        targets: ["240.0.0.1", "255.255.255.255", "127.0.0.1"]
      }
    });
    assert.equal(disc.status, 200);
    assert.equal(disc.json.returnValue, true);
    assert.equal(disc.json.devices.length, 1);
    assert.equal(disc.json.devices[0].deviceId, "udp-phone-resilient");
  } finally {
    await new Promise((resolve) => server.close(resolve));
    await new Promise((resolve) => udpResponder.close(resolve));
  }
});
