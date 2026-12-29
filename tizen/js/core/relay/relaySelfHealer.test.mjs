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
  assert.equal(thermal.skipPrimaryHealthCheck, true);
});

test("RelaySelfHealer rolls back failover cooldown when failover fails and prioritizes critical thermal/engine errors (Bugs #19, #20)", () => {
  let now = 200000;
  const healer = createRelaySelfHealer({ nowMs: () => now });

  // Critical thermal must skip same-phone reconnect even if ping reports phoneHealthy: true
  const hot = healer.decideRecovery({
    phoneHealthy: true,
    phoneStatus: { thermalStatus: "CRITICAL" }
  });
  assert.equal(hot.action, "FAILOVER_BACKUP_PHONE");
  assert.equal(hot.skipPrimaryHealthCheck, true);

  // If that failover attempt fails, cooldown must be rolled back immediately (Bug #19)
  healer.recordFailoverOutcome({ succeeded: false });
  now += 1000;
  const retryFailover = healer.decideRecovery({
    phoneHealthy: false,
    allowLastResortReconnect: false
  });
  assert.equal(retryFailover.action, "FAILOVER_BACKUP_PHONE");

  // Once failover succeeds, cooldown stays active
  healer.recordFailoverOutcome({ succeeded: true });
  now += 1000;
  const blockedByCooldown = healer.decideRecovery({
    phoneHealthy: false,
    allowLastResortReconnect: false
  });
  assert.equal(blockedByCooldown.action, "SURFACE_ERROR");

  // ENGINE_UNRESPONSIVE also bypasses primary health check after cooldown
  now += FAILOVER_COOLDOWN_MS + 1000;
  const unresponsive = healer.decideRecovery({
    phoneHealthy: true,
    phoneStatus: { engineReady: false }
  });
  assert.equal(unresponsive.cause, "ENGINE_UNRESPONSIVE");
  assert.equal(unresponsive.action, "FAILOVER_BACKUP_PHONE");
  assert.equal(unresponsive.skipPrimaryHealthCheck, true);
});

test("failover cooldown is committed only after playback advances at the resume position", () => {
  let now = 100000;
  const healer = createRelaySelfHealer({ nowMs: () => now });
  const start = () => {
    assert.equal(healer.decideRecovery({ phoneHealthy: false }).action, "FAILOVER_BACKUP_PHONE");
    healer.awaitPlayback("next", 500);
  };
  start();
  healer.observePlayback("old", 500, true);
  healer.observePlayback("old", 501, true);
  healer.observePlayback("next", 0, true);
  healer.observePlayback("next", 1, true);
  healer.observePlayback("next", 500, false);
  healer.observePlayback("next", 501, true);
  healer.rejectPlayback("next");
  assert.equal(healer.getLastDiagnosis().failoverCooldownActive, false);
  start();
  now += 31000;
  healer.observePlayback("next", 500, true);
  assert.equal(healer.getLastDiagnosis().failoverCooldownActive, false);
  start();
  healer.observePlayback("next", 500, true);
  healer.observePlayback("next", 500.4, true);
  healer.rejectPlayback("next");
  assert.equal(healer.getLastDiagnosis().failoverCooldownActive, true);
});
