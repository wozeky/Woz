const RECONNECT_WINDOW_MS = 90000;
const MAX_RECONNECTS_PER_WINDOW = 2;
const FAILOVER_COOLDOWN_MS = 45000;

export function createRelaySelfHealer({ nowMs = () => Date.now() } = {}) {
  let reconnectTimestamps = [];
  let lastFailoverAt = 0;
  let lastDiagnosis = {
    cause: "HEALTHY",
    confidencePct: 90,
    action: "NONE",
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
        detail: serverDiag.detail || "",
        recommendation: serverDiag.recommendation || ""
      };
    }

    const thermal = String(phoneStatus?.thermalStatus || "").toUpperCase();
    if (thermal === "CRITICAL" || thermal === "EMERGENCY" || thermal === "SHUTDOWN") {
      return {
        cause: "PHONE_THERMAL_THROTTLE",
        confidencePct: 90,
        detail: `Relay phone thermal state is ${thermal}.`,
        recommendation: "Switch to a cooler backup phone or let the phone cool down."
      };
    }

    if (phoneStatus && phoneStatus.engineReady === false) {
      return {
        cause: "ENGINE_UNRESPONSIVE",
        confidencePct: 92,
        detail: "Torrent engine on relay phone is offline or restarting.",
        recommendation: "Fail over to a backup phone or wait for engine recovery."
      };
    }

    if (/codec|unsupported|decoder|audio/.test(errText)) {
      return {
        cause: "CODEC_AUDIO_INCOMPATIBLE",
        confidencePct: 82,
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
        detail: "Playback connection to relay phone was interrupted.",
        recommendation: "Verify Wi-Fi signal or fail over to backup phone."
      };
    }

    if (/generic|avplay|pipeline|buffer/.test(errText)) {
      return {
        cause: "AVPLAY_PIPELINE_STALL",
        confidencePct: 70,
        detail: "TV AVPlay pipeline stalled during playback.",
        recommendation: "Reconnect from the current timestamp."
      };
    }

    return {
      cause: "HEALTHY",
      confidencePct: 60,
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

      let action = "SURFACE_ERROR";
      if (diagnosis.cause === "CODEC_AUDIO_INCOMPATIBLE") {
        action = "NONE";
      } else if (phoneHealthy && canReconnect) {
        action = "RECONNECT_SAME_PHONE";
        reconnectTimestamps.push(now);
      } else if (!phoneHealthy && canFailover) {
        action = "FAILOVER_BACKUP_PHONE";
        lastFailoverAt = now;
      } else if (canReconnect && context.allowLastResortReconnect !== false) {
        action = "RECONNECT_SAME_PHONE";
        reconnectTimestamps.push(now);
      } else if (canFailover) {
        action = "FAILOVER_BACKUP_PHONE";
        lastFailoverAt = now;
      }

      lastDiagnosis = {
        ...diagnosis,
        action,
        reconnectAttemptsInWindow: reconnectTimestamps.length,
        failoverCooldownActive: now - lastFailoverAt < FAILOVER_COOLDOWN_MS,
        decidedAt: now
      };
      return { ...lastDiagnosis };
    },

    getLastDiagnosis() {
      return { ...lastDiagnosis };
    },

    reset() {
      reconnectTimestamps = [];
      lastFailoverAt = 0;
      lastDiagnosis = {
        cause: "HEALTHY",
        confidencePct: 90,
        action: "NONE",
        detail: ""
      };
    }
  };
}

export const RelaySelfHealer = createRelaySelfHealer();
export { RECONNECT_WINDOW_MS, MAX_RECONNECTS_PER_WINDOW, FAILOVER_COOLDOWN_MS };
