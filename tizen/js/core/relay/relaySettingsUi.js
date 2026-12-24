import { buildDiagnosticReport, formatDiagnosticText } from "./relayDiagnostics.js";
import { diagnoseLanDiscovery, discoverAllLanPhones, findReadyPairedPhone, getLastDiscovery } from "./relayDiscovery.js";
import { RelayPlaybackCoordinator } from "./relayPlaybackCoordinator.js";
import { RelaySelfHealer } from "./relaySelfHealer.js";
import {
  DEFAULT_RELAY_PORT,
  pingPhone,
  pollPairingStatus,
  requestPairing,
  runLanSpeedTest
} from "./relayProtocol.js";
import { RelaySettingsStore } from "./relaySettingsStore.js";

const ENGINE_MODE_LABELS = {
  AUTO: "Auto (Phone Relay → EngineFS)",
  EXTERNAL: "External Phone Relay Only",
  INTERNAL: "Internal TV EngineFS Only"
};

function labelForEngineMode(mode) {
  return ENGINE_MODE_LABELS[mode] || ENGINE_MODE_LABELS.AUTO;
}

function summarizeLanTest(result) {
  if (!result) {
    return "Not tested yet";
  }
  return `${result.downloadMbps} Mbps · ${result.rttMs} ms · ${result.readiness}`;
}

export function renderNuvioRelaySettingsMarkup(model, { t, escapeHtml }) {
  const settings = RelaySettingsStore.get();
  const lastLanTest = RelayPlaybackCoordinator.getLastLanSpeedResult();
  const phones = settings.pairedPhones || [];
  const phoneRows = phones.length
    ? phones
        .map((phone) =>
          this.renderActionRow({
            focusKey: `playback:relayPhone:${phone.deviceId}`,
            title: phone.name || phone.deviceId,
            subtitle: `${phone.lastIp || "Unknown IP"}:${phone.port || 8765} · Priority ${phone.priority}`,
            value: phone.token ? "Paired" : "No token"
          })
        )
        .join("")
    : "";

  return `
    <div class="settings-relay-group">
      ${this.renderActionRow({
        focusKey: "playback:relayEngineMode",
        title: t("settings_relay_engine_mode_title", {}, "Nuvio Relay Engine Mode"),
        subtitle: t(
          "settings_relay_engine_mode_subtitle",
          {},
          "Choose whether torrent streams run on a paired Android phone, fallback to TV EngineFS, or stay internal"
        ),
        value: labelForEngineMode(settings.engineMode)
      })}
      ${this.renderToggleRow({
        focusKey: "playback:relayAllowEngineFsFallback",
        title: t("settings_relay_fallback_title", {}, "Allow EngineFS Fallback"),
        subtitle: t(
          "settings_relay_fallback_subtitle",
          {},
          "Fall back to the TV's local EngineFS service when no paired phone is reachable"
        ),
        checked: Boolean(settings.allowEngineFsFallback)
      })}
      ${this.renderToggleRow({
        focusKey: "playback:relayAutoFailover",
        title: t("settings_relay_failover_title", {}, "Auto Failover to Backup Phone"),
        subtitle: t(
          "settings_relay_failover_subtitle",
          {},
          "Switch seamlessly to another paired phone if the active relay disconnects mid-playback"
        ),
        checked: Boolean(settings.autoFailoverEnabled)
      })}
      ${this.renderToggleRow({
        focusKey: "playback:relayAutoCompatibleAudio",
        title: t("settings_relay_audio_auto_title", {}, "Auto-Select Compatible Audio"),
        subtitle: t(
          "settings_relay_audio_auto_subtitle",
          {},
          "Prefer AC-3/E-AC-3/AAC tracks instead of silent TrueHD/DTS on Samsung Tizen AVPlay"
        ),
        checked: Boolean(settings.autoSelectCompatibleAudio)
      })}
      ${this.renderToggleRow({
        focusKey: "playback:relayCodecWarnings",
        title: t("settings_relay_warnings_title", {}, "Codec & Stall Risk Warnings"),
        subtitle: t(
          "settings_relay_warnings_subtitle",
          {},
          "Show separate diagnostics for audio codec support, torrent swarm speed, and LAN throughput"
        ),
        checked: Boolean(settings.codecWarningsEnabled)
      })}
      ${this.renderActionRow({
        focusKey: "playback:relayScanAndPair",
        title: t("settings_relay_scan_pair_title", {}, "Scan LAN & Pair Phone"),
        subtitle: t(
          "settings_relay_scan_pair_subtitle",
          {},
          "Find Android phones running Nuvio Relay on your network and pair via 6-digit PIN or 1-tap approval"
        ),
        value: phones.length ? `${phones.length} paired` : "Pair"
      })}
      ${phoneRows}
      ${this.renderActionRow({
        focusKey: "playback:relayLanSpeedTest",
        title: t("settings_relay_speedtest_title", {}, "Phone ↔ TV LAN Speed Test"),
        subtitle: summarizeLanTest(lastLanTest),
        value: lastLanTest ? `${lastLanTest.downloadMbps} Mbps` : "Run",
        disabled: phones.length === 0
      })}
      ${this.renderActionRow({
        focusKey: "playback:relayQuickCheck",
        title: t("settings_relay_quick_check_title", {}, "One-Tap Connection Test"),
        subtitle: t(
          "settings_relay_quick_check_subtitle",
          {},
          "Verify TV subnet, paired phones, engine health, and LAN reachability"
        ),
        value: t("settings_relay_quick_check_btn", {}, "Check")
      })}
      ${this.renderActionRow({
        focusKey: "playback:relayDiagnostics",
        title: t("settings_relay_diagnostics_title", {}, "View Relay Diagnostics"),
        subtitle: t(
          "settings_relay_diagnostics_subtitle",
          {},
          "Inspect separated Torrent Swarm, LAN, Audio Codec, and AVPlay status (secrets redacted)"
        ),
        value: t("settings_relay_view_btn", {}, "View")
      })}
    </div>
  `;
}

export function registerNuvioRelaySettingsActions(context) {
  const settingsScreen = context || this;
  const isMounted = () => settingsScreen.isMounted !== false;
  const rerender = (options = { refreshModel: false }) => {
    if (!isMounted()) {
      return;
    }
    if (typeof settingsScreen.render === "function") {
      void settingsScreen.render(options);
    }
  };

  settingsScreen.actionMap.set("playback:relayEngineMode", () => {
    const current = RelaySettingsStore.get().engineMode;
    settingsScreen.openOptionDialog({
      title: "Nuvio Relay Engine Mode",
      options: [
        { id: "AUTO", label: ENGINE_MODE_LABELS.AUTO },
        { id: "EXTERNAL", label: ENGINE_MODE_LABELS.EXTERNAL },
        { id: "INTERNAL", label: ENGINE_MODE_LABELS.INTERNAL }
      ],
      selectedId: current,
      returnFocusKey: "playback:relayEngineMode",
      onSelect: (option) => {
        RelaySettingsStore.set({ engineMode: option.id });
      }
    });
  });

  settingsScreen.actionMap.set("playback:relayAllowEngineFsFallback", () => {
    const current = RelaySettingsStore.get();
    RelaySettingsStore.set({ allowEngineFsFallback: !current.allowEngineFsFallback });
  });

  settingsScreen.actionMap.set("playback:relayAutoFailover", () => {
    const current = RelaySettingsStore.get();
    RelaySettingsStore.set({ autoFailoverEnabled: !current.autoFailoverEnabled });
  });

  settingsScreen.actionMap.set("playback:relayAutoCompatibleAudio", () => {
    const current = RelaySettingsStore.get();
    RelaySettingsStore.set({ autoSelectCompatibleAudio: !current.autoSelectCompatibleAudio });
  });

  settingsScreen.actionMap.set("playback:relayCodecWarnings", () => {
    const current = RelaySettingsStore.get();
    RelaySettingsStore.set({ codecWarningsEnabled: !current.codecWarningsEnabled });
  });

  const completePairing = (phone, pairingResult) => {
    RelaySettingsStore.upsertPairedPhone({
      deviceId: pairingResult.deviceId || phone.deviceId,
      name: pairingResult.deviceName || phone.name,
      lastIp: phone.ip || phone.lastIp,
      port: phone.port || DEFAULT_RELAY_PORT,
      token: pairingResult.token,
      lastSeenAt: Date.now()
    });
    if (!isMounted()) {
      return;
    }
    settingsScreen.openOptionDialog({
      title: "Phone Paired",
      message: `Paired with ${pairingResult.deviceName || phone.name} (${phone.ip || phone.lastIp}).`,
      options: [{ id: "ok", label: "Done" }],
      selectedId: "ok",
      returnFocusKey: "playback:relayScanAndPair",
      onSelect: () => true
    });
    rerender();
  };

  const startApprovalPolling = (phone, requestId) => {
    const abortController = typeof globalThis.AbortController === "function" ? new globalThis.AbortController() : null;
    let cancelled = false;
    const cancelPolling = () => {
      cancelled = true;
      try {
        abortController?.abort();
      } catch (_) {}
    };

    if (!isMounted()) {
      return cancelPolling;
    }

    settingsScreen.openOptionDialog({
      title: "Approve on Phone",
      message: `Tap Approve on ${phone.name} to finish pairing.`,
      options: [{ id: "cancel", label: "Cancel" }],
      selectedId: "cancel",
      returnFocusKey: "playback:relayScanAndPair",
      onClose: () => cancelPolling(),
      onSelect: () => {
        cancelPolling();
        return true;
      }
    });

    void (async () => {
      const maxPolls = 30;
      for (let attempt = 0; attempt < maxPolls; attempt += 1) {
        if (cancelled || !isMounted()) {
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, 2000));
        if (cancelled || !isMounted()) {
          return;
        }
        try {
          const status = await pollPairingStatus(phone.ip, phone.port, requestId, {
            signal: abortController?.signal || null
          });
          if (cancelled || !isMounted()) {
            return;
          }
          if (status?.status === "approved" && status?.token) {
            completePairing(phone, status);
            return;
          }
          if (status?.status === "rejected" || status?.status === "expired") {
            settingsScreen.openOptionDialog({
              title: "Pairing Not Completed",
              message: `Phone reported status: ${status.status}.`,
              options: [{ id: "ok", label: "Close" }],
              selectedId: "ok",
              returnFocusKey: "playback:relayScanAndPair",
              onSelect: () => true
            });
            rerender();
            return;
          }
        } catch (_) {}
      }
      if (cancelled || !isMounted()) {
        return;
      }
      settingsScreen.openOptionDialog({
        title: "Pairing Timed Out",
        message: "Approval was not received on the phone in time.",
        options: [{ id: "ok", label: "Close" }],
        selectedId: "ok",
        returnFocusKey: "playback:relayScanAndPair",
        onSelect: () => true
      });
      rerender();
    })();

    return cancelPolling;
  };

  const beginPairingFlow = (phone) => {
    if (!isMounted()) {
      return;
    }
    const currentSettings = RelaySettingsStore.get();
    settingsScreen.openOptionDialog({
      title: `Pair with ${phone.name}`,
      message: `${phone.ip}:${phone.port} · Choose PIN or 1-tap approval on your phone.`,
      options: [
        { id: "tap", label: "Request 1-Tap Approval" },
        { id: "pin", label: "Enter 6-Digit PIN" }
      ],
      selectedId: "tap",
      returnFocusKey: "playback:relayScanAndPair",
      onSelect: (option) => {
        if (option.id === "pin") {
          settingsScreen.openTextDialog({
            title: "Enter 6-Digit PIN",
            subtitle: `Shown in Nuvio Relay on ${phone.name}`,
            placeholder: "123456",
            returnFocusKey: "playback:relayScanAndPair",
            onSubmit: async (pinValue) => {
              try {
                const res = await requestPairing(phone.ip, phone.port, {
                  tvId: currentSettings.tvId,
                  tvName: currentSettings.tvName,
                  pin: String(pinValue || "").trim()
                });
                if (!isMounted()) {
                  return false;
                }
                if (res?.token) {
                  completePairing(phone, res);
                  return false;
                }
                if (res?.requestId) {
                  startApprovalPolling(phone, res.requestId);
                  return false;
                }
                if (settingsScreen.textDialog) {
                  settingsScreen.textDialog.statusMessage = "Invalid PIN or pairing rejected.";
                  settingsScreen.textDialog.statusKind = "error";
                }
              } catch (error) {
                if (settingsScreen.textDialog) {
                  settingsScreen.textDialog.statusMessage = error?.message || "Could not verify PIN.";
                  settingsScreen.textDialog.statusKind = "error";
                }
              }
              return false;
            }
          });
          return false;
        }

        let cancelled = false;
        const cancelRequest = () => {
          cancelled = true;
        };
        settingsScreen.openOptionDialog({
          title: "Requesting Approval…",
          message: `Sending pairing request to ${phone.name} (${phone.ip}:${phone.port}).`,
          options: [{ id: "cancel", label: "Cancel" }],
          selectedId: "cancel",
          returnFocusKey: "playback:relayScanAndPair",
          onClose: () => cancelRequest(),
          onSelect: () => {
            cancelRequest();
            return true;
          }
        });

        void requestPairing(phone.ip, phone.port, {
          tvId: currentSettings.tvId,
          tvName: currentSettings.tvName
        })
          .then((res) => {
            if (cancelled || !isMounted()) {
              return;
            }
            if (res?.token) {
              completePairing(phone, res);
            } else if (res?.requestId) {
              startApprovalPolling(phone, res.requestId);
              rerender();
            } else {
              settingsScreen.openOptionDialog({
                title: "Pairing Failed",
                message: "Phone did not return a pairing token or approval request.",
                options: [{ id: "ok", label: "Close" }],
                selectedId: "ok",
                returnFocusKey: "playback:relayScanAndPair",
                onSelect: () => true
              });
              rerender();
            }
          })
          .catch((error) => {
            if (cancelled || !isMounted()) {
              return;
            }
            settingsScreen.openOptionDialog({
              title: "Pairing Failed",
              message: error?.message || "Could not reach phone.",
              options: [{ id: "ok", label: "Close" }],
              selectedId: "ok",
              returnFocusKey: "playback:relayScanAndPair",
              onSelect: () => true
            });
            rerender();
          });
        return false;
      }
    });
  };

  const openManualIpDialog = () => {
    if (!isMounted()) {
      return;
    }
    const currentSettings = RelaySettingsStore.get();
    const defaultPrefix = currentSettings.lastSubnetPrefix || "192.168.1";
    const lastPhoneIp = currentSettings.pairedPhones?.[0]?.lastIp || "";
    settingsScreen.openTextDialog({
      title: "Enter Phone IP Address",
      subtitle: "Shown on Nuvio Relay Dashboard (e.g. 192.168.1.45)",
      value: lastPhoneIp,
      placeholder: `${defaultPrefix}.100`,
      inputType: "url",
      returnFocusKey: "playback:relayScanAndPair",
      onSubmit: async (rawIp) => {
        const cleaned = String(rawIp || "")
          .replace(/[^\x21-\x7E]/g, "")
          .replace(/,/g, ".")
          .replace(/^https?:\/\//i, "")
          .replace(/[/?#].*$/, "")
          .replace(/[^0-9a-zA-Z.:-]/g, "");
        const colonParts = cleaned.split(":");
        if (colonParts.length > 2) {
          if (settingsScreen.textDialog) {
            settingsScreen.textDialog.statusMessage = `Invalid host:port: "${cleaned}" (example: ${defaultPrefix}.128)`;
            settingsScreen.textDialog.statusKind = "error";
          }
          return false;
        }
        const host = colonParts[0] || "";
        const portPart = colonParts.length === 2 ? colonParts[1] : "";
        const octets = host.split(".");
        const isValidIpv4 =
          octets.length === 4 &&
          octets.every((octet) => {
            if (!/^\d{1,3}$/.test(octet)) {
              return false;
            }
            const num = Number(octet);
            return Number.isInteger(num) && num >= 0 && num <= 255;
          });
        if (!isValidIpv4) {
          if (settingsScreen.textDialog) {
            settingsScreen.textDialog.statusMessage = `Invalid IPv4: "${host}" (example: ${defaultPrefix}.128)`;
            settingsScreen.textDialog.statusKind = "error";
          }
          return false;
        }
        let port = DEFAULT_RELAY_PORT;
        if (portPart !== "") {
          if (!/^\d{1,5}$/.test(portPart)) {
            if (settingsScreen.textDialog) {
              settingsScreen.textDialog.statusMessage = `Invalid port: "${portPart}" (must be 1-65535)`;
              settingsScreen.textDialog.statusKind = "error";
            }
            return false;
          }
          const parsedPort = Number(portPart);
          if (!Number.isInteger(parsedPort) || parsedPort < 1 || parsedPort > 65535) {
            if (settingsScreen.textDialog) {
              settingsScreen.textDialog.statusMessage = `Invalid port: ${portPart} (must be 1-65535)`;
              settingsScreen.textDialog.statusKind = "error";
            }
            return false;
          }
          port = parsedPort;
        }
        try {
          const ping = await pingPhone(host, port, { timeoutMs: 2500 });
          if (!isMounted()) {
            return false;
          }
          const phone = {
            deviceId: String(ping.deviceId || host),
            name: String(ping.deviceName || ping.name || "Android Phone").trim(),
            ip: host,
            lastIp: host,
            port: Number(ping.port || port),
            latencyMs: ping.latencyMs || 0
          };
          beginPairingFlow(phone);
          return false;
        } catch (error) {
          if (settingsScreen.textDialog) {
            settingsScreen.textDialog.statusMessage =
              error?.message || `Could not reach Nuvio Relay at ${host}:${port}.`;
            settingsScreen.textDialog.statusKind = "error";
          }
          return false;
        }
      }
    });
  };

  const startLanScan = () => {
    if (!isMounted()) {
      return;
    }
    const scanAbortController = typeof globalThis.AbortController === "function" ? new globalThis.AbortController() : null;
    let cancelled = false;
    const cancelScan = () => {
      cancelled = true;
      try {
        scanAbortController?.abort();
      } catch (_) {}
    };

    settingsScreen.openOptionDialog({
      title: "Scanning LAN…",
      message: "Looking for Android phones running Nuvio Relay on port 8765.",
      options: [
        { id: "manual", label: "Enter Phone IP Manually" },
        { id: "cancel", label: "Cancel" }
      ],
      selectedId: "manual",
      returnFocusKey: "playback:relayScanAndPair",
      onClose: () => cancelScan(),
      onSelect: (option) => {
        cancelScan();
        if (option.id === "manual") {
          openManualIpDialog();
          return false;
        }
        return true;
      }
    });

    let lastProgressUpdateAt = 0;
    const foundNames = [];
    void discoverAllLanPhones({
      signal: scanAbortController?.signal || null,
      onDeviceFound: (device) => {
        if (cancelled || !isMounted()) return;
        const label = `${device.name || device.deviceId} (${device.ip})`;
        if (!foundNames.includes(label)) {
          foundNames.push(label);
        }
        if (settingsScreen.optionDialog && settingsScreen.optionDialog.title === "Scanning LAN…") {
          const messageText = `Found: ${foundNames.slice(0, 3).join(", ")} · Continuing scan…`;
          settingsScreen.optionDialog.message = messageText;
          const messageEl = settingsScreen.container?.querySelector?.(
            "[data-option-dialog-role='message'], .settings-option-dialog-message"
          );
          if (messageEl) {
            messageEl.textContent = messageText;
          }
        }
      },
      onProgress: ({ scanned, total, foundCount, subnetPrefix }) => {
        if (cancelled || !isMounted()) {
          return;
        }
        const now = Date.now();
        if (now - lastProgressUpdateAt < 350 && scanned < total) {
          return;
        }
        lastProgressUpdateAt = now;
        if (settingsScreen.optionDialog && settingsScreen.optionDialog.title === "Scanning LAN…") {
          const foundHint = foundNames.length ? ` · ${foundNames[0]}` : "";
          const messageText = `Subnet ${subnetPrefix}.x · ${scanned}/${total} checked · ${foundCount} found${foundHint}`;
          settingsScreen.optionDialog.message = messageText;
          const messageEl = settingsScreen.container?.querySelector?.(
            "[data-option-dialog-role='message'], .settings-option-dialog-message"
          );
          if (messageEl) {
            messageEl.textContent = messageText;
          }
        }
      }
    })
      .then((phones) => {
        if (cancelled || !isMounted()) {
          return;
        }
        if (!phones.length) {
          settingsScreen.openOptionDialog({
            title: "No Phones Found",
            message:
              "Ensure Nuvio Relay is running on the same Wi-Fi/LAN, or enter your phone IP once manually.",
            options: [
              { id: "manual", label: "Enter Phone IP Manually" },
              { id: "retry", label: "Retry LAN Scan" },
              { id: "close", label: "Close" }
            ],
            selectedId: "manual",
            returnFocusKey: "playback:relayScanAndPair",
            onSelect: (option) => {
              if (option.id === "manual") {
                openManualIpDialog();
                return false;
              }
              if (option.id === "retry") {
                startLanScan();
                return false;
              }
              return true;
            }
          });
          rerender();
          return;
        }
        settingsScreen.openOptionDialog({
          title: "Select Relay Phone",
          options: [
            ...phones.map((phone) => ({
              id: phone.deviceId,
              label: `${phone.name} (${phone.ip}:${phone.port})`,
              description: phone.paired ? "Already paired · re-pair" : `${phone.latencyMs} ms`
            })),
            { id: "__manual__", label: "Enter Phone IP Manually" }
          ],
          selectedId: phones[0].deviceId,
          returnFocusKey: "playback:relayScanAndPair",
          onSelect: (option) => {
            if (option.id === "__manual__") {
              openManualIpDialog();
              return false;
            }
            const picked = phones.find((entry) => entry.deviceId === option.id);
            if (picked) {
              beginPairingFlow(picked);
            }
            return false;
          }
        });
        rerender();
      })
      .catch((error) => {
        if (cancelled || !isMounted()) {
          return;
        }
        settingsScreen.openOptionDialog({
          title: "Scan Failed",
          message: error?.message || "LAN discovery failed.",
          options: [
            { id: "manual", label: "Enter Phone IP Manually" },
            { id: "close", label: "Close" }
          ],
          selectedId: "manual",
          returnFocusKey: "playback:relayScanAndPair",
          onSelect: (option) => {
            if (option.id === "manual") {
              openManualIpDialog();
              return false;
            }
            return true;
          }
        });
        rerender();
      });
  };

  settingsScreen.actionMap.set("playback:relayScanAndPair", () => {
    startLanScan();
  });

  const pairedPhones = RelaySettingsStore.get().pairedPhones || [];
  pairedPhones.forEach((phone) => {
    settingsScreen.actionMap.set(`playback:relayPhone:${phone.deviceId}`, () => {
      settingsScreen.openOptionDialog({
        title: phone.name || phone.deviceId,
        message: `${phone.lastIp || "Unknown"}:${phone.port || DEFAULT_RELAY_PORT} · Priority ${phone.priority}`,
        options: [
          { id: "priority-0", label: "Set Highest Priority (0)" },
          { id: "priority-1", label: "Set Priority 1" },
          { id: "priority-2", label: "Set Priority 2" },
          { id: "remove", label: "Remove Paired Phone" }
        ],
        selectedId: `priority-${Math.min(2, phone.priority)}`,
        returnFocusKey: `playback:relayPhone:${phone.deviceId}`,
        onSelect: (option) => {
          if (option.id === "remove") {
            RelaySettingsStore.removePairedPhone(phone.deviceId);
          } else if (option.id === "priority-0") {
            RelaySettingsStore.setPhonePriority(phone.deviceId, 0);
          } else if (option.id === "priority-1") {
            RelaySettingsStore.setPhonePriority(phone.deviceId, 1);
          } else if (option.id === "priority-2") {
            RelaySettingsStore.setPhonePriority(phone.deviceId, 2);
          }
        }
      });
    });
  });

  settingsScreen.actionMap.set("playback:relayLanSpeedTest", () => {
    if (!isMounted()) {
      return;
    }
    const testAbortController = typeof globalThis.AbortController === "function" ? new globalThis.AbortController() : null;
    let cancelled = false;
    const cancelTest = () => {
      cancelled = true;
      try {
        testAbortController?.abort();
      } catch (_) {}
    };

    settingsScreen.openOptionDialog({
      title: "Running LAN Speed Test…",
      message: "Finding paired phone and measuring Phone ↔ TV throughput.",
      options: [{ id: "close", label: "Close" }],
      selectedId: "close",
      returnFocusKey: "playback:relayLanSpeedTest",
      onClose: () => cancelTest(),
      onSelect: () => {
        cancelTest();
        return true;
      }
    });

    void findReadyPairedPhone()
      .then(async (discovery) => {
        if (cancelled || !isMounted()) {
          return;
        }
        const phone = discovery?.selected;
        if (!phone) {
          const saved = RelaySettingsStore.get().pairedPhones || [];
          const message = saved.length
            ? `Saved phone(s) did not respond: ${saved.map((p) => `${p.name} (${p.lastIp}:${p.port || DEFAULT_RELAY_PORT})`).join(", ")}. Check that Nuvio Relay is Running on the same Wi-Fi.`
            : "No paired phone saved on this TV yet. Run Scan LAN & Pair Phone first.";
          settingsScreen.openOptionDialog({
            title: "No Paired Phone Online",
            message,
            options: [{ id: "ok", label: "Close" }],
            selectedId: "ok",
            returnFocusKey: "playback:relayLanSpeedTest",
            onSelect: () => true
          });
          rerender();
          return;
        }
        const result = await runLanSpeedTest(phone, { signal: testAbortController?.signal || null });
        if (cancelled || !isMounted()) {
          return;
        }
        RelayPlaybackCoordinator.recordLanSpeedResult(result);
        settingsScreen.openOptionDialog({
          title: "LAN Speed Test Complete",
          message: `${phone.name}: ${result.downloadMbps} Mbps · RTT ${result.rttMs} ms · ${result.readiness}`,
          options: [{ id: "ok", label: "Close" }],
          selectedId: "ok",
          returnFocusKey: "playback:relayLanSpeedTest",
          onSelect: () => true
        });
        rerender();
      })
      .catch((error) => {
        if (cancelled || !isMounted()) {
          return;
        }
        settingsScreen.openOptionDialog({
          title: "Speed Test Failed",
          message: error?.message || "Could not complete LAN speed test.",
          options: [{ id: "ok", label: "Close" }],
          selectedId: "ok",
          returnFocusKey: "playback:relayLanSpeedTest",
          onSelect: () => true
        });
        rerender();
      });
  });

  settingsScreen.actionMap.set("playback:relayQuickCheck", () => {
    settingsScreen.openOptionDialog({
      title: "Connection Test",
      message: "Checking TV network, paired phones, UDP discovery, and engine health…",
      options: [{ id: "close", label: "Close" }],
      selectedId: "close",
      returnFocusKey: "playback:relayQuickCheck",
      onSelect: () => true
    });
    void diagnoseLanDiscovery({ store: RelaySettingsStore })
      .then((diag) => {
        if (!isMounted()) return;
        const lines = [
          `Result: ${diag.reason}`,
          `TV IP: ${diag.tvIp || "unknown"} (/${diag.prefixLength || 24})`,
          `Gateway: ${diag.gateway || "unknown"}`,
          `Paired online: ${diag.onlineCount ?? 0} (${diag.readyCount ?? 0} engine ready)`,
          `Sources: UDP ${diag.udpFound ?? 0} · L1 ${diag.layer1Matched ?? 0} · L2 scanned ${diag.layer2Scanned ?? 0}`,
          `Elapsed: ${diag.elapsedMs ?? 0} ms`
        ];
        settingsScreen.openOptionDialog({
          title: diag.reason === "OK" ? "Connection Test: OK" : "Connection Test: Check Needed",
          message: lines.join("\n"),
          options: [{ id: "ok", label: "Close" }],
          selectedId: "ok",
          returnFocusKey: "playback:relayQuickCheck",
          onSelect: () => true
        });
      })
      .catch((error) => {
        if (!isMounted()) return;
        settingsScreen.openOptionDialog({
          title: "Connection Test Failed",
          message: error?.message || "Could not run connection test.",
          options: [{ id: "ok", label: "Close" }],
          selectedId: "ok",
          returnFocusKey: "playback:relayQuickCheck",
          onSelect: () => true
        });
      });
  });

  settingsScreen.actionMap.set("playback:relayDiagnostics", () => {
    const storedRisks =
      typeof RelayPlaybackCoordinator.getLastPlaybackRisks === "function"
        ? RelayPlaybackCoordinator.getLastPlaybackRisks()
        : [];
    const lastTorrentStat =
      typeof RelayPlaybackCoordinator.getLastTorrentStat === "function"
        ? RelayPlaybackCoordinator.getLastTorrentStat()
        : null;
    const lastDiagnosis =
      typeof RelaySelfHealer.getLastDiagnosis === "function"
        ? RelaySelfHealer.getLastDiagnosis()
        : null;
    const report = buildDiagnosticReport({
      activeSession: RelayPlaybackCoordinator.getActiveSession(),
      lastDiscovery: getLastDiscovery(),
      lastPhoneStatus: RelayPlaybackCoordinator.getLastPhoneStatus(),
      lastTorrentStat,
      lastLanTest: RelayPlaybackCoordinator.getLastLanSpeedResult(),
      lastDiagnosis: lastDiagnosis?.cause && lastDiagnosis.cause !== "HEALTHY" ? lastDiagnosis : null,
      risks: storedRisks.length ? storedRisks : settingsScreen.relayRiskWarnings || [],
      store: RelaySettingsStore
    });
    settingsScreen.openOptionDialog({
      title: "Nuvio Relay Diagnostics",
      message: formatDiagnosticText(report),
      options: [{ id: "ok", label: "Close" }],
      selectedId: "ok",
      returnFocusKey: "playback:relayDiagnostics",
      onSelect: () => true
    });
  });
}
