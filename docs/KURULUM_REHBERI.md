# Nuvio Relay — Kurulum ve Kullanım Rehberi

Son güncelleme: 2026-12-24 (`v2.0.0`)

Bu rehber, **Infinix GT 20 Pro (Android 16 / XOS)** telefonunuz ve **Samsung One UI Tizen 10** TV'niz (ör. **TP-Link EX520v** modem/router üzerinden aynı yerel ağda) için adım adım kurulum, imzalama, eşleştirme ve sorun giderme adımlarını içerir.

> **Önemli Gerçeklik ve Doğrulama Notu:** Fiziksel cihazlarda (Infinix GT 20 Pro XOS pil yönetimi, Samsung One UI Tizen 10 AVPlay/TrueHD/DTS, TP-Link EX520v Wi-Fi hızı ve fiziksel TV WGT kurulumu) henüz doğrulanmamış maddeler [TEST_RESULTS.md](TEST_RESULTS.md) belgesinde açıkça listelenmiştir.

---

## 1. Android Telefon Kurulumu (Infinix GT 20 Pro / Android 16 / XOS)

### 1.1 APK İndirme ve Kurulum
1. GitHub Releases sayfasından en güncel **Nuvio Relay v2.0.0** Android APK dosyasını (`*.apk`) indirin.
   - Bu sürüm yalnızca `arm64-v8a` mimarisini hedefler ve Android 16 **16 KB ELF** sayfa hizalaması doğrulanmış olarak paketlenir.
2. İsteğe bağlı: Aynı sürümdeki `SHA256SUMS.txt` dosyası ile APK özetini doğrulayın.
3. Dosya yöneticisinden APK'yı açın; gerekirse **"Bilinmeyen uygulamalardan yükle"** iznini verin ve kurun.
   - *Not:* CI/Release üzerinde imza anahtarı (keystore) tanımlanmadıysa release APK test amaçlı debug imzasıyla (fallback) oluşturulabilir.

### 1.2 XOS / Android 16 Pil ve Arka Plan Ayarları (Kritik)
Infinix XOS arayüzü, ekran kapandıktan sonra arka plan servislerini agresif şekilde sonlandırabilir. Film sırasında bağlantının kopmaması için kurulumdan sonra şu ayarları yapın:

1. **Pil Optimizasyonunu Kapatın:**
   - *Ayarlar → Uygulamalar → Nuvio Relay → Pil → Kısıtlama yok (Unrestricted)*.
2. **Otomatik Başlatma İzni:**
   - *Telefon Yöneticisi (Phone Master) / Ayarlar → Uygulama yönetimi → Otomatik başlatma → Nuvio Relay → Açık*.
3. **Arka Plan Uygulama Kilidi:**
   - Son uygulamalar (Recent Apps) ekranını açın, Nuvio Relay kartını aşağı çekerek veya menüsünden **Kilitle (Lock)** simgesini etkinleştirin.
4. **Bildirim İzni:**
   - Android 16 `specialUse` Foreground Service kontrol bildirimi (Başlat / Durdur / Durum) ve **Hızlı Ayarlar (Quick Settings) Tile** için bildirim iznini onaylayın.
5. **Mobil Veri Koruması:**
   - Uygulama içindeki mobil veri koruması açık kalsın; bu sayede Wi-Fi kesilirse (`registerDefaultNetworkCallback` + 4s debounce) torrent trafiğinin mobil internet paketinizi tüketmesi engellenir.

### 1.3 Önerilen Önbellek Profili ve v2.0.0 Özellikleri
- **AUTO (Yeni kurulumlarda varsayılan):** Telefonun boş RAM miktarına (`64..384 MB`), tahmini bitrate ihtiyacına ve termal duruma göre önbellek ve bağlantı limitini otomatik ayarlar. Mevcut kayıtlı profiliniz varsa korunur.
- **ECO (96 MB):** Daha düşük RAM kullanımı, 1080p ve orta bitrate 4K akışlar.
- **BALANCED (192 MB):** Günlük kullanım için dengeli sabit profil.
- **4K REMUX (384 MB):** Yüksek bitrate 4K REMUX denemeleri için daha geniş RAM tamponu (telefonun boş RAM miktarına göre kullanın).
- **Custom:** Read-ahead ve preload ayarlarını manuel belirlemek için.
- **Termal Koruma:** Açık olduğunda telefon `SEVERE`/`CRITICAL` sıcaklığa ulaşırsa bağlantı limitleri otomatik kısılır.
- **mDNS/NSD Keşfi:** Varsayılan kapalıdır; talep odaklı `UDP v2` keşfi (`NUVIO_DISCOVER_V2`) pil tasarrufu sağlar. İhtiyaç halinde Profiller ekranından açılabilir.
- **Tek Dokunuşla Bağlantı Testi:** TV tarafındaki Relay ayarlarından hızlı bağlantı, hız ve sağlık kontrolü çalıştırılabilir.

---

## 2. Samsung One UI Tizen 10 — WGT İmzalama ve Kurulum (Dürüst ve Doğrulanmış)

> **DİKKAT — İmzasız `.wgt` Doğrudan Kurulamaz:**
> Bu deponun CI/Release çıktısı olan **`NuvioTVSmart-NuvioRelay-unsigned.wgt`** dosyası **imzasızdır**.
> **Samsung Tizen TV'ler (One UI Tizen 10 dahil) imzasız `.wgt` dosyalarını doğrudan kabul etmez ve kurulumu reddeder.**
> Kurulumdan önce `.wgt` paketinin, TV'nizin benzersiz **DUID** değerine bağlı bir **Samsung Author ve Distributor sertifikası** ile imzalanması zorunludur.

### 2.1 TV'de Geliştirici Modunu (Developer Mode) Açma
Tüm kurulum yöntemleri için önce TV'de Geliştirici Modu'nu etkinleştirin:

1. Telefon ve Samsung TV'nin **aynı Wi-Fi/LAN ağında** (TP-Link EX520v) olduğundan emin olun.
2. Telefonun yerel IP adresini not alın (*Ayarlar → Wi-Fi → Bağlı ağ → IP adresi*, ör. `192.168.1.42`).
3. TV kumandasından **Smart Hub → Uygulamalar (Apps)** panelini açın ve *Uygulama Ayarları* ekranına gidin.
4. Kumandadan (veya ekran tuş takımından) **`12345`** tuşlayın.
5. Açılan pencerede **Developer Mode → Açık (On)** yapın.
6. **Host PC IP** alanına:
   - **Bilgisayarsız (telefonla) kurulum yapacaksanız:** **telefonun IP adresini** girin.
   - **Bilgisayar (Tizen Studio/CLI) ile kurulum yapacaksanız:** **bilgisayarın IP adresini** girin.
7. TV'yi **tamamen yeniden başlatın** (fişi çekip 10 saniye beklemek veya kumanda güç tuşuna Samsung logosu görünene kadar basılı tutmak).

### 2.2 Bilgisayarsız (Yalnızca Android Telefonla) İmzalama ve Kurulum Seçenekleri

Aşağıdaki araçlar 2026 itibarıyla doğrulanan topluluk/upstream seçenekleridir. Her birinin **kendi sınırlarını** dikkatlice okuyun:

| Araç | Özel `NuvioTVSmart-NuvioRelay-unsigned.wgt` İmzalayabilir mi? | Gereksinimler | Bilinen Sınırlar / Dürüst Not |
| --- | --- | --- | --- |
| **`Apps2Samsung` (Android APK)**<br/>[github.com/Apps2Samsung/Apps2Samsung](https://github.com/Apps2Samsung/Apps2Samsung) | **Evet** — yerel/özel `.wgt` dosyalarını seçip imzalama ve yükleme destekler | Android telefon, TV Developer Mode (`Host PC IP` = telefon IP), Samsung hesabı (veya v3.2+ sürümlerindeki Tizen SDK sertifika modu) | **One UI Tizen 10** uyumluluğu TV firmware'ine ve Samsung sertifika/DUID politikasına bağlıdır; fiziksel TV'de test edilmesi gerekir. `Apps2Samsung` v3.2+ sürümlerindeki Tizen SDK sertifikası her yeni Samsung TV firmware'inde kabul edilmeyebilir — en güvenilir yol Samsung hesabıyla DUID bağlı sertifika üretmektir. |
| **`NuvioTVSmart-Installer` (Resmi Android APK)**<br/>[github.com/NuvioMedia/NuvioTVSmart-Installer](https://github.com/NuvioMedia/NuvioTVSmart-Installer) | **Varsayılan olarak Hayır** (resmi upstream release'i indirir) | Android telefon, TV Developer Mode (`Host PC IP` = telefon IP) | `installer.config.json` dosyası üzerinden **resmi `NuvioMedia/NuvioTVSmart`** sürümlerini kurmak için tasarlanmıştır. **Bu deponun (Nuvio Relay) özel imzasız `.wgt` dosyasını varsayılan ayarla otomatik indirmez.** |
| **`nuvio-smart-tv-installer` (Topluluk Android Aracı)**<br/>[github.com/pratyush997/nuvio-smart-tv-installer](https://github.com/pratyush997/nuvio-smart-tv-installer) · [zprat.github.io/nuvio-smart-tv-installer](https://zprat.github.io/nuvio-smart-tv-installer/) | **Resmi NuvioTVSmart odaklı** (özel `.wgt` desteği sürüm bazlı değişebilir) | Android telefon, TV Developer Mode (`Host PC IP` = telefon IP) | Bilgisayarsız kurulum için geliştirilmiş topluluk uygulamasıdır; ancak Nuvio Relay entegreli özel `.wgt` dosyasını yüklemek için yukarıdaki `Apps2Samsung` veya PC Tizen CLI daha öngörülebilirdir. |

#### `Apps2Samsung` Android APK ile Adım Adım (Bilgisayarsız Önerilen Yol)
1. [Apps2Samsung Releases](https://github.com/Apps2Samsung/Apps2Samsung/releases) sayfasından güncel `Apps2Samsung-*-android.apk` dosyasını telefona indirip kurun.
2. Nuvio Relay sürümünden indirdiğiniz **`NuvioTVSmart-NuvioRelay-unsigned.wgt`** dosyasını telefonunuzun depolama alanına kaydedin.
3. TV'de Developer Mode'un açık ve **Host PC IP = telefon IP** olduğundan emin olun.
4. `Apps2Samsung` uygulamasını açın → ağı tarayın (veya TV IP adresini manuel girin).
5. Samsung hesabınızla giriş yaparak TV'nizin **DUID** değerine bağlı sertifika profilini oluşturun (v3.2+ Tizen SDK sertifika seçeneği çalışmazsa Samsung hesabı sertifikasını kullanın).
6. Kendi dosyanızı seçin (`NuvioTVSmart-NuvioRelay-unsigned.wgt`) → **İmzala ve Kur** seçeneğini çalıştırın.
7. Kurulum tamamlanınca TV'de *Uygulamalar* bölümünde Nuvio uygulamasını açın.

### 2.3 Bilgisayar ile Resmi Yöntem (Tizen Studio / Tizen CLI)
Eğer bir bilgisayara erişiminiz varsa resmi ve en şeffaf yöntem budur:

1. **Tizen Studio** ve **Samsung Certificate Extension** bileşenini kurun.
2. TV'de Developer Mode → `Host PC IP` = bilgisayar IP → TV'yi yeniden başlatın.
3. TV'ye bağlanın:
   ```bash
   sdb connect <TV_IP>:26101
   ```
4. **Certificate Manager** içinde Samsung hesabıyla **Author** + TV DUID'nizi içeren **Distributor** sertifikalı yeni bir profil oluşturun (ör. `MyTVProfile`).
5. **Device Manager**'da TV'ye sağ tıklayıp **"Permit to install applications"** seçeneğini çalıştırın.
6. İndirdiğiniz `NuvioTVSmart-NuvioRelay-unsigned.wgt` içeriğini bir klasöre açıp profilinizle imzalayarak paketleyin ve kurun:
   ```bash
   unzip NuvioTVSmart-NuvioRelay-unsigned.wgt -d ./nuvio-wgt
   tizen package -t wgt -s MyTVProfile -- ./nuvio-wgt
   tizen install -n <OLUSAN_IMZALI_WGT>.wgt -s <TV_IP>:26101 -- ./nuvio-wgt
   ```

---

## 3. İlk Eşleştirme ve Aile Modu (Sıfır Manuel IP)

### 3.1 İlk Eşleştirme (6 Haneli PIN / Tek Dokunuş Onay)
1. Android telefonda **Nuvio Relay** uygulamasını açın ve **Başlat** tuşuna basın.
2. TV'de Nuvio uygulamasını açıp **Nuvio Relay** ayarlarına girin.
3. TV otomatik olarak telefonu şu sırayla arar:
   - Son bilinen IP (`lastIp`)
   - Yerel `/24` alt ağ taraması
   - NSD / UDP keşif yayını
4. Telefon bulunduğunda eşleştirme isteği başlatılır:
   - Ekranda **6 haneli PIN** görünür (veya telefonda **Tek Dokunuş Onay** bildirimi çıkar).
5. Telefonda isteği onaylayın. TV 256-bit cihaz anahtarını (`deviceToken`) saklar; bundan sonraki açılışlarda tekrar PIN veya manuel IP girmeniz gerekmez.

### 3.2 Aile Modu (İki veya Daha Fazla Telefon)
Evdeki ikinci bir telefonu (yedek röle olarak) aynı TV ile bir kez eşleştirdiğinizde:
- TV her iki telefonu da kayıtlı röle listesinde tutar.
- Birinci telefon kapalıysa, evde değilse veya bağlantısı kesilirse TV otomatik olarak ikinci telefonu arar ve kullanır.
- Aktif oynatma sırasında ana telefon koparsa, yedek telefon üzerinden kaldığı saniyeden devam etmeyi (failover) dener.
- Bu kurulum sonrasında günlük kullanımda **manuel IP, QR kod veya harici araçlara** ihtiyaç kalmaz.

---

## 4. Sorun Giderme (4 Boyutu Ayrı Ayrı Test Etme)

Bir 4K REMUX dosyasında donma, takılma veya ses çıkmama durumu tek bir nedenden kaynaklanmayabilir. Aşağıdaki sırayı izleyerek sorunu **kendi başına** izole edin:

### 4.1 LAN (Telefon ↔ TV Wi-Fi) Hızını Test Edin
- TV'deki Nuvio Relay teşhis ekranından **LAN Hız Testi**'ni (`GET /api/v1/speedtest/ping` ve `/api/v1/speedtest`) çalıştırın.
- Bu test torrentten **bağımsızdır**, doğrudan telefondaki RAM'den TV'ye gönderim hızını ölçer.
- **Sonuç düşükse (< 60 Mbps veya yüksek RTT/jitter):**
  - Telefon ve TV'nin TP-Link EX520v üzerinde **5 GHz** bandında olduğundan (veya TV'nin kablolu Ethernet'e bağlı olduğundan) emin olun.
  - Router üzerinde *Wi-Fi Client Isolation (AP Isolation)* kapalı olmalıdır.
  - Telefon güç tasarrufu / ekran kapalı Wi-Fi kısıtlamalarını kontrol edin.

### 4.2 Ses Kodeğini Kontrol Edin (Ses Yok / Sessiz Başlama)
- Oynatma sırasında veya öncesinde **Media Probe** bilgisine bakın (`POST /api/v1/media/probe`).
- 64 GB 4K REMUX dosyaları çoğu zaman **Dolby TrueHD** veya **DTS-HD MA** varsayılan ses iziyle gelir; Samsung Tizen AVPlay bu kodekleri doğrudan desteklemeyebilir veya sessiz geçebilir.
- **Çözüm:** Medya dosyasında varsa **AC-3 (Dolby Digital)**, **E-AC-3 (Dolby Digital Plus)** veya **AAC** ses izini seçin. (Bu sürümde canlı ses dönüştürme/transcoding yoktur.)

### 4.3 Torrent Swarm Hızını Kontrol Edin
- Telefondaki veya TV'deki istatistik ekranından **aktif peer / seeder sayısı**, **indirme hızı (Mbps)** ve **önbellek doluluk oranını** inceleyin.
- **0 seed**, dalgalı peer yükleme hızı veya ~20 Mbps indirme hızı, 45–90+ Mbps bitrate isteyen 64 GB REMUX için yetersiz kalabilir; aynı koşulda 20–30 GB 4K dosyalar daha akıcı oynayabilir.
- **Çözüm:** Daha fazla seeder içeren bir kaynak seçin veya daha düşük bitrate'li bir 4K sürüm deneyin.

### 4.4 Tizen AVPlay Donma / Seek Davranışını İnceleyin
- Hem LAN hız testi hem torrent hızı yüksekse ve uyumlu ses izi seçili olduğu halde takılma devam ediyorsa, TV'deki **Teşhis Logunu** (telefondaki redacted TXT/JSON dışa aktarma ile birlikte) inceleyin.
- İleri/geri sarma (seek) sonrası tekrarlanan HTTP Range iptalleri veya yüksek TTFB değerleri AVPlay tamponlama/demux davranışına işaret edebilir.

> **Güvenli Log Paylaşımı:** Dışa aktarılan `.txt` / `.json` teşhis raporlarında token'lar, PIN kodları ve hassas magnet parametreleri otomatik olarak maskelenir (`[REDACTED]`).
