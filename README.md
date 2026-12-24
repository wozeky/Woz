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

### Öne Çıkan Özellikler (`v2.0.0`)
- **İzole ve Güvenli Mimari:** Gömülü `TorrServer MatriX.152` yalnızca `127.0.0.1:8090` (loopback) adresini dinler. LAN'a açık olan tek uç nokta, RFC1918 filtreli, sınırlı çift thread pool (`503 Retry-After: 1`) ve token doğrulamalı Kotlin proxy sunucusudur (`:8765`).
- **LAN Discovery 2.0:** Talep odaklı `UDP v2` (`NUVIO_DISCOVER_V2`, Tizen ES5 `plugin-http.cjs` köprüsü), gerçek CIDR alt ağ maskeli akıllı tarama, karşılıklı DHCP IP takası kurtarması, erken sonuç gösterimi ve hazır olmayan telefonların keşfi bloklamaması.
- **Akıllı Çoklu Telefon (Aile Modu):** Sağlık, termal durum, pil, yük, öncelik ve yerel EWMA güvenilirlik profiliyle otomatik seçim, prepare-failure cascade, 2-probe hysteresis, warm standby ve `sessionId` bazlı çoklu TV oturum izolasyonu.
- **Akıllı Tampon & `AUTO` Profil:** Dual-EWMA + MPC hız tahmini, kesintisiz okuyucu önü buffer pisti (`contiguousRunwaySec`), başlık engelleme (head-of-line) tespiti ve aktif oynatma sırasında kesintisiz ertelenen `SetSettings`.
- **Otomatik Teşhis & Kendini Onarma:** Bulut/AI gerektirmeyen deterministik yerel kök-neden sınıflandırıcısı (Torrent / LAN / Termal / Cache HOL / Kodek / AVPlay), `RelaySelfHealer` devre kesicisi ve tek dokunuşla bağlantı testi.
- **Android 16 & Güvenlik:** 16 KB ELF hizalamalı ARM64 ikili, API 33+ kilit hijyeni, diskte düz metin token tutmama, minimal `/ping`, IP başına pairing rate limit (`429`), passkey/`tr=` redaksiyonu ve Android 17 `ACCESS_LOCAL_NETWORK` hazırlığı.

---

## English Summary

**Nuvio Relay v2.0.0** pairs an Android 16 companion app (`android/`, `versionCode 200`) with a modular relay integration inside `NuvioTVSmart` (`tizen/`, `2.0.0`).

- **Discovery 2.0 & Multi-Phone:** Demand-driven UDP v2 responder bridged through ES5/Node 4.4.3 `plugin-http.cjs`, CIDR-aware smart scan, mutual DHCP IP swap recovery, `RelayPerformanceStore` EWMA ranking, prepare-failure cascade, 2-probe failover hysteresis, and multi-TV `sessionId` isolation.
- **Smart Buffering & Diagnostics:** `StreamHealthEngine` (dual-EWMA, MPC, contiguous ahead-of-reader runway, stall prediction, BOLA-inspired `AUTO` profile), deferred TorrServer `SetSettings` when `activeStreams > 0`, `RelaySelfHealer` circuit breaker, and EBML duration/front-Cues/HDR10/HLG/commentary-skip probing.
- **Security & Backpressure:** Bounded control/stream pools (`503 Retry-After: 1`), no plaintext device tokens at rest, minimal unauth `/api/v1/ping` (`protocolVersion: 1`, `apiRevision: 2`), `5/min/IP` pair rate limit (`429`), body-aware timeouts, and tracker/passkey redaction.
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
