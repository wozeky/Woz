import { formatAudioCodecName, getAuthoritativeAudioCodecValue } from "../player/audioTrackCodecMetadata.js";

const NATIVE_SAFE_CODECS = new Set([
  "AC-3",
  "E-AC-3",
  "E-AC-3-JOC",
  "AAC",
  "MP3",
  "MP2",
  "FLAC",
  "WAV",
  "Opus",
  "Vorbis"
]);

const UNSUPPORTED_AVPLAY_CODECS = new Set([
  "TrueHD",
  "TrueHD Atmos",
  "MLP",
  "DTS",
  "DTS-HD",
  "DTS Express"
]);

const CODEC_QUALITY_RANK = {
  "E-AC-3-JOC": 100,
  "E-AC-3": 90,
  "AC-3": 80,
  AAC: 70,
  FLAC: 60,
  Opus: 55,
  Vorbis: 50,
  WAV: 45,
  MP3: 40,
  MP2: 30
};

const LANGUAGE_ALIASES = {
  en: "en",
  eng: "en",
  english: "en",
  tr: "tr",
  tur: "tr",
  turkish: "tr",
  de: "de",
  deu: "de",
  ger: "de",
  german: "de",
  fr: "fr",
  fra: "fr",
  fre: "fr",
  french: "fr",
  es: "es",
  spa: "es",
  spanish: "es",
  it: "it",
  ita: "it",
  italian: "it",
  pt: "pt",
  por: "pt",
  portuguese: "pt",
  ru: "ru",
  rus: "ru",
  russian: "ru",
  ja: "ja",
  jpn: "ja",
  japanese: "ja",
  ko: "ko",
  kor: "ko",
  korean: "ko",
  ar: "ar",
  ara: "ar",
  arabic: "ar",
  nl: "nl",
  nld: "nl",
  dut: "nl",
  dutch: "nl",
  pl: "pl",
  pol: "pl",
  polish: "pl"
};

function unwrapTrack(trackOrOption) {
  if (!trackOrOption || typeof trackOrOption !== "object") {
    return {};
  }
  if (trackOrOption.entry?.track && typeof trackOrOption.entry.track === "object") {
    return trackOrOption.entry.track;
  }
  return trackOrOption.track && typeof trackOrOption.track === "object" ? trackOrOption.track : trackOrOption;
}

function normalizeLanguageBase(value) {
  const raw = String(value || "")
    .trim()
    .toLowerCase();
  if (!raw || raw === "und" || raw === "unknown" || raw === "system" || raw === "off") {
    return "";
  }
  const base = raw.split(/[-_]/)[0];
  return LANGUAGE_ALIASES[raw] || LANGUAGE_ALIASES[base] || base;
}

function extractTrackLanguage(trackOrOption) {
  const track = unwrapTrack(trackOrOption);
  return normalizeLanguageBase(
    track.language ||
      track.lang ||
      track.languageCode ||
      track.track_lang ||
      trackOrOption?.languageKey ||
      trackOrOption?.language ||
      trackOrOption?.languageText ||
      trackOrOption?.entry?.language ||
      ""
  );
}

function extractTrackCodecText(trackOrOption) {
  const track = unwrapTrack(trackOrOption);
  const authoritative = getAuthoritativeAudioCodecValue(track);
  if (authoritative) {
    return authoritative;
  }
  const candidates = [
    track.codec,
    track.codecs,
    track.audioCodec,
    track.codec_name,
    track.sampleMimeType,
    track.mimeType,
    trackOrOption?.secondary,
    trackOrOption?.entry?.secondary,
    trackOrOption?.metadata,
    trackOrOption?.entry?.metadata,
    track.title,
    track.label,
    trackOrOption?.label,
    trackOrOption?.entry?.label
  ];
  for (const candidate of candidates) {
    const text = String(candidate || "").trim();
    if (text && detectCodecName(text)) {
      return text;
    }
  }
  for (const candidate of candidates) {
    const text = String(candidate || "").trim();
    if (text) {
      return text;
    }
  }
  return "";
}

function detectCodecName(rawText) {
  const text = String(rawText || "").trim();
  if (!text) {
    return "";
  }
  if (/\bmlp\b/i.test(text)) {
    return "MLP";
  }
  if (/\btruehd\b/i.test(text) && /\batmos\b/i.test(text)) {
    return "TrueHD Atmos";
  }
  if (/\be-ac-3\b/i.test(text) && !/\bjoc\b|\batmos\b/i.test(text)) {
    return "E-AC-3";
  }
  const formatted = formatAudioCodecName(text);
  if (formatted) {
    return formatted;
  }
  if (/\bpcm\b|\blpcm\b/i.test(text)) {
    return "WAV";
  }
  return "";
}

export function isTrackCompatibleWithTizenAvPlay(trackOrOption = {}) {
  const rawCodec = extractTrackCodecText(trackOrOption);
  const codec = detectCodecName(rawCodec);

  if (!codec) {
    return {
      compatible: true,
      risk: "unknown",
      codec: rawCodec || "unknown",
      reason: "Audio codec metadata is unavailable; AVPlay compatibility cannot be verified."
    };
  }

  if (UNSUPPORTED_AVPLAY_CODECS.has(codec)) {
    return {
      compatible: false,
      risk: "unsupported",
      codec,
      reason: `${codec} is commonly unsupported or silent on modern Samsung Tizen AVPlay.`
    };
  }

  if (NATIVE_SAFE_CODECS.has(codec)) {
    return {
      compatible: true,
      risk: "safe",
      codec,
      reason: `${codec} is natively supported by Samsung Tizen AVPlay.`
    };
  }

  return {
    compatible: true,
    risk: "unknown",
    codec,
    reason: `${codec} has unverified compatibility on Samsung Tizen AVPlay.`
  };
}

function getCodecRank(codec) {
  return CODEC_QUALITY_RANK[codec] || 10;
}

function isCommentaryTrack(trackOrOption) {
  const track = unwrapTrack(trackOrOption);
  if (track.isCommentary === true) return true;
  const label = `${track.name || ""} ${track.title || ""} ${track.label || ""} ${trackOrOption?.label || ""} ${trackOrOption?.secondary || ""}`;
  return /(commentary|director|audio\s*desc|descriptive|\bvisually\s*impaired\b|\bcomments\b)/i.test(label);
}

export function selectBestCompatibleAudioTrack(tracks = [], preferredLanguage = "") {
  const list = Array.isArray(tracks) ? tracks : [];
  if (!list.length) {
    return null;
  }
  const targetLang = normalizeLanguageBase(preferredLanguage);

  const compatibleCandidates = list
    .map((item, index) => {
      const compatibility = isTrackCompatibleWithTizenAvPlay(item);
      if (compatibility.risk === "unsupported") {
        return null;
      }
      const lang = extractTrackLanguage(item);
      const langMatch = Boolean(targetLang && lang && lang === targetLang);
      return {
        item,
        index,
        compatibility,
        langMatch,
        commentary: isCommentaryTrack(item),
        rank: getCodecRank(compatibility.codec)
      };
    })
    .filter(Boolean);

  if (!compatibleCandidates.length) {
    return null;
  }

  compatibleCandidates.sort((a, b) => {
    if (a.commentary !== b.commentary) {
      return a.commentary ? 1 : -1;
    }
    if (a.langMatch !== b.langMatch) {
      return a.langMatch ? -1 : 1;
    }
    if (a.compatibility.risk === "safe" && b.compatibility.risk !== "safe") {
      return -1;
    }
    if (b.compatibility.risk === "safe" && a.compatibility.risk !== "safe") {
      return 1;
    }
    if (a.rank !== b.rank) {
      return b.rank - a.rank;
    }
    return a.index - b.index;
  });

  return compatibleCandidates[0].item;
}

function estimateStreamBitrateMbps(stream = {}) {
  const reportedMbps = Number(
    stream.estimatedBitrateMbps ||
      stream.tizenP2p?.estimatedBitrateMbps ||
      0
  );
  if (Number.isFinite(reportedMbps) && reportedMbps >= 0.5 && reportedMbps <= 250) {
    return Math.round(reportedMbps * 10) / 10;
  }
  const fileSizeBytes = Number(
    stream.fileSizeBytes ||
      stream.size ||
      stream.tizenP2p?.fileSizeBytes ||
      stream.raw?.behaviorHints?.videoSize ||
      stream.behaviorHints?.videoSize ||
      0
  );
  const durationSeconds = Number(
    stream.durationSeconds ||
      stream.duration ||
      stream.tizenP2p?.audioProbe?.durationSeconds ||
      stream.raw?.durationSeconds ||
      0
  );
  if (fileSizeBytes > 0 && durationSeconds > 60) {
    return Math.round(((fileSizeBytes * 8) / (durationSeconds * 1000000)) * 10) / 10;
  }
  const titleText = String(stream.name || stream.title || stream.behaviorHints?.filename || stream.raw?.title || "").toLowerCase();
  const is4k = /2160p|4k|uhd/.test(titleText);
  const isRemux = /remux/.test(titleText);
  if (is4k && isRemux) {
    return 65;
  }
  if (fileSizeBytes >= 35 * 1024 * 1024 * 1024) {
    return 55;
  }
  if (is4k) {
    return 25;
  }
  if (isRemux) {
    return 30;
  }
  return 10;
}

function isHighBitrateRemuxStream(stream = {}, estimatedMbps = 0) {
  const titleText = String(stream.name || stream.title || stream.behaviorHints?.filename || stream.raw?.title || "").toLowerCase();
  const fileSizeBytes = Number(
    stream.fileSizeBytes ||
      stream.size ||
      stream.tizenP2p?.fileSizeBytes ||
      stream.raw?.behaviorHints?.videoSize ||
      stream.behaviorHints?.videoSize ||
      0
  );
  const is4kRemux = (/2160p|4k|uhd/.test(titleText) && /remux/.test(titleText)) || fileSizeBytes >= 35 * 1024 * 1024 * 1024;
  return is4kRemux || estimatedMbps >= 45;
}

function extractSwarmDownloadMbps(torrentStat) {
  if (!torrentStat || typeof torrentStat !== "object") {
    return null;
  }
  if (Number.isFinite(Number(torrentStat.downloadMbps)) && Number(torrentStat.downloadMbps) >= 0) {
    return Number(torrentStat.downloadMbps);
  }
  const bps = Number(torrentStat.downloadSpeed ?? torrentStat.downloadRate ?? torrentStat.downloadBps);
  if (Number.isFinite(bps) && bps >= 0) {
    return Math.round(((bps * 8) / 1000000) * 10) / 10;
  }
  return null;
}

export function evaluatePlaybackRisks({
  stream = {},
  audioTracks = [],
  selectedAudioTrack = null,
  torrentStat = null,
  lanSpeedMbps = null,
  audioConversionAvailable = false
} = {}) {
  const warnings = [];
  const tracks = Array.isArray(audioTracks) ? audioTracks : [];
  const activeTrack = selectedAudioTrack || tracks.find((entry) => entry?.selected) || tracks[0] || null;
  const estimatedMbps = estimateStreamBitrateMbps(stream);

  // 1. Audio codec compatibility risk (distinct from network/swarm!)
  if (activeTrack) {
    const compat = isTrackCompatibleWithTizenAvPlay(activeTrack);
    if (!compat.compatible) {
      const compatibleFallback = selectBestCompatibleAudioTrack(tracks);
      if (!compatibleFallback && audioConversionAvailable) {
        warnings.push({
          category: "CODEC_AUDIO_CONVERSION_AVAILABLE",
          severity: "info",
          title: `Audio conversion available (${compat.codec} → AC-3)`,
          detail: `${compat.reason} Tizen on-device audio transcoding can convert audio while leaving video untouched.`
        });
      } else {
        warnings.push({
          category: "CODEC_AUDIO_UNSUPPORTED",
          severity: compatibleFallback ? "warning" : "critical",
          title: `Unsupported audio codec (${compat.codec})`,
          detail: compatibleFallback
            ? `${compat.reason} A compatible fallback track is available.`
            : `${compat.reason} No compatible audio track was detected in this stream.`
        });
      }
    }
  } else if (tracks.length > 0 && tracks.every((entry) => !isTrackCompatibleWithTizenAvPlay(entry).compatible)) {
    if (audioConversionAvailable) {
      warnings.push({
        category: "CODEC_AUDIO_CONVERSION_AVAILABLE",
        severity: "info",
        title: "Audio conversion available for TrueHD/DTS",
        detail: "All detected tracks use TrueHD/DTS; Tizen audio-only conversion to AC-3 can keep video untouched."
      });
    } else {
      warnings.push({
        category: "CODEC_AUDIO_UNSUPPORTED",
        severity: "critical",
        title: "No Tizen-compatible audio track",
        detail: "All detected audio tracks use TrueHD/DTS codecs that are commonly silent on Samsung Tizen AVPlay."
      });
    }
  }

  // 2. Torrent swarm speed risk
  const swarmMbps = extractSwarmDownloadMbps(torrentStat);
  if (swarmMbps !== null && swarmMbps < estimatedMbps * 1.15) {
    const severity = swarmMbps < estimatedMbps * 0.65 ? "critical" : "warning";
    warnings.push({
      category: "TORRENT_SWARM_SLOW",
      severity,
      title: "Torrent swarm is slower than stream bitrate",
      detail: `Swarm download is ${swarmMbps.toFixed(1)} Mbps while this stream needs about ${estimatedMbps.toFixed(1)} Mbps.`
    });
  }

  // 3. Phone <-> TV LAN throughput risk
  if (lanSpeedMbps !== null && Number.isFinite(Number(lanSpeedMbps)) && Number(lanSpeedMbps) > 0) {
    const measuredLanMbps = Number(lanSpeedMbps);
    if (measuredLanMbps < estimatedMbps * 1.2) {
      const severity = measuredLanMbps < estimatedMbps ? "critical" : "warning";
      warnings.push({
        category: "LAN_BOTTLENECK",
        severity,
        title: "LAN speed bottleneck between phone and TV",
        detail: `Measured Phone ↔ TV throughput is ${measuredLanMbps.toFixed(1)} Mbps, below the recommended margin for ~${estimatedMbps.toFixed(1)} Mbps playback.`
      });
    }
  }

  // 4. High-bitrate 4K REMUX advisory
  if (isHighBitrateRemuxStream(stream, estimatedMbps)) {
    warnings.push({
      category: "HIGH_BITRATE_REMUX",
      severity: "info",
      title: "High-bitrate 4K REMUX stream",
      detail: `Estimated bitrate is ~${estimatedMbps.toFixed(1)} Mbps. Ensure a strong 5 GHz Wi-Fi or wired LAN link and healthy torrent peers.`
    });
  }

  return warnings;
}
