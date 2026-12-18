# Changelog

## v1.0.0 — 2026-12-19

First public release.

- Two large switches, hard-wired to `com.oplus.appdetail` and `com.coloros.phonemanager`
- Tap once to `pm disable-user --user 0`, tap again to `pm enable --user 0`
- State read back from `pm list packages` / `pm list packages -d`; errors shown in the UI
- Runs through Shizuku only; no root, no INTERNET, no storage permissions
- Recovery hint for the Phone Manager pinned shortcut, with a clickable **手机管家** link
- Red-cross OPPO “应用安装器” icon; local WebView UI; Windows build script (no Gradle)
- Tested on OPPO K13 Turbo Pro (PLE110), ColorOS 16 / Android 16
