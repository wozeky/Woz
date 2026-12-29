const RECONNECT_WINDOW_MS = 90000;
const MAX_RECONNECTS_PER_WINDOW = 2;
const FAILOVER_COOLDOWN_MS = 45000;

export function createRelaySelfHealer({ nowMs = () => Date.now() } = {}) {
  let reconnectTimestamps = [];
  let lastFailoverAt = 0;
  let previousFailoverAt = 0;
  let failoverPending = false;
  let lastDiagnosis = {
    cause: "HEALTHY",
    confidencePct: 90,
    action: "NONE",
    skipPrimaryHealthCheck: false,
    detail: ""
  };

  function pruneReconnects(now) {
    reconnectTimestamps = reconnectTimestamps.filter((ts) => now - ts <= RECONNECT_WINDOW_MS);
  }

  function classifyError({ mediaErrorCode = 0, avplayError = "", errorDetail = "", torrentStat = null, phoneStatus = null } = {}) {
    const errText = `${String(avplayError || "")} ${String(errorDetail || "")}`.toLowerCase();
    const serverDiag = torrentStat?.diagnosis || null;
    if (serverDiag?.cause && serverDiag.cause !== "HEALTHY") {
      return {
        cause: serverDiag.cause,
        confidencePct: Number(serverDiag.confidencePct) || 80,
        severity: serverDiag.severity || "",
        detail: serverDiag.detail || "",
        recommendation: serverDiag.recommendation || ""
      };
    }

    const thermal = String(phoneStatus?.thermalStatus || torrentStat?.thermalStatus || "").toUpperCase();
    if (thermal === "CRITICAL" || thermal === "EMERGENCY" || thermal === "SHUTDOWN") {
      return {
        cause: "PHONE_THERMAL_THROTTLE",
        confidencePct: 90,
        severity: "critical",
        detail: `Relay phone thermal state is ${thermal}.`,
        recommendation: "Switch to a cooler backup phone or let the phone cool down."
      };
    }

    if (phoneStatus && phoneStatus.engineReady === false) {
      return {
        cause: "ENGINE_UNRESPONSIVE",
        confidencePct: 92,
        severity: "critical",
        detail: "Torrent engine on relay phone is offline or restarting.",
        recommendation: "Fail over to a backup phone or wait for engine recovery."
      };
    }

    if (/codec|unsupported|decoder|audio/.test(errText)) {
      return {
        cause: "CODEC_AUDIO_INCOMPATIBLE",
        confidencePct: 82,
        severity: "warning",
        detail: "AVPlay reported a media codec incompatibility.",
        recommendation: "Try switching to an E-AC-3/AC-3/AAC track or enable audio conversion."
      };
    }

    if (
      mediaErrorCode === 2 ||
      /connection|disconnected|refused|timeout|http|network|invalid_uri/.test(errText)
    ) {
      return {
        cause: "LAN_OR_PHONE_DISCONNECT",
        confidencePct: 78,
        severity: "warning",
        detail: "Playback connection to relay phone was interrupted.",
        recommendation: "Verify Wi-Fi signal or fail over to backup phone."
      };
    }

    if (/generic|avplay|pipeline|buffer/.test(errText)) {
      return {
        cause: "AVPLAY_PIPELINE_STALL",
        confidencePct: 70,
        severity: "warning",
        detail: "TV AVPlay pipeline stalled during playback.",
        recommendation: "Reconnect from the current timestamp."
      };
    }

    return {
      cause: "HEALTHY",
      confidencePct: 60,
      severity: "ok",
      detail: "",
      recommendation: ""
    };
  }

  return {
    decideRecovery(context = {}) {
      const now = nowMs();
      pruneReconnects(now);
      const diagnosis = classifyError(context);
      const phoneHealthy = context.phoneHealthy === true;
      const canFailover = now - lastFailoverAt >= FAILOVER_COOLDOWN_MS;
      const canReconnect = reconnectTimestamps.length < MAX_RECONNECTS_PER_WINDOW;
      const thermalRaw = String(context.phoneStatus?.thermalStatus || context.torrentStat?.thermalStatus || "").toUpperCase();
      const criticalThermal =
        diagnosis.cause === "PHONE_THERMAL_THROTTLE" &&
        (diagnosis.severity === "critical" ||
          thermalRaw === "CRITICAL" ||
          thermalRaw === "EMERGENCY" ||
          thermalRaw === "SHUTDOWN");

      let action = "SURFACE_ERROR";
      let skipPrimaryHealthCheck = false;
      if (diagnosis.cause === "CODEC_AUDIO_INCOMPATIBLE") {
        action = "NONE";
      } else if ((criticalThermal || diagnosis.cause === "ENGINE_UNRESPONSIVE") && canFailover) {
        // Bug #20 fix: never keep reconnecting to an overheating or unresponsive phone.
        action = "FAILOVER_BACKUP_PHONE";
        skipPrimaryHealthCheck = true;
        previousFailoverAt = lastFailoverAt;
        lastFailoverAt = now;
        failoverPending = true;
      } else if (phoneHealthy && canReconnect) {
        action = "RECONNECT_SAME_PHONE";
        reconnectTimestamps.push(now);
      } else if (!phoneHealthy && canFailover) {
        action = "FAILOVER_BACKUP_PHONE";
        previousFailoverAt = lastFailoverAt;
        lastFailoverAt = now;
        failoverPending = true;
      } else if (canReconnect && context.allowLastResortReconnect !== false) {
        action = "RECONNECT_SAME_PHONE";
        reconnectTimestamps.push(now);
      } else if (canFailover) {
        // Escalated after reconnect budget exhausted: bypass primary ping check so coordinator honors SelfHealer.
        action = "FAILOVER_BACKUP_PHONE";
        skipPrimaryHealthCheck = true;
        previousFailoverAt = lastFailoverAt;
        lastFailoverAt = now;
        failoverPending = true;
      }

      lastDiagnosis = {
        ...diagnosis,
        action,
        skipPrimaryHealthCheck,
        reconnectAttemptsInWindow: reconnectTimestamps.length,
        failoverCooldownActive: now - lastFailoverAt < FAILOVER_COOLDOWN_MS,
        decidedAt: now
      };
      return { ...lastDiagnosis };
    },

    // Bug #19 fix: roll back cooldown when a failover attempt fails so backup recovery isn't locked out for 45s.
    recordFailoverOutcome({ succeeded = false } = {}) {
      if (!succeeded && failoverPending) {
        lastFailoverAt = previousFailoverAt;
        failoverPending = false;
        lastDiagnosis = {
          ...lastDiagnosis,
          failoverCooldownActive: nowMs() - lastFailoverAt < FAILOVER_COOLDOWN_MS
        };
      } else if (succeeded) {
        failoverPending = false;
      }
    },

    getLastDiagnosis() {
      return { ...lastDiagnosis };
    },

    reset() {
      reconnectTimestamps = [];
      lastFailoverAt = 0;
      previousFailoverAt = 0;
      failoverPending = false;
      lastDiagnosis = {
        cause: "HEALTHY",
        confidencePct: 90,
        action: "NONE",
        skipPrimaryHealthCheck: false,
        detail: ""
      };
    }
  };
}

export const RelaySelfHealer = createRelaySelfHealer();
export { RECONNECT_WINDOW_MS, MAX_RECONNECTS_PER_WINDOW, FAILOVER_COOLDOWN_MS };
