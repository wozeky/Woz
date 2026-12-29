import assert from "node:assert/strict";
import test from "node:test";

const storage = new Map();
globalThis.localStorage = {
  getItem: (key) => storage.get(key) ?? null,
  setItem: (key, value) => storage.set(key, String(value)),
  removeItem: (key) => storage.delete(key)
};

const avPlayerObject = { style: {} };
globalThis.window = {
  innerWidth: 1920,
  innerHeight: 1080,
  webapis: {}
};
globalThis.document = {
  visibilityState: "visible",
  documentElement: { clientWidth: 1920, clientHeight: 1080 },
  getElementById: (id) => (id === "avPlayerObject" ? avPlayerObject : null)
};

const { Platform } = await import("../../../platform/index.js");
const { PlayerController } = await import("../../../core/player/playerController.js");
const internals = await import("./playerScreenContext.js");
const { createPlayerVideoEventHandlers } = await import("./playerVideoEventHandlers.js");

test("Nuvio Relay defers pre-first-frame transient AVPlay errors while native session is preparing (protects HDR startup)", async () => {
  const origIsTizen = Platform.isTizen;
  const origEngine = PlayerController.playbackEngine;
  const origActive = PlayerController.avplayActive;
  const origStarted = PlayerController.avplayPlaybackStarted;
  const origTryFailover = internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect;

  Platform.isTizen = () => true;
  PlayerController.playbackEngine = "tizen-avplay";
  PlayerController.avplayActive = true;
  PlayerController.avplayPlaybackStarted = false;

  let failoverCalled = false;
  internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = async () => {
    failoverCalled = true;
    return { status: "unavailable" };
  };

  let stallGuardScheduled = false;
  let playStreamCalled = false;
  const screen = {
    playerRouteActive: true,
    playerMountToken: 1,
    isActiveMountToken: (t) => t === 1,
    hasPresentedPlaybackFrame: false,
    activePlaybackUrl: "http://192.168.1.50:8765/stream/tok1/0123456789abcdef0123456789abcdef01234567/1/Movie.2160p.HDR10.mkv",
    currentEngineFsStream: { baseUrlKind: "nuvio-relay", infoHash: "0123456789abcdef0123456789abcdef01234567" },
    getStreamCandidateByUrl: () => ({
      id: "relay-1",
      url: "http://192.168.1.50:8765/stream/tok1/0123456789abcdef0123456789abcdef01234567/1/Movie.2160p.HDR10.mkv",
      tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: "phone-1" }
    }),
    getCurrentStreamCandidate: () => null,
    getPlaybackEventErrorDetail: (detail) => String(detail?.avplayError || ""),
    isStartupErrorVisible: () => false,
    getPlaybackCurrentSeconds: () => 0,
    updateLoadingVisibility: () => {},
    schedulePlaybackStallGuard: () => {
      stallGuardScheduled = true;
    },
    playStreamByUrl: () => {
      playStreamCalled = true;
    }
  };

  try {
    const { onError } = createPlayerVideoEventHandlers.call(screen, { error: null }, () => true);
    await onError({ detail: { playbackEngine: "tizen-avplay", mediaErrorCode: 2, avplayError: "PLAYER_ERROR_GENERIC" } });
    assert.equal(failoverCalled, false, "must not hijack pre-play AVPlay error into failover teardown");
    assert.equal(playStreamCalled, false, "must not tear down and reopen AVPlay while preparing");
    assert.equal(stallGuardScheduled, true, "must keep startup stall guard armed");
  } finally {
    Platform.isTizen = origIsTizen;
    PlayerController.playbackEngine = origEngine;
    PlayerController.avplayActive = origActive;
    PlayerController.avplayPlaybackStarted = origStarted;
    internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = origTryFailover;
  }
});

test("Nuvio Relay probes real phone health on mid-playback error and reconnects cleanly preserving playback state", async () => {
  const origIsTizen = Platform.isTizen;
  const origEngine = PlayerController.playbackEngine;
  const origActive = PlayerController.avplayActive;
  const origStarted = PlayerController.avplayPlaybackStarted;
  const origCheckHealth = internals.RelayPlaybackCoordinator.checkActivePhoneHealth;
  const origReconnect = internals.RelayPlaybackCoordinator.reconnectSamePhone;
  const origTryFailover = internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect;

  Platform.isTizen = () => true;
  PlayerController.playbackEngine = "tizen-avplay";
  PlayerController.avplayActive = true;
  PlayerController.avplayPlaybackStarted = true;
  internals.RelaySelfHealer.reset();

  let healthChecked = false;
  let reconnectCalled = false;
  let failoverCalled = false;
  const refreshedUrl = "http://192.168.1.50:8765/stream/tok2/0123456789abcdef0123456789abcdef01234567/1/Movie.2160p.HDR10.mkv";
  internals.RelayPlaybackCoordinator.checkActivePhoneHealth = async () => {
    healthChecked = true;
    return true;
  };
  internals.RelayPlaybackCoordinator.reconnectSamePhone = async (candidate, sec) => {
    reconnectCalled = true;
    return {
      status: "reconnected",
      stream: { ...candidate, url: refreshedUrl },
      resumeSeconds: sec
    };
  };
  internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = async () => {
    failoverCalled = true;
    return { status: "unavailable" };
  };

  let playCall = null;
  const streamCand = {
    id: "relay-hdr",
    url: "http://192.168.1.50:8765/stream/tok1/0123456789abcdef0123456789abcdef01234567/1/Movie.2160p.HDR10.mkv",
    tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: "phone-1" }
  };
  const screen = {
    playerRouteActive: true,
    playerMountToken: 7,
    isActiveMountToken: (t) => t === 7,
    hasPresentedPlaybackFrame: true,
    paused: false,
    streamCandidates: [streamCand],
    activePlaybackUrl: streamCand.url,
    currentEngineFsStream: { baseUrlKind: "nuvio-relay", infoHash: "0123456789abcdef0123456789abcdef01234567" },
    getStreamCandidateByUrl: () => streamCand,
    getCurrentStreamCandidate: () => streamCand,
    getPlaybackEventErrorDetail: (detail) => String(detail?.avplayError || ""),
    isStartupErrorVisible: () => false,
    getPlaybackCurrentSeconds: () => 412.5,
    clearPlaybackStallGuard: () => {},
    updateLoadingVisibility: () => {},
    playStreamByUrl: (url, opts) => {
      playCall = { url, opts };
    }
  };

  try {
    const { onError } = createPlayerVideoEventHandlers.call(screen, { error: null }, () => true);
    await onError({ detail: { playbackEngine: "tizen-avplay", mediaErrorCode: 2, avplayError: "PLAYER_ERROR_CONNECTION_FAILED" } });

    assert.equal(healthChecked, true, "must check actual primary phone health");
    assert.equal(reconnectCalled, true, "must reconnect on healthy primary phone");
    assert.equal(failoverCalled, false, "must not fail over when primary reconnects cleanly");
    assert.equal(playCall?.url, refreshedUrl);
    assert.equal(playCall?.opts?.preservePlaybackState, true);
    assert.equal(playCall?.opts?.preservePlaybackRecoveryState, true);
    assert.equal(playCall?.opts?.recoveryPositionSeconds, 412.5);

    // A user can choose another film without remounting the player.
    for (const superseded of [true, false]) {
      internals.RelaySelfHealer.reset();
      screen.activePlaybackUrl = refreshedUrl;
      screen.lastPlaybackErrorAt = 0;
      playCall = null;
      reconnectCalled = false;
      internals.RelayPlaybackCoordinator.reconnectSamePhone = async () => {
        reconnectCalled = true;
        if (superseded) return { status: "unavailable", reason: "superseded" };
        screen.activePlaybackUrl = "https://example.invalid/new-film";
        return { status: "reconnected", stream: { ...streamCand, url: refreshedUrl }, resumeSeconds: 412.5 };
      };
      await onError({ detail: { mediaErrorCode: 2, avplayError: "PLAYER_ERROR_CONNECTION_FAILED" } });
      assert.equal(reconnectCalled, true);
      assert.equal(playCall, null, "stale reconnect must not replay the old source");
      assert.equal(failoverCalled, false, "stale reconnect must not start another failover");
      assert.equal(screen.relayFailoverInFlight, false);
    }
  } finally {
    Platform.isTizen = origIsTizen;
    PlayerController.playbackEngine = origEngine;
    PlayerController.avplayActive = origActive;
    PlayerController.avplayPlaybackStarted = origStarted;
    internals.RelayPlaybackCoordinator.checkActivePhoneHealth = origCheckHealth;
    internals.RelayPlaybackCoordinator.reconnectSamePhone = origReconnect;
    internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = origTryFailover;
    internals.RelaySelfHealer.reset();
  }
});

test("AVPlay switches to first embedded TEXT track before seekTo and restores user subtitle track on settle (#2588)", () => {
  const origIsTizen = Platform.isTizen;
  const origGetName = Platform.getName;
  const origWebapis = globalThis.webapis;
  const origWindowWebapis = globalThis.window.webapis;
  const origVideo = PlayerController.video;

  const calls = [];
  let seekSuccessCb = null;
  const fakeAvPlay = {
    state: "PLAYING",
    open: () => {},
    getState: () => "PLAYING",
    getCurrentTime: () => 12000,
    getDuration: () => 3600000,
    getTotalTrackInfo: () => [
      { type: "TEXT", index: 2, extra_info: JSON.stringify({ track_lang: "eng" }) },
      { type: "TEXT", index: 5, extra_info: JSON.stringify({ track_lang: "tur" }) }
    ],
    getCurrentStreamInfo: () => [{ type: "TEXT", index: 2 }],
    setSilentSubtitle: (flag) => calls.push(["setSilentSubtitle", flag]),
    setSelectTrack: (type, idx) => calls.push(["setSelectTrack", type, idx]),
    setDisplayRect: () => {},
    setDisplayMethod: () => {},
    seekTo: (ms, onSuccess) => {
      calls.push(["seekTo", ms]);
      seekSuccessCb = onSuccess;
    }
  };

  Platform.isTizen = () => true;
  Platform.getName = () => "tizen";
  globalThis.webapis = { avplay: fakeAvPlay };
  globalThis.window.webapis = { avplay: fakeAvPlay };
  PlayerController.video = { dispatchEvent: () => true };
  PlayerController.playbackEngine = "tizen-avplay";
  PlayerController.avplayActive = true;
  PlayerController.avplayReady = true;
  PlayerController.avplaySeekInFlight = false;
  PlayerController.currentPlaybackMediaSourceType = "video/x-matroska";
  PlayerController.avplaySubtitleTracks = [
    { avplayTrackIndex: 2, language: "eng" },
    { avplayTrackIndex: 5, language: "tur" }
  ];
  PlayerController.selectedAvPlaySubtitleTrackIndex = 5;
  PlayerController.avplayNativeTextTrackIndex = 5;
  PlayerController.avplaySubtitlesSilent = false;
  PlayerController.pendingAvPlaySubtitleTrackIndex = -1;

  try {
    assert.equal(PlayerController.seekAvPlayTo(45000), true);
    const selectIdx = calls.findIndex((c) => c[0] === "setSelectTrack" && c[1] === "TEXT" && c[2] === 2);
    const seekIdx = calls.findIndex((c) => c[0] === "seekTo" && c[1] === 45000);
    assert.ok(selectIdx >= 0 && seekIdx > selectIdx, "must switch to first TEXT track (2) before calling seekTo()");
    assert.equal(PlayerController.pendingAvPlaySubtitleTrackIndex, 5, "must queue user's Turkish subtitle track (5) for restore");

    calls.length = 0;
    seekSuccessCb();
    assert.ok(
      calls.some((c) => c[0] === "setSelectTrack" && c[1] === "TEXT" && c[2] === 5),
      "must restore user's Turkish subtitle track (5) once seek settles"
    );
  } finally {
    PlayerController.avplayActive = false;
    PlayerController.playbackEngine = "none";
    PlayerController.avplaySeekInFlight = false;
    PlayerController.avplayNativeTextTrackIndex = -1;
    PlayerController.pendingAvPlaySubtitleTrackIndex = -1;
    Platform.isTizen = origIsTizen;
    Platform.getName = origGetName;
    globalThis.webapis = origWebapis;
    globalThis.window.webapis = origWindowWebapis;
    PlayerController.video = origVideo;
  }
});

test("Nuvio Relay onError honors skipPrimaryHealthCheck, rolls back failed failover, records stall, and resumes at seekTargetMs", async () => {
  const origIsTizen = Platform.isTizen;
  const origEngine = PlayerController.playbackEngine;
  const origActive = PlayerController.avplayActive;
  const origStarted = PlayerController.avplayPlaybackStarted;
  const origCheckHealth = internals.RelayPlaybackCoordinator.checkActivePhoneHealth;
  const origTryFailover = internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect;
  const origRecordStall = internals.RelayPlaybackCoordinator.recordPlaybackStall;
  const origGetStatus = internals.RelayPlaybackCoordinator.getLastPhoneStatus;

  Platform.isTizen = () => true;
  PlayerController.playbackEngine = "tizen-avplay";
  PlayerController.avplayActive = true;
  PlayerController.avplayPlaybackStarted = true;
  internals.RelaySelfHealer.reset();

  let capturedOpts = null;
  let capturedResumeSec = -1;
  let stallRecorded = false;
  internals.RelayPlaybackCoordinator.checkActivePhoneHealth = async () => true;
  internals.RelayPlaybackCoordinator.getLastPhoneStatus = () => ({ thermalStatus: "CRITICAL", engineReady: true });
  internals.RelayPlaybackCoordinator.recordPlaybackStall = () => { stallRecorded = true; return true; };
  internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = async (_cand, sec, opts) => {
    capturedResumeSec = sec;
    capturedOpts = opts;
    return { status: "unavailable" };
  };

  const streamCand = {
    id: "relay-seek-timeout",
    url: "http://192.168.1.50:8765/stream/tok1/0123456789abcdef0123456789abcdef01234567/1/Movie.2160p.HDR10.mkv",
    tizenP2p: { baseUrlKind: "nuvio-relay", relayDeviceId: "phone-1" }
  };
  const screen = {
    playerRouteActive: true,
    playerMountToken: 9,
    isActiveMountToken: (t) => t === 9,
    hasPresentedPlaybackFrame: true,
    paused: false,
    streamCandidates: [streamCand],
    activePlaybackUrl: streamCand.url,
    currentEngineFsStream: { baseUrlKind: "nuvio-relay", infoHash: "0123456789abcdef0123456789abcdef01234567" },
    getStreamCandidateByUrl: () => streamCand,
    getCurrentStreamCandidate: () => streamCand,
    getPlaybackEventErrorDetail: (detail) => String(detail?.avplayError || ""),
    isStartupErrorVisible: () => false,
    getPlaybackCurrentSeconds: () => 0,
    clearPlaybackStallGuard: () => {},
    updateLoadingVisibility: () => {},
    playStreamByUrl: () => {},
    markPlaybackSourceFailed: () => {},
    releaseStartupAudioGate: () => {},
    dismissPauseOverlay: () => {},
    setControlsVisible: () => {},
    mediaErrorMessage: () => "Network error",
    formatPlaybackErrorForSources: (m) => m,
    renderSourcesPanel: () => {}
  };

  try {
    const { onError } = createPlayerVideoEventHandlers.call(screen, { error: null }, () => true);
    await onError({
      detail: {
        playbackEngine: "tizen-avplay",
        mediaErrorCode: 2,
        avplayError: "PLAYER_ERROR_SEEK_FAILED (timeout)",
        seekTimeout: true,
        seekTargetMs: 185000
      }
    });

    assert.equal(stallRecorded, true, "Mid-playback error must record a stall");
    assert.equal(capturedResumeSec, 185, "Seek timeout with live time 0 must resume at seekTargetMs / 1000");
    assert.equal(capturedOpts?.skipHealthCheck, true, "Critical thermal must pass skipHealthCheck: true");
    assert.equal(internals.RelaySelfHealer.getLastDiagnosis().failoverCooldownActive, false, "Failed failover must roll back cooldown");
  } finally {
    Platform.isTizen = origIsTizen;
    PlayerController.playbackEngine = origEngine;
    PlayerController.avplayActive = origActive;
    PlayerController.avplayPlaybackStarted = origStarted;
    internals.RelayPlaybackCoordinator.checkActivePhoneHealth = origCheckHealth;
    internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect = origTryFailover;
    internals.RelayPlaybackCoordinator.recordPlaybackStall = origRecordStall;
    internals.RelayPlaybackCoordinator.getLastPhoneStatus = origGetStatus;
    internals.RelaySelfHealer.reset();
  }
});
