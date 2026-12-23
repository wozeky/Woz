# Nuvio Relay — PROGRESS.md

Son güncelleme: 2026-12-23

## Öncelik Durumu

### P0 — Temel Çalışan Ürün
- [x] Monorepo ve pinned upstream kaynaklar (`NuvioTVSmart v1.8.1` @ `b7055e80328d8dab83e146dd1f697e84b248d6e5`, `TorrServer MatriX.152` SHA-256 doğrulandı)
- [x] Android APK (Kotlin, Jetpack Compose, Material 3, Android 16 / API 36, ARM64, 16 KB ELF uyumlu)
- [x] Gömülü TorrServer (`--ip 127.0.0.1 -p 8090` loopback-only) + LAN-only yetkili Kotlin proxy (`8765`)
- [x] Tek tuşla başlat/durdur, Quick Settings Tile, bildirim kontrolü, ekran kapalı çalışma (`specialUse` FGS + WakeLock + WiFiLock)
- [x] Nuvio Tizen WGT bağımsız modülü (`tizen/js/core/relay/`) ve minimal entegrasyon
- [x] Otomatik keşif (lastIp → `/24` alt ağ taraması → NSD/UDP beacon) ve Aile Modu (çoklu telefon)
- [x] Güvenli eşleştirme (6 haneli PIN / tek dokunuş telefon onayı, 256-bit token, geçici stream token, log redaction)
- [x] HTTP Range (`206 Partial Content`), HEAD, seek, preload streaming
- [x] Temel teşhis ve TXT/JSON log dışa aktarma (redacted)

### P1 — Performans, Teşhis ve Pil Optimizasyonu
- [x] RAM önbellek profilleri (ECO 96MB / BALANCED 192MB / 4K REMUX 384MB / Custom) + Read-Ahead / Preload ayarları
- [x] Telefon ↔ TV LAN hız testi (RTT + Mbps + 4K REMUX hazırlık değerlendirmesi)
- [x] Matroska EBML kodek analizi ve Tizen AVPlay uyumlu ses izi otomatik seçimi
- [x] Ayrıştırılmış donma/kodek uyarıları (Torrent / LAN / Kodek / AVPlay)
- [x] Mobil veri koruması ve Infinix/XOS Android 16 pil yönetimi rehberi
- [x] Kullanılmadığında otomatik kapanma (idle shutdown)
- [x] Türkçe ve İngilizce yerelleştirme, modern antrasit/cyan arayüz

### P2 — Gelişmiş Yetenekler ve Teslimat
- [x] Aktif oynatmada sunucu bağlantısı kesilirse yedek telefona geçerek kaldığı yerden devam etmeyi deneme (failover)
- [x] İsteğe bağlı disk tamponu + önbellek temizleme
- [x] GitHub Actions CI/CD workflow'ları (`android-ci.yml`, `tizen-ci.yml`, `release.yml`)
- [x] Çapraz yığın (Tizen JS ↔ HTTP Range Gateway) E2E test ve açık lisanslı CC0 medya fixture doğrulaması
- [x] Mimari, araştırma, API, Türkçe kurulum rehberi (WGT DUID imzalama notuyla) ve test sonuçları belgeleri
- [x] GitHub Actions CI yeşil: Android CI (`51415886358`, 4m07s) ve Tizen CI (`51415710235`, 3m37s)
- [x] GitHub Release `v1.0.0` yayınlandı (Release workflow [`51416896674`](https://github.com/wozeky/Woz/actions/runs/51416896674) — APK'lar, `NuvioTVSmart-NuvioRelay-unsigned.wgt`, `SHA256SUMS.txt`)
- [ ] İleri aşama (tasarım notu, bu sürümde yok): yalnızca uyumsuz sesin dönüştürülmesi ve otomatik güncelleme kontrolü

## Doğrulama Notu
Otomatik derleme/test sonuçları ve fiziksel cihazda (Infinix GT 20 Pro / Samsung One UI Tizen 10 / TP-Link EX520v) henüz doğrulanmayan özellikler `docs/TEST_RESULTS.md` içinde açıkça listelenmiştir.
