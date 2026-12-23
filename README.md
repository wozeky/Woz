# Nuvio Relay

**Android telefondan Samsung Tizen TV'ye yerel ağ (LAN) üzerinden güvenli, yüksek performanslı torrent akış köprüsü.**

*A secure, LAN-only torrent streaming relay bridging Android phones to Samsung Tizen Smart TVs (`NuvioTVSmart`).*

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)

> **Önemli Samsung Tizen İmzalama Uyarısı (Important WGT Signing Notice):**
> Bu depoda / CI çıktılarında üretilen `NuvioTVSmart-NuvioRelay-unsigned.wgt` dosyası **imzasızdır**.
> Samsung Tizen TV'ler (One UI Tizen 10 dahil) **imzasız `.wgt` dosyalarını doğrudan kuramaz.**
> Kurulumdan önce paket, TV'nizin **DUID** değerine bağlı bir **Samsung Author / Distributor sertifikası** ile imzalanmalıdır. Bilgisayarsız (yalnızca telefonla) ve PC ile doğrulanmış imzalama/kurulum adımları ile araç sınırları için [docs/KURULUM_REHBERI.md](docs/KURULUM_REHBERI.md) belgesine bakın.

---

## Genel Bakış (Türkçe)

**Nuvio Relay**, Samsung Tizen TV üzerindeki `NuvioTVSmart` uygulamasının doğrudan P2P/torrent çalıştırma kısıtlarını aşmak için yerel ağdaki (Wi-Fi/LAN) bir Android telefonu (ör. Infinix GT 20 Pro / Android 16) güvenli ve yönetilebilir bir akış rölesi olarak kullanır.

### Öne Çıkan Özellikler
- **İzole ve Güvenli Mimari:** Gömülü `TorrServer MatriX.152` yalnızca `127.0.0.1:8090` (loopback) adresini dinler. LAN'a açık olan tek uç nokta, RFC1918 filtreli ve token doğrulamalı Kotlin proxy sunucusudur (`:8765`).
- **Otomatik Keşif ve Aile Modu:** `lastIp` → `/24` alt ağ taraması → NSD/UDP beacon sırasıyla TV'nin telefondaki röleyi bulmasını sağlar; evdeki birden fazla telefon yedekli şekilde eşleştirilebilir.
- **Eşleştirme ve Yetenek Token'ları:** 6 haneli PIN veya tek dokunuş onay ile 256-bit cihaz token'ı üretilir; medya oynatma yalnızca kısa ömürlü `/stream/{streamToken}/...` URL'leriyle yapılır.
- **Android 16 Uyumlu:** `specialUse` Foreground Service, WakeLock/WiFiLock ve tüm `PT_LOAD` segmentlerinde **16 KB ELF hizalaması** doğrulanmış ARM64 native ikili.
- **Ayrıştırılmış Teşhis:** Donma/takılma ve ses sorunlarını tek bir nedene bağlamak yerine **Torrent swarm**, **LAN Wi-Fi bant genişliği**, **ses/video kodek uyumluluğu** ve **Tizen AVPlay buffering/seek** boyutlarında ayrı ayrı ölçer.
- **Redacted Loglama:** Token, PIN, magnet/infohash ve hassas başlıklar dışa aktarılan teşhis raporlarında maskelenir.

---

## English Summary

**Nuvio Relay** pairs an Android 16 companion app (`android/`) with a modular relay integration inside `NuvioTVSmart` (`tizen/js/core/relay/`).

- **Local-only security boundary:** `TorrServer MatriX.152` binds strictly to `127.0.0.1:8090`. A Kotlin HTTP proxy on port `8765` enforces RFC1918 source filtering, Bearer device authentication, ephemeral stream capability tokens, and redacted logging.
- **Discovery & Family Mode:** Supports automatic LAN discovery (`lastIp` → `/24` subnet scan → NSD/UDP beacon) and multi-phone pairing with failover attempts.
- **Diagnostics:** Provides LAN RTT/throughput testing, Matroska EBML audio metadata probing, and root-cause-neutral metrics across swarm, Wi-Fi, codec, and AVPlay dimensions.
- **Honest WGT disclaimer:** CI and release builds emit `NuvioTVSmart-NuvioRelay-unsigned.wgt`. Samsung Tizen TVs require a DUID-bound Author/Distributor signature before installation.
- **Real-device status:** Hardware-specific checks (Infinix GT 20 Pro XOS power management, Samsung One UI Tizen 10 AVPlay/TrueHD/DTS, TP-Link EX520v Wi-Fi throughput, physical TV DUID signing) are explicitly tracked in [docs/TEST_RESULTS.md](docs/TEST_RESULTS.md).

---

## Sabitlenmiş Upstream Bileşenler (Pinned Upstreams)

| Bileşen | Kaynak | Sürüm / Etiket | Commit / SHA-256 | Lisans |
| --- | --- | --- | --- | --- |
| `NuvioTVSmart` | [NuvioMedia/NuvioTVSmart](https://github.com/NuvioMedia/NuvioTVSmart) | `1.8.1` | Commit `b7055e80328d8dab83e146dd1f697e84b248d6e5` | GPL-3.0 |
| `TorrServer` | [YouROK/TorrServer](https://github.com/YouROK/TorrServer) | `MatriX.152` | Asset `TorrServer-android-arm64`, SHA-256 `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522` | GPL-3.0 |

> `libtorrserver.so` depoda tutulmaz; derleme sırasında `android/scripts/fetch-torrserver.sh` tarafından indirilir, SHA-256 özeti kontrol edilir ve `android/scripts/verify-16kb-elf.py` ile 16 KB ELF hizalaması doğrulanır.

---

## Mimari Özeti (Architecture Overview)

```text
[Samsung Tizen TV: NuvioTVSmart + js/core/relay]
         │
         │  LAN (HTTP :8765, RFC1918 only)
         │  Bearer Token + /stream/{streamToken}/...
         ▼
[Android 16: Nuvio Relay Foreground Service (specialUse)]
  ├── Kotlin Auth & Range Proxy (:8765)
  ├── Discovery (NSD / UDP Beacon) & Pairing (6-digit PIN)
  ├── Speedtest / Diagnostics / Redacted Log Exporter
  └── Embedded TorrServer MatriX.152 (127.0.0.1:8090 loopback-only)
```

---

## Hızlı Derleme (Quick Build)

Tüm yığını tek komutla doğrulayıp derlemek için:

```bash
chmod +x scripts/build-all.sh
./scripts/build-all.sh
```

İsteğe bağlı olarak belirli aşamaları atlayabilirsiniz:

```bash
SKIP_ANDROID=1 ./scripts/build-all.sh   # Yalnızca Tizen lint/test/WGT + E2E
SKIP_TIZEN=1 ./scripts/build-all.sh     # Yalnızca TorrServer + Android APK
```

Üretilen çıktılar ve `SHA256SUMS.txt` dosyası `dist/` dizininde toplanır.

---

## Belgeler (Documentation)

| Belge | Açıklama |
| --- | --- |
| [docs/KURULUM_REHBERI.md](docs/KURULUM_REHBERI.md) | **Türkçe** adım adım kurulum: Android 16/XOS pil ayarları, Samsung Tizen DUID imzalama & bilgisayarsız kurulum, ilk eşleştirme, Aile Modu ve sorun giderme |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Sistem mimarisi, Mermaid akış/sıra diyagramları, güvenlik modeli, Android 16 & Tizen modül yapısı |
| [docs/API_SPEC.md](docs/API_SPEC.md) | REST API v1 ve `/stream/{streamToken}/...` sözleşmesi, başlıklar, durum kodları ve maskeleme kuralları |
| [docs/RESEARCH.md](docs/RESEARCH.md) | Torrent motoru karşılaştırması (`TorrServer`, `libtorrent`, `rqbit`, `EngineFS`, `StremioK`) ve kök-neden tarafsız teşhis çerçevesi |
| [docs/TEST_RESULTS.md](docs/TEST_RESULTS.md) | Test/doğrulama sonuç şablonu ve **Gerçek Cihazda Doğrulanmamış Özellikler** listesi |
| [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) | Sabitlenmiş üçüncü taraf bileşenler ve GPL-3.0 uyumluluk notları |
| [PROGRESS.md](PROGRESS.md) | P0 / P1 / P2 öncelik takip listesi |

---

## Depo Yapısı (Repository Layout)

```text
.
├── .github/workflows/       # android-ci.yml, tizen-ci.yml, release.yml
├── android/                 # Kotlin/Compose Android Relay uygulaması ve 16 KB ELF scriptleri
├── docs/                    # Mimari, araştırma, API, Türkçe kurulum ve test belgeleri
├── scripts/                 # build-all.sh ve E2E test scriptleri
├── tizen/                   # NuvioTVSmart v1.8.1 tabanı ve js/core/relay/ entegrasyonu
├── LICENSE                  # GPL-3.0 lisansı
├── PROGRESS.md
├── README.md
└── THIRD_PARTY_LICENSES.md
```

---

## Lisans (License)

Bu proje **GPL-3.0** ile lisanslanmıştır. Ayrıntılar için [LICENSE](LICENSE) ve [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) dosyalarına bakın.
