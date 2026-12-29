import * as internals from "./tizenStreamingServerResolver.js";

export function createTizenStreamingServerResolverMethods01() {
  const {
    Platform,
    TizenEngineFsService,
    TorrentSettingsStore,
    TizenCapabilities,
    RelaySettingsStore,
    RelayPlaybackCoordinator,
    warmUpRelay,
    TIZEN_STREAMING_KIND,
    removeRequestsByInfoHash,
    logTizenP2pDebug,
    normalizeInfoHash,
    getInfoHash,
    getMagnetUri,
    getDirectPlaybackUrl,
    getTrackerSources,
    normalizeBaseUrl,
    uniqueBaseUrls,
    withTimeout,
    buildPeerSearchSources,
    buildPlaybackUrl,
    selectFileIdx,
    getFilename,
    createTorrent,
    buildResolvedStream
  } = internals;

  const isRelayEnabled = () => {
    const relaySettings = RelaySettingsStore?.get?.();
    if (!relaySettings || relaySettings.engineMode === "INTERNAL") {
      return false;
    }
    return Boolean((relaySettings.pairedPhones || []).length > 0 || relaySettings.engineMode === "EXTERNAL");
  };

  const parseOptionalInt = (value, min, fallback) => {
    if (value === null || value === undefined) {
      return fallback;
    }
    const text = String(value).trim();
    if (!text) {
      return fallback;
    }
    const parsed = Number(text);
    if (!Number.isFinite(parsed) || !Number.isInteger(parsed) || parsed < min) {
      return fallback;
    }
    return parsed;
  };

  return {
    isRelayActive() {
      return Platform.isTizen() && isRelayEnabled();
    },
    supportsP2p() {
      return Platform.isTizen() && (TizenCapabilities.canUseP2p() || isRelayEnabled());
    },
    canResolveStream(stream = {}) {
      return Platform.isTizen() && Boolean(getInfoHash(stream)) && (TizenCapabilities.canUseP2p() || isRelayEnabled());
    },
    // Starting EngineFS takes several seconds on Tizen 6 (#1609); begin while the
    // source list is open so playback does not wait for it.
    warmUpForStreams(streams = []) {
      const hasTorrent = streams.some((stream) => this.canResolveStream(stream));
      if (!hasTorrent) {
        return false;
      }
      if (Platform.isTizen() && isRelayEnabled() && typeof warmUpRelay === "function") {
        void warmUpRelay().catch(() => {});
        if (!TorrentSettingsStore.get().p2pEnabled) {
          return true;
        }
      }
      if (!TorrentSettingsStore.get().p2pEnabled) {
        return false;
      }
      void TizenEngineFsService.ensureStarted({ purpose: "p2p" }).catch(() => {});
      return true;
    },
    isTorrentStream(stream = {}) {
      return Boolean(getInfoHash(stream));
    },
    isUnsupportedOnCurrentTizen(stream = {}) {
      return Platform.isTizen() && this.isTorrentStream(stream) && !TizenCapabilities.canUseP2p() && !isRelayEnabled();
    },
    getResolvedStreamState(stream = {}) {
      const state = stream?.tizenP2p || stream?.raw?.tizenP2p || null;
      if (state?.infoHash) {
        const playbackUrl = String(state.playbackUrl || stream.url || "").trim();
        if (state.baseUrlKind === "nuvio-relay") {
          return {
            kind: TIZEN_STREAMING_KIND,
            infoHash: normalizeInfoHash(state.infoHash),
            fileIdx: parseOptionalInt(state.fileIdx, 0, -1),
            playbackUrl,
            baseUrl: String(state.baseUrl || "").trim(),
            baseUrlKind: "nuvio-relay",
            relayDeviceId: state.relayDeviceId || "",
            relayDeviceName: state.relayDeviceName || "",
            fileSizeBytes: Number(state.fileSizeBytes || 0) || 0,
            audioProbe: state.audioProbe || null,
            mimeType: String(state.mimeType || stream.mimeType || stream.sourceType || "").trim() || null
          };
        }
        if (playbackUrl && !normalizeBaseUrl(playbackUrl)) {
          return null;
        }
        return {
          kind: TIZEN_STREAMING_KIND,
          infoHash: normalizeInfoHash(state.infoHash),
          fileIdx: parseOptionalInt(state.fileIdx, 0, -1),
          playbackUrl,
          baseUrl: normalizeBaseUrl(state.baseUrl || ""),
          baseUrlKind: "local-service",
          mimeType: String(state.mimeType || stream.mimeType || stream.sourceType || "").trim() || null
        };
      }
      const playbackUrl = String(stream?.url || stream?.externalUrl || stream || "").trim();
      if (!playbackUrl) {
        return null;
      }
      try {
        const parsed = new URL(playbackUrl);
        const match = parsed.pathname.match(/\/([0-9a-f]{40})\/(-?\d+)(?:\/|$)/i);
        if (!match) {
          return null;
        }
        if (!normalizeBaseUrl(playbackUrl)) {
          return null;
        }
        const fileIdx = Number(match[2]);
        return {
          kind: TIZEN_STREAMING_KIND,
          infoHash: String(match[1] || "").toLowerCase(),
          fileIdx: Number.isFinite(fileIdx) ? fileIdx : -1,
          playbackUrl,
          baseUrl: `${parsed.protocol}//${parsed.host}`,
          baseUrlKind: "local-service",
          mimeType: String(stream?.mimeType || stream?.sourceType || "").trim() || null
        };
      } catch (_) {
        return null;
      }
    },
    async remove(infoHash, { baseUrl = "", baseUrlKind = "", relayDeviceId = "", timeoutMs = 2500 } = {}) {
      const normalizedHash = normalizeInfoHash(infoHash);
      if (!normalizedHash || !Platform.isTizen()) {
        return { status: "unsupported" };
      }
      const matchesActiveRelay = RelayPlaybackCoordinator?.getActiveSession?.()?.infoHash === normalizedHash;
      if (baseUrlKind === "nuvio-relay" || matchesActiveRelay) {
        if (matchesActiveRelay && typeof RelayPlaybackCoordinator?.releaseActiveTorrent === "function") {
          return RelayPlaybackCoordinator.releaseActiveTorrent(normalizedHash);
        }
        if (typeof RelayPlaybackCoordinator?.dropOnPageExit === "function") {
          const sent = RelayPlaybackCoordinator.dropOnPageExit(normalizedHash, { relayDeviceId });
          return sent
            ? { status: "success", baseUrlKind: "nuvio-relay", infoHash: normalizedHash }
            : { status: "unavailable", detail: "Relay phone unavailable for deferred drop" };
        }
        return { status: "unavailable", detail: "Relay drop handler unavailable" };
      }
      const existingRequest = removeRequestsByInfoHash.get(normalizedHash);
      if (existingRequest) {
        return existingRequest;
      }
      const removeRequest = (async () => {
        const bases = uniqueBaseUrls([baseUrl, ...TizenEngineFsService.getLocalBaseUrls()]);
        let lastError = null;
        for (const candidateBaseUrl of bases) {
          try {
            const response = await withTimeout(
              fetch(`${candidateBaseUrl}/${encodeURIComponent(normalizedHash)}/remove`, {
                method: "GET",
                cache: "no-cache"
              }),
              timeoutMs,
              "Tizen EngineFS remove request timed out"
            );
            if (response.ok || response.status === 404) {
              return { status: "success", baseUrl: candidateBaseUrl };
            }
            lastError = new Error(`Tizen EngineFS remove failed with HTTP ${response.status}`);
          } catch (error) {
            lastError = error;
          }
        }
        return {
          status: "unavailable",
          detail: lastError?.message || "Tizen EngineFS remove endpoint unavailable"
        };
      })().finally(() => {
        removeRequestsByInfoHash.delete(normalizedHash);
      });
      removeRequestsByInfoHash.set(normalizedHash, removeRequest);
      return removeRequest;
    },
    async resolve(stream = {}, context = {}) {
      if (getDirectPlaybackUrl(stream)) {
        return { status: "success", stream };
      }
      if (!Platform.isTizen()) {
        return { status: "unsupported" };
      }
      if (isRelayEnabled() && RelayPlaybackCoordinator?.resolveTorrentStream) {
        const relayResult = await RelayPlaybackCoordinator.resolveTorrentStream(stream, context);
        if (relayResult?.action === "passthrough") {
          return { status: "success", stream: relayResult.stream };
        }
        if (relayResult?.action === "resolved") {
          return { status: "success", stream: relayResult.stream };
        }
        if (relayResult?.action === "error") {
          return {
            status: "error",
            detail: relayResult.detail || "No paired Nuvio Relay phone is available"
          };
        }
      }
      if (!TizenCapabilities.canUseP2p()) {
        return { status: "unsupported", detail: "Tizen P2P streaming is not supported on this TV" };
      }
      const infoHash = getInfoHash(stream);
      if (!infoHash) {
        return { status: "unsupported", detail: "Missing torrent infoHash" };
      }

      try {
        let baseUrl = "";
        const baseUrlKind = "local-service";
        const localService = await TizenEngineFsService.ensureStarted({ purpose: "p2p" });
        if (localService.status === "success" && localService.baseUrl) {
          baseUrl = localService.baseUrl;
        } else {
          return {
            status: "error",
            detail: localService.detail || "Tizen local EngineFS service did not start"
          };
        }
        const magnetUri = getMagnetUri(stream);
        const trackerSources = getTrackerSources(stream, magnetUri);
        const explicitFileIdx = parseOptionalInt(
          stream.fileIdx ?? stream.raw?.fileIdx ?? stream.clientResolve?.fileIdx ?? stream.raw?.clientResolve?.fileIdx,
          { min: 0, fallback: -1 }
        );
        const hasExplicitFileIdx = explicitFileIdx >= 0;
        const season = parseOptionalInt(context?.season, { min: 0, fallback: null });
        const episode = parseOptionalInt(context?.episode, { min: 1, fallback: null });
        const needsCreate = !hasExplicitFileIdx || trackerSources.length > 0;
        const createJson = needsCreate
          ? await createTorrent(baseUrl, {
              infoHash,
              fileIdx: explicitFileIdx,
              trackerSources,
              season,
              episode
            })
          : { infoHash, fileIdx: explicitFileIdx };
        const fileIdx = selectFileIdx(stream, createJson);
        if (!Number.isFinite(fileIdx) || fileIdx < 0) {
          return {
            status: "error",
            detail: "Tizen streaming server did not return a playable file index"
          };
        }
        // Android announces to its default trackers on every torrent; a stream
        // that already carries its file index skips the create call, so the
        // playback URL must carry them or the engine searches DHT only.
        const sources = buildPeerSearchSources(infoHash, trackerSources);
        const playbackUrl = buildPlaybackUrl(baseUrl, infoHash, fileIdx, sources);
        const filename = getFilename(createJson, fileIdx);
        logTizenP2pDebug("TizenStreamingServerResolver: P2P stream resolved", {
          baseUrl,
          playbackUrl,
          infoHash,
          fileIdx,
          filename: filename || null,
          createUsed: needsCreate
        });
        return {
          status: "success",
          stream: buildResolvedStream(stream, {
            baseUrl,
            baseUrlKind,
            infoHash,
            fileIdx,
            playbackUrl,
            filename,
            sources
          })
        };
      } catch (error) {
        return {
          status: "error",
          detail: error?.message || String(error || "Tizen streaming server resolve failed")
        };
      }
    }
  };
}
