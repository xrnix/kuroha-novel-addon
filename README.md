# Kuroha Novel Reader Add-on

Optional downloadable add-on for [Kuroha](https://github.com/xrnix/Kuroha) that adds web novel (LNReader JS plugins) and local EPUB reading without bloating the base manga reader APK.

## Features
- **LNReader JS Plugin Runtime**: QuickJS host with `fetchApi`, Jsoup-backed `cheerio` DOM shims, `dayjs`, and `urlencode`, compatible with LNReader v3 plugin repositories.
- **Local EPUB 2 & EPUB 3 Engine**: Parses `toc.ncx` and `nav.xhtml` (with nested indented ToC), automatic charset detection, lazy chapter loading, cover extraction, and DRM detection.
- **Native Compose Novel Reader**: Character-offset progress tracking (syncs automatically with Kuroha's Google Drive Sync), pinch-to-zoom, customizable typography (font size, line height, paragraph spacing, margins, Serif/Sans/Mono + custom `.ttf`/`.otf` fonts, justify), reading themes (System, Paper, Sepia, Dark, OLED), Bionic Reading, and live in-chapter search with match jumping.

## Installation
Install directly inside Kuroha via **Settings → Add-ons → Download & Install Add-on**. Kuroha verifies the release `checksums.sha256` before loading.
