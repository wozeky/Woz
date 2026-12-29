import * as internals from "./playerScreenContext.js";

export function createPlayerVideoEventHandlers(video, isTizenAvPlayPlayback) {
  const { PlayerController, isExpiredStreamUrl, isTerminalHlsHttpStatus, logEngineFsDebug, claimEngineFsPlayback } = internals;
  const onWebOsAudioTrackSelectionChanged = (event) => {
    const detail = event?.detail || {};
    const status = String(detail?.status || "");
    const existingPending = this.pendingWebOsAudioSelection;
    const samePendingSelection =
      existingPending &&
      existingPending.selectionKind === detail.selectionKind &&
      Number(existingPending.selectedTrackIndex) === Number(detail.selectedTrackIndex);

    if (status === "pending") {
      this.pendingWebOsAudioSelection = {
        ...detail,
        entryId: samePendingSelection ? existingPending.entryId : "",
        automaticFallback: samePendingSelection ? Boolean(existingPending.automaticFallback) : false,
        rememberSelection: samePendingSelection ? Boolean(existingPending.rememberSelection) : false,
        trackPreference: samePendingSelection ? existingPending.trackPreference : null
      };
      this.invalidateTrackDialogCaches();
      this.renderAudioDialog();
      return;
    }

    if (status === "confirmed") {
      const shouldReapplyStartupSubtitlePreference = !this.startupAudioPreferenceApplied;
      if (detail.selectionKind === "embedded") {
        this.selectedEmbeddedAudioTrackIndex = Number(detail.selectedTrackIndex);
        this.selectedAudioTrackIndex = Number(detail.selectedTrackIndex);
      } else {
        this.selectedEmbeddedAudioTrackIndex = -1;
        this.selectedAudioTrackIndex = Number(detail.targetTrackIndex);
      }
      this.pendingWebOsAudioSelection = null;
      this.failedAutomaticAudioFallbackEntryId = "";
      if (samePendingSelection && existingPending.rememberSelection) {
        this.rememberAudioTrackSelection(existingPending.trackPreference);
      }
      if (shouldReapplyStartupSubtitlePreference) {
        this.startupSubtitlePreferenceApplied = false;
      }
      if (this.startupAudioGateActive && existingPending?.automaticFallback) {
        this.clearStartupAudioPreferenceRetry();
        this.startupAudioPreferenceApplied = true;
      }
      this.refreshTrackDialogs();
      if (this.startupAudioGateActive && this.startupAudioPreferenceApplied) {
        this.scheduleLoadingCompletionCheck(0, { force: true });
      }
      return;
    }

    if (status === "failed") {
      if (samePendingSelection) {
        if (existingPending.automaticFallback) {
          this.failedAutomaticAudioFallbackEntryId = existingPending.entryId || "";
        }
        if (this.startupAudioGateActive) {
          // A failed preferred selection also settles startup on the native default.
          this.clearStartupAudioPreferenceRetry();
          this.startupAudioPreferenceApplied = true;
        }
      }
      this.pendingWebOsAudioSelection = null;
      console.warn("webOS audio track selection failed", detail?.error || detail);
      this.invalidateTrackDialogCaches();
      this.renderControlButtons();
      this.renderAudioDialog();
      if (this.startupAudioGateActive && this.startupAudioPreferenceApplied) {
        this.scheduleLoadingCompletionCheck(0, { force: true });
      }
    }
  };

  const onAvPlaySubtitleChange = (event) => {
    this.renderAvPlaySubtitleChange(event?.detail || {});
  };

  const onError = async (event) => {
    if (this.isStartupErrorVisible()) {
      return;
    }
    const mountToken = this.playerMountToken;
    const errorPlaybackUrl = this.activePlaybackUrl;
    internals.RelaySelfHealer?.rejectPlayback?.(errorPlaybackUrl);
    this.seekLoading = false;
    this.bufferingActive = false;
    this.seekLoadingBaselineSeconds = null;
    this.seekLoadingTargetSeconds = null;
    const now = Date.now();
    if (now - Number(this.lastPlaybackErrorAt || 0) < 120) {
      return;
    }
    this.lastPlaybackErrorAt = now;

    const detailErrorCode = Number(event?.detail?.mediaErrorCode || 0);
    const controllerErrorCode =
      typeof PlayerController.getLastPlaybackErrorCode === "function" ? Number(PlayerController.getLastPlaybackErrorCode() || 0) : 0;
    const mediaErrorCode = detailErrorCode || Number(video?.error?.code || 0) || controllerErrorCode;
    const eventDetail = event?.detail && typeof event.detail === "object" ? event.detail : {};
    const playbackErrorDetail = this.getPlaybackEventErrorDetail(eventDetail);
    const hlsDiagnostic =
      typeof PlayerController.getLastHlsErrorDiagnostic === "function" ? PlayerController.getLastHlsErrorDiagnostic() : null;
    // A native video error carries no HTTP code, so fall back to the last
    // fatal hls.js response for the same playback.
    const cachedHlsResponseCode = hlsDiagnostic?.fatal ? Number(hlsDiagnostic.responseCode || 0) : 0;
    const hlsResponseCode = Number(eventDetail.hlsResponseCode || cachedHlsResponseCode || 0);
    const terminalHlsHttpFailure = isTerminalHlsHttpStatus(eventDetail.hlsResponseCode);
    const avplayError = String(eventDetail?.avplayError || "").toLowerCase();
    const normalizedPlaybackErrorDetail = String(playbackErrorDetail || "").toLowerCase();
    const currentSourceCandidate = this.getStreamCandidateByUrl(this.activePlaybackUrl) || this.getCurrentStreamCandidate();
    const serverPlayback = currentSourceCandidate?.serverPlayback || currentSourceCandidate?.raw?.serverPlayback;
    if (serverPlayback?.fallbackRequested && this.tryServerPlaybackFallback?.(currentSourceCandidate)) return;
    const expiredPlaybackUrl = isExpiredStreamUrl(this.activePlaybackUrl);
    const currentEngineFsState = this.currentEngineFsStream || null;
    const publicEngineFsUrl = String(currentEngineFsState?.publicPlaybackUrl || "").trim();
    const isLocalEngineFsNetworkFailure =
      currentEngineFsState?.baseUrlKind === "local-service" &&
      publicEngineFsUrl &&
      publicEngineFsUrl !== this.activePlaybackUrl &&
      (mediaErrorCode === 2 ||
        avplayError.includes("connection refused") ||
        normalizedPlaybackErrorDetail.includes("network") ||
        normalizedPlaybackErrorDetail.includes("failed"));
    if (expiredPlaybackUrl) {
      this.showExpiredStreamError(this.activePlaybackUrl, {
        sourceCandidate: currentSourceCandidate,
        reason: "stream-url-expired-during-playback"
      });
      return;
    }
    const isNuvioRelayStream =
      currentSourceCandidate?.tizenP2p?.baseUrlKind === "nuvio-relay" ||
      currentSourceCandidate?.raw?.tizenP2p?.baseUrlKind === "nuvio-relay";
    const isRelayDisconnectError =
      mediaErrorCode === 2 ||
      avplayError.includes("connection") ||
      avplayError.includes("disconnected") ||
      avplayError.includes("generic") ||
      avplayError.includes("http") ||
      avplayError.includes("timeout") ||
      avplayError.includes("invalid_uri") ||
      normalizedPlaybackErrorDetail.includes("network") ||
      normalizedPlaybackErrorDetail.includes("failed") ||
      normalizedPlaybackErrorDetail.includes("generic") ||
      normalizedPlaybackErrorDetail.includes("http") ||
      normalizedPlaybackErrorDetail.includes("timeout") ||
      normalizedPlaybackErrorDetail.includes("invalid_uri");
    // Before playback starts, Samsung AVPlay can emit a transient error while
    // the same native session is still preparing (and switching the panel into
    // HDR). Never let relay failover tear down an active pre-play AVPlay session.
    const isActiveRelayAvPlayStartupDeferral =
      isNuvioRelayStream &&
      !this.hasPresentedPlaybackFrame &&
      isTizenAvPlayPlayback() &&
      Boolean(PlayerController.avplayActive) &&
      !PlayerController.avplayPlaybackStarted &&
      (mediaErrorCode === 2 || mediaErrorCode === 3 || mediaErrorCode === 4);
    if (isActiveRelayAvPlayStartupDeferral) {
      this.loadingVisible = true;
      this.updateLoadingVisibility();
      if (!this.playbackStallTimer) {
        this.schedulePlaybackStallGuard();
      }
      console.warn("Tizen AVPlay startup error deferred on Nuvio Relay while native session is active", {
        url: this.activePlaybackUrl,
        mediaErrorCode,
        avplayError
      });
      return;
    }
    if (
      isNuvioRelayStream &&
      isRelayDisconnectError &&
      !this.relayFailoverInFlight &&
      typeof internals.RelayPlaybackCoordinator?.tryFailoverOnDisconnect === "function"
    ) {
      this.relayFailoverInFlight = true;
      const stillCurrent = () => this.isActiveMountToken(mountToken) && this.activePlaybackUrl === errorPlaybackUrl;
      const liveSeconds = Number(this.getPlaybackCurrentSeconds?.() || 0);
      const seekTimeoutTargetSeconds =
        eventDetail?.seekTimeout && Number.isFinite(Number(eventDetail?.seekTargetMs)) && Number(eventDetail.seekTargetMs) > 0
          ? Number(eventDetail.seekTargetMs) / 1000
          : 0;
      const resumeSeconds =
        liveSeconds > 0
          ? liveSeconds
          : seekTimeoutTargetSeconds > 0
            ? seekTimeoutTargetSeconds
            : Number(this.pendingPlaybackRestore?.timeSeconds || 0);
      const preservePresentedFrame = Boolean(this.hasPresentedPlaybackFrame);
      if (preservePresentedFrame) {
        internals.RelayPlaybackCoordinator?.recordPlaybackStall?.(currentSourceCandidate);
      }
      const preferredAvPlayEngine =
        typeof PlayerController.getPlatformAvplayEngineName === "function"
          ? PlayerController.getPlatformAvplayEngineName()
          : undefined;
      this.clearPlaybackStallGuard?.();
      try {
        const phoneHealthy =
          typeof internals.RelayPlaybackCoordinator?.checkActivePhoneHealth === "function"
            ? await internals.RelayPlaybackCoordinator.checkActivePhoneHealth(currentSourceCandidate).catch(() => false)
            : false;
        if (!stillCurrent()) {
          return;
        }
        const decision =
          typeof internals.RelaySelfHealer?.decideRecovery === "function"
            ? internals.RelaySelfHealer.decideRecovery({
                mediaErrorCode,
                avplayError,
                errorDetail: playbackErrorDetail,
                torrentStat: internals.RelayPlaybackCoordinator.getLastTorrentStat?.() || null,
                phoneStatus: internals.RelayPlaybackCoordinator.getLastPhoneStatus?.() || null,
                phoneHealthy
              })
            : { action: phoneHealthy ? "RECONNECT_SAME_PHONE" : "FAILOVER_BACKUP_PHONE" };

        const resumeOnStream = (targetStream, targetUrl, targetSeconds) => {
          if (targetStream && currentSourceCandidate && targetStream !== currentSourceCandidate) {
            Object.assign(currentSourceCandidate, targetStream);
            this.streamCandidates = (this.streamCandidates || []).map((entry) =>
              entry.id === currentSourceCandidate.id ? { ...entry, ...targetStream } : entry
            );
          }
          if (targetSeconds > 0) {
            this.pendingPlaybackRestore = {
              timeSeconds: targetSeconds,
              paused: this.paused,
              attempts: 0,
              lastAttemptAt: 0
            };
          }
          this.lastPlaybackErrorAt = 0;
          this.loadingVisible = true;
          this.updateLoadingVisibility?.();
          void this.playStreamByUrl(targetUrl, {
            preservePanel: true,
            preservePlaybackState: preservePresentedFrame,
            preservePlaybackRecoveryState: preservePresentedFrame,
            resetSilentAudioState: false,
            preservePendingRestore: true,
            recoveryPositionSeconds: targetSeconds,
            ...(preferredAvPlayEngine && internals.Environment?.isTizen?.() ? { forceEngine: preferredAvPlayEngine } : {}),
            sourceCandidate: targetStream || currentSourceCandidate,
            mountToken
          });
        };

        if (decision.action === "FAILOVER_BACKUP_PHONE") {
          const failover = await internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect(
            currentSourceCandidate,
            resumeSeconds,
            { skipHealthCheck: Boolean(decision.skipPrimaryHealthCheck) }
          );
          const failoverSucceeded = failover?.status === "failover" && Boolean(failover.stream?.url);
          if (!stillCurrent() || failover?.reason === "superseded") {
            return;
          }
          if (!failoverSucceeded) internals.RelaySelfHealer?.recordFailoverOutcome?.({ succeeded: false });
          if (failoverSucceeded) {
            internals.RelaySelfHealer?.awaitPlayback?.(failover.stream.url, failover.resumeSeconds);
            resumeOnStream(failover.stream, failover.stream.url, failover.resumeSeconds);
            return;
          }
          // If the primary phone turned out to still be healthy (e.g. transient
          // TCP drop/reset while no backup phone switched over), perform a bounded
          // same-phone reconnect without burning an extra SelfHealer decision.
          if (failover?.reason === "primary_still_healthy") {
            const refreshed =
              typeof internals.RelayPlaybackCoordinator?.reconnectSamePhone === "function"
                ? await internals.RelayPlaybackCoordinator.reconnectSamePhone(currentSourceCandidate, resumeSeconds).catch(() => null)
                : null;
            if (!stillCurrent() || refreshed?.reason === "superseded") {
              return;
            }
            const targetStream = refreshed?.status === "reconnected" && refreshed.stream?.url ? refreshed.stream : currentSourceCandidate;
            const targetUrl = refreshed?.status === "reconnected" && refreshed.stream?.url ? refreshed.stream.url : errorPlaybackUrl;
            if (targetUrl) {
              resumeOnStream(targetStream, targetUrl, resumeSeconds);
              return;
            }
          }
        } else if (decision.action === "RECONNECT_SAME_PHONE") {
          // Refresh stream token / prepare on the healthy primary phone when possible,
          // falling back to the current playback URL if already valid.
          const refreshed =
            typeof internals.RelayPlaybackCoordinator?.reconnectSamePhone === "function"
              ? await internals.RelayPlaybackCoordinator.reconnectSamePhone(currentSourceCandidate, resumeSeconds).catch(() => null)
              : null;
          if (!stillCurrent() || refreshed?.reason === "superseded") {
            return;
          }
          if (refreshed?.status === "reconnected" && refreshed.stream?.url) {
            resumeOnStream(refreshed.stream, refreshed.stream.url, refreshed.resumeSeconds);
            return;
          }
          // Route fallback failover through SelfHealer so cooldown and decision policies stay unified.
          const failoverDecision =
            typeof internals.RelaySelfHealer?.decideRecovery === "function"
              ? internals.RelaySelfHealer.decideRecovery({
                  mediaErrorCode,
                  avplayError,
                  errorDetail: playbackErrorDetail,
                  torrentStat: internals.RelayPlaybackCoordinator.getLastTorrentStat?.() || null,
                  phoneStatus: internals.RelayPlaybackCoordinator.getLastPhoneStatus?.() || null,
                  phoneHealthy: false,
                  allowLastResortReconnect: false
                })
              : { action: "FAILOVER_BACKUP_PHONE", skipPrimaryHealthCheck: true };
          if (failoverDecision.action === "FAILOVER_BACKUP_PHONE") {
            const failover = await internals.RelayPlaybackCoordinator.tryFailoverOnDisconnect(
              currentSourceCandidate,
              resumeSeconds,
              { skipHealthCheck: Boolean(failoverDecision.skipPrimaryHealthCheck) }
            );
            const failoverSucceeded = failover?.status === "failover" && Boolean(failover.stream?.url);
            if (!stillCurrent() || failover?.reason === "superseded") {
              return;
            }
            if (!failoverSucceeded) internals.RelaySelfHealer?.recordFailoverOutcome?.({ succeeded: false });
            if (failoverSucceeded) {
              internals.RelaySelfHealer?.awaitPlayback?.(failover.stream.url, failover.resumeSeconds);
              resumeOnStream(failover.stream, failover.stream.url, failover.resumeSeconds);
              return;
            }
          }
          if (errorPlaybackUrl && phoneHealthy) {
            resumeOnStream(currentSourceCandidate, errorPlaybackUrl, resumeSeconds);
            return;
          }
        }
      } catch (_) {
        if (!stillCurrent()) return;
        internals.RelaySelfHealer?.recordFailoverOutcome?.({ succeeded: false });
      } finally {
        this.relayFailoverInFlight = false;
      }
    }
    if (!this.hasPresentedPlaybackFrame && isLocalEngineFsNetworkFailure) {
      const sourceCandidate = this.getStreamCandidateByUrl(this.activePlaybackUrl) || this.getCurrentStreamCandidate();
      const engineFs = {
        ...(sourceCandidate?.engineFs || currentEngineFsState),
        playbackUrl: publicEngineFsUrl,
        publicPlaybackUrl: publicEngineFsUrl,
        baseUrlKind: "public-fallback"
      };
      if (sourceCandidate) {
        Object.assign(sourceCandidate, {
          url: publicEngineFsUrl,
          externalUrl: null,
          engineFs,
          raw: {
            ...(sourceCandidate.raw || {}),
            engineFs
          }
        });
        this.streamCandidates = this.streamCandidates.map((entry) =>
          entry.id === sourceCandidate.id ? { ...entry, ...sourceCandidate } : entry
        );
      }
      this.lastPlaybackErrorAt = 0;
      this.loadingVisible = true;
      this.paused = false;
      this.sourcesError = null;
      this.currentEngineFsStream = engineFs;
      this.engineFsPlaybackToken = claimEngineFsPlayback(this.currentEngineFsStream);
      this.updateLoadingVisibility();
      console.warn("EngineFS local playback failed; switching to public playback URL", {
        fromBaseUrlKind: currentEngineFsState.baseUrlKind,
        playbackUrl: publicEngineFsUrl,
        mediaErrorCode,
        avplayError
      });
      void this.playStreamByUrl(publicEngineFsUrl, {
        preservePanel: true,
        resetSilentAudioState: false,
        preservePendingRestore: Boolean(this.pendingPlaybackRestore),
        sourceCandidate: sourceCandidate || {
          url: publicEngineFsUrl,
          engineFs
        }
      });
      return;
    }

    // A range request can fail when the position or segment is outside the
    // window the provider still serves (common on live channels). Android
    // replays the same stream from position 0 once before changing engines.
    if (hlsResponseCode === 416 && this.retryCurrentStreamFromStartAfter416?.()) {
      return;
    }

    if (!this.hasPresentedPlaybackFrame && (mediaErrorCode === 2 || mediaErrorCode === 3 || mediaErrorCode === 4)) {
      if (currentEngineFsState) {
        const stats = await this.fetchCurrentEngineFsStats({ timeoutMs: 2500 });
        if (!this.playerRouteActive || this.playerMountToken !== mountToken || this.activePlaybackUrl !== errorPlaybackUrl) {
          return;
        }
        if (this.shouldRetryEngineFsStartupError(stats)) {
          this.scheduleEngineFsStartupRetry({ mediaErrorCode, stats });
          return;
        }
      }

      const isActiveTizenAvPlayStartupError =
        !currentEngineFsState &&
        isTizenAvPlayPlayback() &&
        !this.hasPresentedPlaybackFrame &&
        (mediaErrorCode === 2 || mediaErrorCode === 3 || mediaErrorCode === 4);
      if (isActiveTizenAvPlayStartupError) {
        // AVPlay's listener can report an error while the same native session
        // is still able to finish prepare/play. Keep Android's loading-until-
        // playback policy and let the existing startup watchdog decide whether
        // the session is genuinely stuck.
        this.loadingVisible = true;
        this.updateLoadingVisibility();
        if (!this.playbackStallTimer) {
          this.schedulePlaybackStallGuard();
        }
        console.warn("Tizen AVPlay startup error deferred while native session is active", {
          url: this.activePlaybackUrl,
          mediaErrorCode,
          avplayError
        });
        return;
      }

      if (!currentEngineFsState && this.retryTizenAvPlayThroughLocalProxy?.()) {
        return;
      }

      // webOS 6 refuses an MKV that declares FLAC or Opus audio (#2085).
      if (
        !currentEngineFsState &&
        mediaErrorCode === 4 &&
        this.isCurrentSourceLikelyMkv(this.activePlaybackUrl, currentSourceCandidate) &&
        (await PlayerController.startWebOsCompatibleAudioPlayback?.())
      ) {
        if (!this.playerRouteActive || this.playerMountToken !== mountToken || this.activePlaybackUrl !== errorPlaybackUrl) {
          return;
        }
        this.lastPlaybackErrorAt = 0;
        this.loadingVisible = true;
        this.updateLoadingVisibility();
        // The hidden tracks stay listed, as unsupported, like DTS without conversion.
        this.embeddedAudioTracks = this.normalizeEmbeddedAudioTracks(this.embeddedAudioTracks.map((track) => track.raw));
        this.refreshTrackDialogs();
        return;
      }

      this.markPlaybackSourceFailed(this.activePlaybackUrl);
      const targetEngine =
        !terminalHlsHttpFailure && typeof PlayerController.getAlternativePlaybackEngine === "function"
          ? PlayerController.getAlternativePlaybackEngine(this.activePlaybackUrl)
          : null;
      if (targetEngine) {
        this.lastPlaybackErrorAt = 0;
        this.loadingVisible = true;
        this.paused = false;
        this.sourcesError = null;
        this.updateLoadingVisibility();
        console.warn("Playback failed during startup; switching player engine", {
          url: this.activePlaybackUrl,
          mediaErrorCode,
          from: PlayerController.playbackEngine,
          to: targetEngine
        });
        void this.playStreamByUrl(this.activePlaybackUrl, {
          preservePanel: true,
          resetSilentAudioState: false,
          preservePendingRestore: Boolean(this.pendingPlaybackRestore),
          forceEngine: targetEngine
        });
        return;
      }
      this.markPlaybackSourceFailed(this.activePlaybackUrl);
      const startupErrorMessage = this.getStartupErrorMessage(mediaErrorCode, playbackErrorDetail, currentSourceCandidate);
      this.clearPlaybackStallGuard();
      this.releaseStartupAudioGate({ resume: false });
      if (this.tryServerPlaybackFallback?.(currentSourceCandidate)) return;
      this.showStartupError(startupErrorMessage, {
        mediaErrorCode,
        detail: playbackErrorDetail,
        eventDetail,
        streamCandidate: currentSourceCandidate,
        playbackUrl: this.activePlaybackUrl,
        reason: "startup-media-error"
      });
      console.warn("Playback failed during startup", {
        url: this.activePlaybackUrl,
        mediaErrorCode,
        avplayError
      });
      return;
    }

    const eventPlaybackEngine = String(eventDetail?.playbackEngine || "").trim();
    const isTizenAvPlayErrorEvent =
      isTizenAvPlayPlayback() || (Boolean(internals.Environment?.isTizen?.()) && eventPlaybackEngine === "tizen-avplay");
    const isTizenAvPlayRecoverableMidPlaybackError =
      isTizenAvPlayErrorEvent &&
      !currentEngineFsState &&
      !terminalHlsHttpFailure &&
      ((mediaErrorCode === 2 &&
        (avplayError === "player_error_connection_failed" || avplayError === "player_error_backend_disconnected")) ||
        avplayError === "player_error_generic");
    if (
      this.hasPresentedPlaybackFrame &&
      isTizenAvPlayRecoverableMidPlaybackError &&
      this.scheduleTizenAvPlayConnectionErrorRetry?.({ engine: eventPlaybackEngine || PlayerController.playbackEngine })
    ) {
      return;
    }

    const midPlaybackErrorMessage = `${this.mediaErrorMessage(mediaErrorCode, playbackErrorDetail, currentSourceCandidate)}. Choose another source manually.`;
    const midPlaybackErrorOptions = {
      mediaErrorCode,
      detail: playbackErrorDetail,
      eventDetail,
      streamCandidate: currentSourceCandidate,
      playbackUrl: this.activePlaybackUrl,
      reason: "media-error"
    };
    const presentMidPlaybackError = () => {
      this.markPlaybackSourceFailed(this.activePlaybackUrl);

      this.clearPlaybackStallGuard();
      this.releaseStartupAudioGate({ resume: false });
      this.loadingVisible = false;
      this.bufferingActive = false;
      this.paused = true;
      this.dismissPauseOverlay();
      this.updateLoadingVisibility();
      this.setControlsVisible(true, { focus: false });
      this.sourcesError = this.formatPlaybackErrorForSources(midPlaybackErrorMessage, midPlaybackErrorOptions);
      if (this.currentEngineFsStream) {
        logEngineFsDebug("EngineFS playback failed; keeping torrent alive until player exit or source change", {
          reason: "playback-error",
          infoHash: this.currentEngineFsStream.infoHash,
          fileIdx: this.currentEngineFsStream.fileIdx
        });
      }
      // Keep source switching user-initiated after an in-playback failure. Opening
      // the panel here steals focus from the player (notably on webOS) and differs
      // from Android TV, where fatal playback errors do not open Sources.
      this.renderSourcesPanel();

      console.warn("Playback failed", {
        url: this.activePlaybackUrl,
        mediaErrorCode
      });
    };

    // The native error handler already ended the old session; stop observing it
    // before an expired-link refresh can wait up to 15s for fresh sources.
    PlayerController.cancelProxyRedirectObservation?.();
    PlayerController.cancelProxyRedirectObservation = null;
    if (
      !currentEngineFsState &&
      this.tryRefreshExpiredLinkAfterError?.(midPlaybackErrorMessage, {
        ...midPlaybackErrorOptions,
        onFailure: presentMidPlaybackError
      })
    ) {
      return;
    }
    if (this.tryServerPlaybackFallback?.(currentSourceCandidate)) return;

    presentMidPlaybackError();
  };

  return { onWebOsAudioTrackSelectionChanged, onAvPlaySubtitleChange, onError };
}
