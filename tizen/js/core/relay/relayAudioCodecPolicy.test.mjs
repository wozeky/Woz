import assert from "node:assert/strict";
import test from "node:test";
import {
  evaluatePlaybackRisks,
  isTrackCompatibleWithTizenAvPlay,
  selectBestCompatibleAudioTrack
} from "./relayAudioCodecPolicy.js";

test("isTrackCompatibleWithTizenAvPlay classifies native-safe and unsupported codecs accurately", () => {
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "ac3" }).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "ac3" }).risk, "safe");
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "eac3" }).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "e-ac-3-joc" }).codec, "E-AC-3-JOC");
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "aac" }).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "opus" }).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "flac" }).compatible, true);

  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "truehd atmos" }).compatible, false);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "truehd" }).risk, "unsupported");
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "dts-hd" }).compatible, false);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "dts" }).risk, "unsupported");
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "dts express" }).compatible, false);
  assert.equal(isTrackCompatibleWithTizenAvPlay({ codec: "mlp" }).compatible, false);

  assert.equal(isTrackCompatibleWithTizenAvPlay({}).risk, "unknown");
});

test("selectBestCompatibleAudioTrack replaces TrueHD/DTS with preferred-language compatible track", () => {
  const tracks = [
    { id: "t0", language: "en", codec: "TrueHD Atmos" },
    { id: "t1", language: "en", codec: "DTS-HD" },
    { id: "t2", language: "tr", codec: "E-AC-3" },
    { id: "t3", language: "en", codec: "AC-3" },
    { id: "t4", language: "en", codec: "AAC" }
  ];
  const enPick = selectBestCompatibleAudioTrack(tracks, "eng");
  assert.equal(enPick.id, "t3");

  const trPick = selectBestCompatibleAudioTrack(tracks, "tr-TR");
  assert.equal(trPick.id, "t2");

  const bestQualityPick = selectBestCompatibleAudioTrack(tracks, "");
  assert.equal(bestQualityPick.id, "t2");
});

test("selectBestCompatibleAudioTrack returns null when no compatible track exists", () => {
  const tracks = [
    { id: "t0", language: "en", codec: "TrueHD Atmos" },
    { id: "t1", language: "en", codec: "DTS-HD" }
  ];
  assert.equal(selectBestCompatibleAudioTrack(tracks, "en"), null);
});

test("evaluatePlaybackRisks cleanly separates Codec, Torrent Swarm, LAN, and 4K REMUX risks", () => {
  const risks = evaluatePlaybackRisks({
    stream: {
      name: "Movie 2160p UHD BluRay REMUX HEVC",
      fileSizeBytes: 55 * 1024 * 1024 * 1024,
      durationSeconds: 7200
    },
    audioTracks: [
      { id: "a0", language: "en", codec: "TrueHD Atmos", selected: true },
      { id: "a1", language: "en", codec: "AC-3", selected: false }
    ],
    torrentStat: { downloadMbps: 22.5 },
    lanSpeedMbps: 48
  });

  const categories = risks.map((entry) => entry.category).sort();
  assert.deepEqual(categories, [
    "CODEC_AUDIO_UNSUPPORTED",
    "HIGH_BITRATE_REMUX",
    "LAN_BOTTLENECK",
    "TORRENT_SWARM_SLOW"
  ]);

  const codecRisk = risks.find((r) => r.category === "CODEC_AUDIO_UNSUPPORTED");
  assert.equal(codecRisk.severity, "warning"); // AC-3 fallback exists

  const lanRisk = risks.find((r) => r.category === "LAN_BOTTLENECK");
  assert.equal(lanRisk.severity, "critical");
});

test("evaluatePlaybackRisks emits no warnings for healthy low-bitrate compatible stream", () => {
  const risks = evaluatePlaybackRisks({
    stream: { name: "Show 1080p WEB-DL", fileSizeBytes: 2 * 1024 * 1024 * 1024, durationSeconds: 3600 },
    audioTracks: [{ id: "a0", language: "en", codec: "E-AC-3", selected: true }],
    torrentStat: { downloadMbps: 40 },
    lanSpeedMbps: 180
  });
  assert.deepEqual(risks, []);
});

test("isTrackCompatibleWithTizenAvPlay and selectBestCompatibleAudioTrack handle entry.track, secondary, and entry.metadata", () => {
  const options = [
    {
      label: "English",
      languageKey: "en",
      secondary: "TrueHD Atmos 7.1",
      entry: {
        label: "English",
        track: { language: "eng", label: "English" }
      }
    },
    {
      label: "English",
      languageKey: "en",
      entry: {
        label: "English",
        metadata: "DTS-HD MA 5.1",
        track: { language: "eng", label: "English" }
      }
    },
    {
      label: "English",
      languageKey: "en",
      entry: {
        label: "English",
        secondary: "E-AC-3 5.1",
        track: { language: "eng", label: "English" }
      }
    },
    {
      label: "English",
      languageKey: "en",
      entry: {
        label: "English · AC-3 5.1",
        track: { language: "eng", label: "English" }
      }
    }
  ];

  assert.equal(isTrackCompatibleWithTizenAvPlay(options[0]).compatible, false);
  assert.equal(isTrackCompatibleWithTizenAvPlay(options[1]).compatible, false);
  assert.equal(isTrackCompatibleWithTizenAvPlay(options[2]).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay(options[2]).codec, "E-AC-3");
  assert.equal(isTrackCompatibleWithTizenAvPlay(options[3]).compatible, true);
  assert.equal(isTrackCompatibleWithTizenAvPlay(options[3]).codec, "AC-3");

  const picked = selectBestCompatibleAudioTrack(options, "en");
  assert.equal(picked, options[2]);
});

test("selectBestCompatibleAudioTrack deprioritizes commentary tracks and evaluatePlaybackRisks surfaces audio conversion", () => {
  const tracks = [
    { id: "c0", language: "en", codec: "E-AC-3", name: "Director Commentary" },
    { id: "m1", language: "en", codec: "AC-3", name: "Main 5.1" }
  ];
  assert.equal(selectBestCompatibleAudioTrack(tracks, "en")?.id, "m1");

  const risks = evaluatePlaybackRisks({
    stream: {
      name: "Movie 2160p",
      fileSizeBytes: 20 * 1024 * 1024 * 1024,
      estimatedBitrateMbps: 25
    },
    audioTracks: [{ id: "a0", language: "en", codec: "DTS-HD", selected: true }],
    audioConversionAvailable: true,
    torrentStat: { downloadMbps: 40 },
    lanSpeedMbps: 120
  });
  assert.equal(risks.some((r) => r.category === "CODEC_AUDIO_CONVERSION_AVAILABLE"), true);
  assert.equal(risks.some((r) => r.category === "CODEC_AUDIO_UNSUPPORTED"), false);
});
