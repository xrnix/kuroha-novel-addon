# Kuroha Novel Reader Add-on

Optional downloadable add-on for **Kuroha Android** and **Kuroha Desktop** that adds web novel (LNReader v3 JS plugins) and local EPUB 2 & 3 reading without bloating the base manga reader apps.

## Single-Repo Architecture
- **`addon-api/` + `addon/` (Android)**: Dynamic APK loaded by Kuroha Android via **Settings → Add-ons**.
- **`rust-engine/` (Platform-Agnostic Rust + QuickJS + TS/JS)**:
  - `kuroha_novels` library crate + `kuroha-novel-addon` JSON-RPC stdio sidecar binary (~4.7 MB, zero JVM required).
  - Runs standard **LNReader v3** JS plugins via embedded QuickJS (`rquickjs`) with TypeScript-defined shims (`fetchApi`, `cheerio` backed by native Rust `scraper`, `dayjs`, `urlencode`, `@libs/*`).
  - Pure-Rust **EPUB 2 & 3** engine (`toc.ncx`, `nav.xhtml`, nested ToC, cover extraction, DRM detection) and deterministic character-offset HTML block parser.
  - Zero hardcoded novel sites—users add any LNReader v3 `plugins.min.json` repository URL inside Kuroha.

## Release Assets
Each GitHub Release publishes all platform builds plus a unified `checksums.sha256`:
- `kuroha-novel-addon.apk` (Android)
- `kuroha-novel-addon-linux-x86_64` (Linux Desktop)
- `kuroha-novel-addon-windows-x86_64.exe` (Windows Desktop)
- `kuroha-novel-addon-macos-arm64` (macOS Apple Silicon Desktop)
- `checksums.sha256`
