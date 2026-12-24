# Nuvio Relay — PROGRESS.md

Son güncelleme: 2026-12-24 (`v2.0.0`)

## Sürüm 2.0.0 — Tamamlanan Ar-Ge ve Mühendislik Geliştirmeleri

### 1. LAN Discovery 2.0
- [x] Gerçek subnet maskesi (CIDR) algılama ve akıllı tarama listesi (`buildSmartHostList`, TV IP/gateway atlama, en fazla 768 hedef)
- [x] `plugin-http.cjs` (strict ES5 / Node 4.4.3) üzerinde loopback `/relay-network-info` ve `/relay-discover` UDP v2 köprüsü
- [x] `DiscoveryBroadcaster`: 5 saniyelik sürekli broadcast spam yerine talep odaklı `NUVIO_DISCOVER_V2` unicast yanıtlayıcı + açılış/IP değişiminde 2 paketlik burst + isteğe bağlı NSD (`enableMdnsDiscovery = false` varsayılan)
- [x] DHCP IP değişimi ve **karşılıklı IP takası** (Layer 1) kurtarması
- [x] Hazır olmayan (`engineReady: false`) telefonların Layer 2 keşfini engellemesi düzeltildi
- [x] Erken sonuç bildirimi (`onDeviceFound`), IP geçmişi (`ipHistory` max 5), çoklu alt ağ fallback ve yapılandırılmış keşif teşhisi (`diagnoseLanDiscovery`)

### 2. Akıllı Çoklu Telefon Sistemi
- [x] Bağlantı kalitesi, motor sağlığı, termal durum, pil seviyesi, aktif yük, öncelik ağırlığı ve yerel geçmiş güvenilirlik puanıyla (`RelayPerformanceStore`) otomatik seçim
- [x] Hazırlama başarısızlığında yedek telefona kademeli geçiş (prepare-failure cascade)
- [x] Kesintide 2-probe doğrulamalı hysteresis ile gereksiz geçiş önleme ve son konumdan devam
- [x] Düşük maliyetli warm standby (45s ping) ve tahmini pre-warm (25s auto-drop)
- [x] Çoklu TV için `sessionId` bazlı oturum izolasyonu (son TV ayrılmadıkça torrent motorundan düşürülmez)

### 3. Akıllı Streaming & Tampon Motoru
- [x] [`StreamHealthEngine`](android/app/src/main/java/com/nuviorelay/core/StreamHealthEngine.kt): çift EWMA (`α=0.35/0.10/0.25`), MPC alt sınır hız tahmini, gerçek bitrate ihtiyacı (`ebml_duration` 1.25x/1.35x, `torrserver_bitrate`, `ewma_lan`, `heuristic`)
- [x] TorrServer `CacheStat` `Pieces`/`Readers` haritasından okuma noktasının hemen önündeki **kesintisiz (contiguous) buffer runway** ve **head-of-line blocking** tespiti
- [x] Yeni kurulumlarda varsayılan **`CacheProfile.AUTO`** (RAM 64..384 MB + termal koruma + BOLA esinli öneri; mevcut kayıtlı profil korunur)
- [x] İptal edilebilir eski preload görevleri (`preloadTorrentWithCancel`), adaptif metadata bekleme (`250ms→500ms`, maks `12s`) ve `RangeTelemetryTracker` (TTFB, upstream/downstream bekleme, seek sayacı)

### 4. Torrent Motoru Ar-Ge (`TorrServer MatriX.152`)
- [x] Go kaynak kodundan `POST /settings` davranışının **tüm aktif torrentleri ~2s düşürdüğü** doğrulandı → `activeStreams > 0` iken ayar uygulama ertelendi (`flushPendingConfigIfIdle`)
- [x] Kullanılmayan `MatriX.152` alanları (`pending_peers`, `half_open_peers`, `loaded_size`, `chunks_read_useful/wasted`, `pieces_dirtied_good/bad`, `duration_seconds`, `bit_rate`) aktif hale getirildi
- [x] Çoklu dosya/bölüm seçiminde `hintFilename`, sample/extra dışlama, `S02E04-E05` / `2x05` / `Season 2/05` / anime kalıpları
- [x] 5 × 2s döngüde bir API donma watchdog'u (3 yanıtsız kontrolde restart, `MAX_RESTARTS = 4`, 10 dk sağlıklı çalışma sonrası sayaç sıfırlama)

### 5. Otomatik Teşhis ve Kendini Onarma (Bulut/AI Gerektirmez)
- [x] Deterministik yerel kök-neden sınıflandırıcısı (Torrent / LAN / Telefon Termal / Cache HOL / Kodek / AVPlay) ve güven yüzdesi
- [x] [`RelaySelfHealer`](tizen/js/core/relay/relaySelfHealer.js): anti-loop devre kesici (90s içinde maks 2 aynı telefon reconnect, 45s failover bekleme süresi)
- [x] [`RelayPerformanceStore`](tizen/js/core/relay/relayPerformanceStore.js): cihaz bazlı yerel EWMA güvenilirlik profili (maks 16 cihaz, sıfır gizli bilgi)

### 6. Tizen & AVPlay Optimizasyonu
- [x] `AudioCompatAnalyzer`: EBML `Info` (`Duration` / `TimestampScale`), `SeekHead`/`Cues` (`hasFrontCues`), `HDR10`/`HLG`, altyazı izi tespiti ve `commentary`/`AD` dışlayarak kalite sıralı ses izi önerisi
- [x] Tizen tarafında mevcut DTS/TrueHD ses dönüştürme imkânı varsa `CODEC_AUDIO_CONVERSION_AVAILABLE` uyarısı
- [x] `playerScreenContextDependencies-01.js` ve `playerVideoEventHandlers.js` içinde `RelaySelfHealer` bağlantısı

### 7. Android Performansı, Pil ve Android 17 Hazırlığı
- [x] `NetworkGuard`: `registerDefaultNetworkCallback` ile bağımsız mobil veri koruması (4s debounce, IP değişiminde anlık re-announce)
- [x] Adaptif polling (`2.5s` aktif / `5s` hazır / `12s` derin boşta)
- [x] `RelayGatewayServer`: sınırlı çift thread pool (control `8..32/q64`, stream `2..8/q8`) ve `503 Retry-After: 1` backpressure; `socketHandedOff` soket ömrü hatası düzeltildi
- [x] API 33+ üzerinde kalıcı `MulticastLock` kaldırıldı; 3 dk derin boşta kalınca `WifiLock` bırakılır
- [x] `OnThermalStatusChangedListener` ile otomatik termal kısıtlama
- [x] `LocalNetworkPermissionHelper`: Android 17 `ACCESS_LOCAL_NETWORK` (`targetSdk >= 37`) hazırlığı (API 36'da gereksiz izin istenmez)

### 8. Güvenlik ve Gizlilik
- [x] `savePairedDevices()` artık düz metin cihaz token'ı diske yazmaz
- [x] Unauthenticated `/api/v1/ping` minimize edildi (`pairedDeviceFingerprints` kaldırıldı, `protocolVersion: 1` + `apiRevision: 2` + `capabilities`)
- [x] Eşleştirme isteklerinde IP başına hız sınırı (`5/dk`, maks `10` bekleyen istek → HTTP `429`)
- [x] Yanıt gövdesini de kapsayan timeout (`fetchWithTimeout`) ve hız testi parça zaman aşımı (`chunkTimeoutMs: 5000`)
- [x] Passkey, `/announce/<hex>`, magnet `tr=` redaksiyonu ve kısa (`<4` karakter) dummy secret'ların hata metinlerini bozmasını önleyen koruma

### 9. UX, Yerelleştirme ve Tek Dokunuşla Test
- [x] Android `DashboardScreen` (pil kısıtlama uyarısı, buffer runway/stall çipi), `ProfilesScreen` (`AUTO` profili, termal koruma ve mDNS anahtarları), `DiagnosticsScreen` (kök-neden kartı, Android 17 yerel ağ durumu)
- [x] Tizen `relaySettingsUi`: artımlı `onDeviceFound` tarama, `playback:relayQuickCheck` tek dokunuşla bağlantı testi, zenginleştirilmiş teşhis ekranı
- [x] EN/TR yerelleştirme paritesi: Android `131/131`, Tizen `relay` anahtarları `19/19`

### 10. Test, E2E ve Release Altyapısı
- [x] Gerçek Kotlin Gateway ↔ Tizen JS çapraz yığın E2E harness (`RealGatewayE2eHarness.kt` + `scripts/test-real-gateway-e2e.mjs`) + hata enjeksiyonu ve loopback benchmarkları
- [x] Android (`versionCode 200`, `versionName "2.0.0"`) ve Tizen (`2.0.0`) sürüm birliği
- [x] `scripts/build-all.sh` ve GitHub Actions (`android-ci.yml`, `tizen-ci.yml`, `release.yml`) güncellendi
- [ ] Fiziksel cihaz testleri (Infinix GT 20 Pro / Android 16 XOS, Samsung One UI Tizen 10, TP-Link EX520v) — ayrıntılı liste [docs/TEST_RESULTS.md](docs/TEST_RESULTS.md) içinde

### 11. İleri Sürüm Notları (Bilinçli Olarak Ertelenenler)
- [ ] Telefon üzerinde FFmpeg video transcode veya tam ses yeniden kodlama (pil/termal maliyet ve bağımlılık boyutu nedeniyle elendi — bkz. [docs/RESEARCH.md](docs/RESEARCH.md))
- [ ] Android 17 `targetSdk 37` ve `ACCESS_LOCAL_NETWORK` runtime izni (SDK 37 yaygınlaşınca etkinleştirilecek)
- [ ] Otomatik uygulama güncelleme kontrolü
- [ ] GitHub Release için release keystore ve TV DUID sertifikalı WGT imzalama otomasyonu
