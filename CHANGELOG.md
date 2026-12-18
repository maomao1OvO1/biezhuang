# Changelog

## Unreleased (docs)

- README hero image: replaced the phone screenshot with the red-cross app icon
- Expanded the README warnings (Chinese + English), added red GitHub `CAUTION` alerts and a red warning badge
- Added explicit warnings about not touching `com.android.packageinstaller`, not using it on devices you do not own, not leaving it disabled, and liability
- Added a dedicated notice requiring AI agents, scripts and other tools acting on someone's behalf to explain the full situation and risks to the user they serve before acting
- Strengthened the AI-agent notice: moved it to the very top of both READMEs, required a plain-language explanation with six specific disclosure points and explicit user consent before any action, and stated that “I don't understand / just install it” is not consent
- Moved the human-facing “read before use” warning above the AI notice and added a plain-language summary for human readers
- Added a mandatory consent phrase: an AI or tool may proceed only after the user personally replies 「我理解这些风险，同意继续」 (or the complete equivalent in their language); “OK / 可以 / 直接装 / 我看不懂” do not count
- Added `AGENTS.md` with the same consent gate so coding agents detect the rules automatically
- Added an icon / trademark disclaimer to both READMEs and documented the OPPO-derived launcher icon as outside the MIT licence in `THIRD-PARTY-NOTICES.md` (the standard `LICENSE` text was left untouched so GitHub still detects MIT)
- Added a curated "Similar projects" section with clickable links to Hail, Canta, Freezer, amber, App Manager, UAD-ng, OShin, InstallerX and others

## v1.0.0 — 2026-12-19

First public release.

- Two large switches, hard-wired to `com.oplus.appdetail` and `com.coloros.phonemanager`
- Tap once to `pm disable-user --user 0`, tap again to `pm enable --user 0`
- State read back from `pm list packages` / `pm list packages -d`; errors shown in the UI
- Runs through Shizuku only; no root, no INTERNET, no storage permissions
- Recovery hint for the Phone Manager pinned shortcut, with a clickable **手机管家** link
- Red-cross OPPO “应用安装器” icon; local WebView UI; Windows build script (no Gradle)
- Tested on OPPO K13 Turbo Pro (PLE110), ColorOS 16 / Android 16
