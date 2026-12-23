# Third-Party Licenses & Pinned Upstreams

Nuvio Relay is licensed under **GPL-3.0** (`LICENSE`), complying with the licenses of its pinned upstream components.

## Pinned Upstream Components

| Component | Upstream Repository | Pinned Version / Tag | Exact Commit / Checksum | License | Usage |
| --- | --- | --- | --- | --- | --- |
| NuvioTVSmart | https://github.com/NuvioMedia/NuvioTVSmart | `1.8.1` | Commit `b7055e80328d8dab83e146dd1f697e84b248d6e5` | GPL-3.0 | Base Samsung Tizen web app & AVPlay/EngineFS integration in `tizen/` |
| TorrServer | https://github.com/YouROK/TorrServer | `MatriX.152` | Asset `TorrServer-android-arm64`, SHA-256 `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522` | GPL-3.0 | Embedded ARM64 Android torrent streaming engine (fetched at build time by `android/scripts/fetch-torrserver.sh`) |

## Notable Runtime Libraries (Included via Upstream / Gradle / npm)

- Android: Jetpack Compose, Material 3, AndroidX Core/Lifecycle/Navigation, Kotlin Coroutines (Apache-2.0)
- Tizen: See `tizen/package.json` and `tizen/package-lock.json` (`hls.js`, `dashjs`, `assjs`, `libbitsub`, `pako`, `crypto-js`, `quickjs-emscripten`, `whatwg-fetch`, etc.)

## Source Availability Note

Per GPL-3.0, complete corresponding source code for Nuvio Relay and its modified `tizen/` modules is provided in this repository. The pinned `TorrServer` binary is downloaded unmodified from its official GitHub Release (`YouROK/TorrServer`, tag `MatriX.152`) where its corresponding Go source code is published.
