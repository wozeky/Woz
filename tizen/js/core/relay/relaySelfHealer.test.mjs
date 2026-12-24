import assert from "node:assert/strict";
import test from "node:test";
import { createRelaySelfHealer, FAILOVER_COOLDOWN_MS, RECONNECT_WINDOW_MS } from "./relaySelfHealer.js";

test("RelaySelfHealer enforces max 2 reconnects per 90s and 45s failover cooldown", () => {
  let now = 100000;
  const healer = createRelaySelfHealer({ nowMs: () => now });

  const r1 = healer.decideRecovery({ mediaErrorCode: 2, phoneHealthy: true });
  assert.equal(r1.action, "RECONNECT_SAME_PHONE");

  const r2 = healer.decideRecovery({ mediaErrorCode: 2, phoneHealthy: true });
  assert.equal(r2.action, "RECONNECT_SAME_PHONE");

  // 3rd attempt within 90s window must not loop same-phone reconnect -> escalates to failover
  const r3 = healer.decideRecovery({ mediaErrorCode: 2, phoneHealthy: true });
  assert.equal(r3.action, "FAILOVER_BACKUP_PHONE");

  // Immediately after failover, cooldown prevents thrashing
  const r4 = healer.decideRecovery({ mediaErrorCode: 2, phoneHealthy: false, allowLastResortReconnect: false });
  assert.equal(r4.action, "SURFACE_ERROR");

  // After cooldown & window pass, recovery is allowed again
  now += Math.max(RECONNECT_WINDOW_MS, FAILOVER_COOLDOWN_MS) + 1000;
  const r5 = healer.decideRecovery({ mediaErrorCode: 2, phoneHealthy: false });
  assert.equal(r5.action, "FAILOVER_BACKUP_PHONE");
});

test("RelaySelfHealer classifies codec errors as NONE and thermal/swarm server diagnoses accurately", () => {
  const healer = createRelaySelfHealer();
  const codec = healer.decideRecovery({ errorDetail: "Unsupported audio decoder codec" });
  assert.equal(codec.cause, "CODEC_AUDIO_INCOMPATIBLE");
  assert.equal(codec.action, "NONE");

  const thermal = healer.decideRecovery({
    phoneHealthy: false,
    phoneStatus: { thermalStatus: "CRITICAL" }
  });
  assert.equal(thermal.cause, "PHONE_THERMAL_THROTTLE");
  assert.equal(thermal.action, "FAILOVER_BACKUP_PHONE");
});
