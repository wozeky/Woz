# Nuvio Relay — Araştırma, İnovasyon ve Karar Kaydı (v2.0.0)

Son güncelleme: 2026-12-24

Bu belge, **Nuvio Relay v2.0.0** geliştirme sürecindeki kaynak kodu denetimlerini, akademik/sektörel streaming araştırmalarını, özgün mimari yenilikleri, bilinçli olarak **elenen fikirleri** ve resmî kaynak bağlantılarını içerir.

---

## 1. Torrent Motoru Karşılaştırması ve `TorrServer MatriX.152` Kaynak İncelemesi

> **Önemli ayrım:** `StremioK` bir **Tizen istemcisidir**, torrent motoru değildir.

| Kriter | **TorrServer (`MatriX.152`)** *(Seçili)* | **libtorrent (C++ / JNI / NDK)** | **rqbit (`librqbit`, Rust)** | **EngineFS (Tizen Node)** | **StremioK (İstemci)** |
| --- | --- | --- | --- | --- | --- |
| **Rol** | Bağımsız Go torrent→HTTP akış sunucusu | Çekirdek C++ BitTorrent kütüphanesi | Yerleşik HTTP API'li Rust istemcisi | `NuvioTVSmart` içi loopback Node köprüsü | Tizen 3.0+ Stremio istemcisi |
| **Android 16 / 16 KB ELF** | **Doğrulandı:** Tüm 3 `PT_LOAD` segmenti >= 16 KB (`0x4000`) | NDK + Boost + OpenSSL + `max-page-size=16384` yüksek bakım maliyeti | `cargo-ndk` + özel JNI sarmalayıcı gerekir | TV donanımında kısıtlı RAM/CPU | Uygulanamaz |
| **RAM Halka Tamponu** | Yerleşik, çalışma zamanında ayarlanabilir (`CacheSize`, `ReaderReadAHead`, `PreloadCache`) | En esnek (`set_piece_deadline`), ancak özel HTTP sunucu + eviction döngüsü gerekir | Sıralı okuma iyi, TV remux RAM halka tamponu daha az olgun | TV RAM sınırına takılır | Yok |
| **Lisans** | **GPL-3.0** | BSD-3-Clause | Apache-2.0 | GPL-3.0 | MIT |
| **Güvenlik Sınırı** | `127.0.0.1:8090` izole alt süreç, Kotlin proxy arkasında | Süreç içi JNI çökme riski | Alt süreç olarak çalıştırılabilir | Loopback-only | N/A |

### `YouROK/TorrServer` (`MatriX.152`) Go Kaynak Denetim Bulguları
1. **`POST /settings` kritik davranışı (`apihelper.go:SetSettings`):** Ayar güncellemesi mevcut BT istemcisini yeniden yapılandırarak **tüm aktif torrentleri ~2 saniye boyunca düşürür**. Çözüm: `TorrServerProcessManager.applyConfig()` artık `activeStreams > 0` iken güncellemeyi erteler (`hasPendingConfig()` / `flushPendingConfigIfIdle()`).
2. **Kullanılmayan telemetri alanları:** `MatriX.152` zaten `pending_peers`, `half_open_peers`, `loaded_size`, `chunks_read_useful`, `chunks_read_wasted`, `pieces_dirtied_good`, `pieces_dirtied_bad`, `duration_seconds`, `bit_rate` ile `CacheStat` içinde tam `Pieces` ve `Readers` haritasını döndürüyordu. v2.0.0'da tamamı `TorrServerClient` ve `StreamHealthEngine` içine bağlandı.
3. **Eski `PickBestFile` sınırı:** Çoklu bölüm ve anime paketlerinde yanlış dosya veya `Sample/` seçilebiliyordu; `hintFilename`, sample/extra dışlama ve `S02E04-E05` / `2x05` / `Season 2/05` / `Ep 05` / `- 05 ` kalıpları eklendi.
4. **Watchdog:** Go sürecinin HTTP API'si kilitlense bile PID hayatta kalabilir; bu nedenle 5 × 2s döngüde bir echo probe yapılır, 3 ardışık yanıtsız probe'da kontrollü yeniden başlatma uygulanır (`MAX_RESTARTS = 4`, 10 dk sağlıklı çalışma sonrası sayaç sıfırlama).

---

## 2. LAN Discovery 2.0 ve Tizen Kısıtları

- Samsung Tizen web uygulaması (`WRT`) doğrudan ham UDP soketi açamaz; buna karşın `NuvioTVSmart` içinde paketlenen yerel `plugin-http.cjs` servisi (eski modellerle uyumluluk için **strict ES5 / Node 4.4.3** kurallarına uymak zorunda) `os` ve `dgram` modüllerini kullanabilir.
- **Tasarım:** Loopback `GET /relay-network-info` (gerçek IPv4 arayüzü + netmask) ve `POST /relay-discover` (tek geçici UDP soketi, `300..2000ms` zaman aşımı, `NUVIO_DISCOVER_V2` broadcast + unicast yanıt toplama).
- **Akıllı alt ağ taraması (`buildSmartHostList`):** Gerçek CIDR maskesini (`/24`, `/23` vb.) kullanır, TV IP ve gateway'i atlar, üst sınırı `768` hostta tutar, DHCP aralığını ve `ipHistory` (max 5) kayıtlarını öne alır.
- **Karşılıklı DHCP takası:** Layer 1'de iki telefonun IP'leri yer değiştirdiğinde tam taramaya düşmeden `deviceId` eşleşmesi üzerinden güncel IP'leri çapraz günceller.
- **Hazır olmayan telefon blokajı düzeltmesi:** Layer 1'de bir telefon yanıt verip `engineReady: false` döndürdüğünde artık Layer 2 keşfi atlanmaz; yedek hazır telefon bulunur.

---

## 3. Adaptif Akış, Buffer ve Donma Tahmini (Akademik & Sektörel Temel)

BOLA (Spiteri et al.), MPC (Yin et al.) ve EWMA bant genişliği kestirimi fikirleri **ABR kalite merdiveni olmayan tek dosya torrent relay** problemine uyarlandı ([`StreamHealthEngine.kt`](../android/app/src/main/java/com/nuviorelay/core/StreamHealthEngine.kt)):

- **Çift EWMA hız kestirimi:** Hızlı reaksiyon (`α=0.35`) ve yavaş taban (`α=0.10`) swarm hızları ile LAN hız kestirimi (`α=0.25`).
- **MPC alt sınır hızı:** Kısa vadeli dalgalanmalarda iyimserliği kırpmak için hızlı ve yavaş EWMA'nın muhafazakâr bileşimi.
- **Gerçek bitrate talebi:** Öncelik sırası `ebml_duration` (MKV süresi × `1.25x` / 4K+ HDR için `1.35x` tepe çarpanı) → `torrserver_bitrate` → `ewma_lan` → `heuristic`.
- **Kesintisiz Okuyucu Önü Pist (`contiguousRunwaySec`):** Toplam RAM doluluk oranı yanıltıcıdır; örneğin önbellekte 180 MB olsa bile okuyucunun önündeki ilk parça eksikse **head-of-line blocking** oluşur. `parseCacheStat`, `activeReaderPiece` noktasından itibaren ardışık tamamlanmış parçaları yürüyerek gerçek izlenebilir saniyeyi ve `frontierPieceCompletePct` değerini hesaplar.
- **Otomatik profil (`CacheProfile.AUTO`):** Cihazın boş RAM'ine göre `64..384 MB` aralığında, tahmini bitrate ve termal duruma duyarlı (BOLA esinli fayda/bellek dengesi) ayar önerir.

---

## 4. Android 16 / Infinix XOS ve Android 17 Hazırlığı

- **Bağımsız mobil veri koruması:** `ConnectivityManager.registerDefaultNetworkCallback` ile varsayılan ağ değişimleri torrserver istatistik döngüsünden ayrıldı; 4s debounce ile geçici Wi-Fi geçişlerinde yanlış kapanma önlenir.
- **Güç ve kilit hijyeni:** API 33+ üzerinde `NsdManager` ön plan multicast'i yönettiğinden kalıcı `MulticastLock` kaldırıldı. `WifiLock` 3 dk derin boşta kalınca serbest bırakılır.
- **Termal öz-koruma:** `PowerManager.OnThermalStatusChangedListener` (`SEVERE` / `CRITICAL` ve üzeri) bağlantı limitini otomatik kısar (`26` / `20`) ve `AUTO` profilinde RAM tamponunu hafifletir.
- **Android 17 (`ACCESS_LOCAL_NETWORK`):** `LocalNetworkPermissionHelper` yalnızca hem OS hem `targetSdkVersion >= 37` olduğunda yerel ağ izni ister; mevcut sürüm `targetSdk = 36` olduğundan gereksiz manifest/runtime izni eklenmedi. Ayrıca `EPERM` soket hatası teşhis için yakalanır.

---

## 5. Özgün İnovasyonlar

1. **Kesintisiz Parça Pisti + Head-of-Line Tespiti:** `TorrServer CacheStat.Pieces` ve `Readers` yapısından toplam RAM yerine okuyucu önündeki gerçek ardışık saniye hesabını (`contiguousRunwaySec`) ve `headOfLineBlocked` bayrağını üretme.
2. **Sıfır Kesintili `SetSettings` Erteleme:** `MatriX.152` kaynak denetiminde yakalanan "~2s tüm torrentleri düşürme" davranışına karşı `activeStreams > 0` kilidi ve boşta otomatik flush.
3. **Node 4.4.3 ES5 `plugin-http.cjs` UDP v2 Köprüsü:** Ek ikili veya harici sunucu olmadan, eski ve yeni Samsung Tizen TV'lerde talep odaklı `NUVIO_DISCOVER_V2` keşfi.
4. **Sıfır Bulut / Sıfır AI Deterministik Teşhis + Anti-Loop Devre Kesici:** Swarm / LAN / Telefon Termal / Cache HOL / Kodek / AVPlay ayrımı, güven yüzdesi ve `RelaySelfHealer` (90s içinde maks 2 reconnect, 45s failover cooldown) ile sonsuz döngülerin engellenmesi.
5. **Yerel EWMA Cihaz Güvenilirlik Profili (`RelayPerformanceStore`):** Aile Modu'nda çoklu telefon sıralamasını geçmiş oturum performansıyla yerel olarak iyileştirme (maks 16 cihaz, gizli veri yok).
6. **Gerçek Kotlin Gateway ↔ Tizen JS E2E Harness:** Mock HTTP yerine gerçek `RelayGatewayServer`, `DiscoveryBroadcaster` UDP v2 ve fault injection kullanan çapraz yığın doğrulama.

---

## 6. Elenen Fikirler ve Gerekçeleri

| Fikir | Neden Elendi / Ertelendi? |
| --- | --- |
| **`TorrServer` yerine `libtorrent` veya `rqbit` geçişi** | Somut bir hız/kararlılık üstünlüğü ölçülmedi; NDK/Boost/OpenSSL/Cargo çapraz derleme ve 16 KB ELF bakım yükü yüksek. `TorrServer` proxy arkasında izole kaldığı için gelecekte değiştirmek zaten mümkün. |
| **Telefonda FFmpeg video yeniden kodlama (transcoding)** | Infinix/orta-üst segment telefonlarda ağır CPU/pil/termal tüketim, büyük APK boyutu ve ek bağımlılık maliyeti getirir. Bunun yerine EBML ile uyumlu ses izi seçimi + Tizen tarafında mevcut ses dönüştürme desteğinin yüzeye çıkarılması seçildi. |
| **Varsayılan olarak sürekli mDNS / NSD açık tutmak** | Samsung Tizen TV'ler ve bazı modemlerde (TP-Link EX520v gibi) multicast paketleri tutarsız olabiliyor ve `MulticastLock` pil tüketiyor. Bu nedenle talep odaklı `UDP v2` varsayılan, `mDNS/NSD` ise isteğe bağlı (`enableMdnsDiscovery = false`) yapıldı. |
| **Bulut/LLM tabanlı teşhis veya merkezi eşleştirme sunucusu** | Sıfır ek bütçe, gizlilik, bilgisayarsız ve harici sunucusuz çalışma kurallarına aykırı. Deterministik yerel sınıflandırıcı daha hızlı, tekrarlanabilir ve çevrimdışı çalışır. |
| **`protocolVersion` değerini `2`'ye kırarak yükseltmek** | Mevcut v1 istemcileriyle geriye dönük uyumluluğu bozmamak için `protocolVersion = 1` korundu; yeni özellikler eklemeli `apiRevision: 2` ve `capabilities` dizisiyle yayınlandı. |
| **API 36 üzerinde `ACCESS_LOCAL_NETWORK` iznini zorlamak** | Android 17 yerel ağ kısıtı yalnızca `targetSdk >= 37` + Android 17 cihazlarda devreye girer; erken eklemek API 36'da gereksiz karmaşıklık yaratır. |

---

## 7. Dört Boyutlu Kök-Neden Tarafsız Teşhis Çerçevesi

| # | Boyut | Ölçülen Sinyaller | Ayırt Edici Belirti |
| --- | --- | --- | --- |
| **1** | **Torrent Swarm** | `downloadSpeedBps`, `connectedSeeders`, `pendingPeers`, `halfOpenPeers`, `wastedChunkRatio`, `estimatedBitrateMbps` | LAN hız testi yüksekken `downloadSpeedBps < bitrateDemand` ve `contiguousRunwaySec` hızla düşüyor. |
| **2** | **LAN Wi-Fi** | `/api/v1/speedtest/ping` RTT, `/api/v1/speedtest` Mbps, `wifiLinkSpeedMbps`, `wifiFrequencyMhz` | Swarm sağlıklı ve RAM dolu iken LAN hızı bitrate'in altında veya jitter yüksek. |
| **3** | **Kodek / Konteyner** | `AudioCompatAnalyzer`: `HDR10`/`HLG`, `hasFrontCues`, `durationSeconds`, ses/altyazı izleri, `isCommentary` | Görüntü akıcı ama ses yok (`TrueHD`/`DTS`); uyumlu `AC-3`/`E-AC-3`/`AAC` izine geçince düzeliyor. |
| **4** | **AVPlay / Tizen & HOL** | `upstreamWaitAvgMs`, `downstreamWaitAvgMs`, `ttfbMs`, `seekCount`, `abortedStreamCount`, `headOfLineBlocked` | RAM dolu olduğu halde `contiguousAheadBytes == 0` veya seek sonrası uzun TTFB / tekrarlayan iptaller. |

---

## 8. Doğrulanmış Kaynaklar ve Referanslar

- [YouROK/TorrServer (`MatriX.152`)](https://github.com/YouROK/TorrServer/tree/MatriX.152) — GPL-3.0, Go kaynak kodu ve ARM64 sürüm ikilisi
- [NuvioMedia/NuvioTVSmart (`1.8.1`)](https://github.com/NuvioMedia/NuvioTVSmart) — GPL-3.0, temel Samsung Tizen web istemcisi (`b7055e80328d8dab83e146dd1f697e84b248d6e5`)
- [Android Developers — Support 16 KB page sizes](https://developer.android.com/guide/practices/page-sizes)
- [Android Developers — Thermal API (`PowerManager.OnThermalStatusChangedListener`)](https://developer.android.com/reference/android/os/PowerManager.OnThermalStatusChangedListener)
- [Android Developers — ConnectivityManager (`registerDefaultNetworkCallback`)](https://developer.android.com/reference/android/net/ConnectivityManager)
- [Android Developers — Local network permissions](https://developer.android.com/privacy-and-security/local-network-permission)
- [Samsung Developers — Tizen AVPlay API](https://developer.samsung.com/smarttv/develop/api-references/samsung-product-api-references/avplay-api.html)
- [BOLA: Near-Optimal Bitrate Adaptation for Online Videos (Spiteri et al., INFOCOM 2016)](https://ieeexplore.ieee.org/document/7524428)
- [MPC: A Control-Theoretic Approach for Dynamic Adaptive Video Streaming (Yin et al., SIGCOMM 2015)](https://dl.acm.org/doi/10.1145/2785956.2787486)
