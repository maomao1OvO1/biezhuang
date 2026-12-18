# biezhuang — 别装

[中文](README.md) | English

Two switches for two ColorOS components: **应用安装器 / Secure app installation** (`com.oplus.appdetail`) and **手机管家 / Phone Manager** (`com.coloros.phonemanager`). Tap once to disable, tap again to restore.

**MIT licensed — all source code lives in this repository.** Read it, audit it, modify it, fork it.

Keywords: OPPO high-risk app block, ColorOS install blocked, disable OPPO appdetail, disable ColorOS phone manager, Shizuku, Android utility, debloat, two switches.

![platform](https://img.shields.io/badge/platform-Android%206.0%2B%20%2F%20ColorOS%2016-lightgrey)
![tested](https://img.shields.io/badge/tested-OPPO%20K13%20Turbo%20Pro-0F8A6A)
![needs](https://img.shields.io/badge/needs-Shizuku-1f6feb)
![license](https://img.shields.io/badge/license-MIT-green)

<p align="center">
  <img src="docs/icon.png" alt="BieZhuang icon: a red cross over OPPO's Secure app installation icon" width="320">
</p>

---

## Why this exists

On an OPPO phone running ColorOS 16, installing a third-party APK often ends on an **“应用安装器” (Secure app installation)** screen headed **高风险应用**:

> 高风险应用损害设备、数据或资产安全，暂时无法安装。
> 此应用经工信部检测存在违规收集个人信息、恶意定向推送信息等行为……

There is no “install anyway” button — only “cancel installation” or “search for related apps”. It is not limited to shady APKs: **developer tools such as Shizuku Next get blocked the same way**. Two system packages are involved:

| Component | Package | What it does |
|---|---|---|
| 应用安装器 (Secure app installation) | `com.oplus.appdetail` | Risk-scan / install-guide screen shown when installing a third-party APK |
| 手机管家 (Phone Manager) | `com.coloros.phonemanager` | ColorOS security scanning, cleanup and system optimisation |

The usual workaround is to disable them temporarily from a computer:

```sh
adb shell pm disable-user --user 0 com.oplus.appdetail
adb shell pm disable-user --user 0 com.coloros.phonemanager
# install what you need, then restore
adb shell pm enable --user 0 com.oplus.appdetail
adb shell pm enable --user 0 com.coloros.phonemanager
```

Doing that from a PC every time is tedious. General-purpose freezing tools (for example Hail or App Freezer) can also do it, but they show you **a long list of apps** and leave it to you to remember which ones are safe to disable. Disabling `com.android.packageinstaller` by mistake can brick the phone.

So 「别装」 was built with two constraints:

- **Exactly two switches**, hard-wired to the two packages above; no free-text package input and no other package is ever touched
- One tap disables, another tap restores; **nothing is uninstalled and no data is deleted**
- Works through [Shizuku](https://shizuku.rikka.app/) (ADB shell identity), **no root**
- Local WebView UI, **no INTERNET permission, no telemetry, no account**
- The icon is OPPO's own “应用安装器” icon with a red cross over it — so on the home screen you immediately know what it governs

> The name 别装 literally means “don't install”. It does not stop you from installing anything: it only gives you a switch for the system's “high-risk” installation gatekeeper and lets you decide when it is off.

## What it does

| You do | Result |
|---|---|
| Open the app | Shows whether each component is 已启用 (enabled), 已停用 (disabled), 未安装 (not present), and whether Shell is online |
| Tap 「应用安装器」 | enabled → `pm disable-user --user 0 com.oplus.appdetail` → shows 已停用; tap again to restore |
| Tap 「手机管家」 | enabled → `pm disable-user --user 0 com.coloros.phonemanager` → shows 已停用; tap again to restore |
| Reboot while disabled | The disabled state **persists** — `disable-user` is stored by Android, it is not a temporary force-stop |
| Phone Manager home icon is missing | The **手机管家** text in the hint is a link to Phone Manager home: `top-right ⋮ → 设置 → 添加桌面图标` |
| Shizuku is not running | Top-right says 「Shell 离线」; the switches cannot operate until Shizuku is started |

Features:

- **Minimal whitelist**: only `com.oplus.appdetail` and `com.coloros.phonemanager`
- **Reversible**: no system packages are removed, no data is deleted; tap back to enable
- **No INTERNET permission**: the UI is loaded from the APK's own assets; only Shizuku receives the commands
- **State comes from Android**: reads `pm list packages` / `pm list packages -d` before and after each switch instead of trusting a cached value
- **Debounced**: every operation is queued on a single worker thread and a `toggling` flag blocks a second tap while one is in flight
- **Errors are visible**: failures are shown as text under the cards

## How it works

### Getting a shell identity

The manifest declares only `moe.shizuku.manager.permission.API_V23` for Shizuku and registers the Shizuku provider. Once Shizuku grants the app permission, `Shizuku.pingBinder()` is true, and the top-right shows **Shell 在线**.

The app uses reflection to call Shizuku's private `newProcess(String[] cmd, String[] env, String cwd)`, starts a child process, reads stdout/stderr, waits using `waitForTimeout` and reads the exit code. Only these commands are ever executed:

```text
sh -c "pm list packages"
sh -c "pm list packages -d"
sh -c "pm disable-user --user 0 com.oplus.appdetail"
sh -c "pm enable --user 0 com.oplus.appdetail"
```

(The same commands are used with `com.coloros.phonemanager`.)

### Reading state

- The package appears in `pm list packages` → `installed = true`
- The package appears in `pm list packages -d` → `disabled = true`

Only the lines for these two packages are parsed; every other line is ignored. State refreshes every 2 seconds and immediately after a switch. If a command fails the error is displayed below the cards.

### Switching

When a card is tapped, the app reads the current state again (so it never issues the opposite command from a stale cache), runs the matching command, then reads state again and verifies the result. A toast reports 「已停用 …」 or 「已恢复 …」.

`pm disable-user --user 0` is not the same as uninstalling:

| Operation | Hidden from current user | Data | How to restore |
|---|---|---|---|
| `pm disable-user --user 0` (what this app uses) | yes | kept | `pm enable --user 0` |
| `pm uninstall --user 0` | yes (uninstalled) | removed | `cmd package install-existing --user 0` / reinstall |

### Why that extra line about the Phone Manager icon?

**ColorOS has no ordinary home-screen icon for Phone Manager.** What looks like its icon is a **pinned shortcut** created by Phone Manager itself (id `com.oplus.phonemanager.pin_shortcut`). Disabling the component can remove that shortcut from the launcher; re-enabling the component does **not** put it back automatically.

The official path is: open 手机管家 → top-right `⋮` → `设置` → `添加手机管家快捷方式` (the item is near the bottom of the settings page; some versions call it “添加手机管家桌面图标”). That is why the UI ends with a hint whose **手机管家** text is clickable: tapping it launches Phone Manager's home with an ordinary system Intent, so you do not have to hunt for it on the home screen.

### UI

The UI is a local WebView page (`assets/index.html`): no framework, no CDN, no remote fonts or images. `WebViewClient.shouldInterceptRequest` maps only the virtual host `appassets.androidplatform.net` to the APK's `assets/`; `shouldOverrideUrlLoading` returns `true` so the WebView cannot navigate to external links. The app has no `INTERNET` permission at all.

## Install

### Normal install

Download `biezhuang-v1.0.0.apk` from [Releases](https://github.com/maomao1OvO1/biezhuang/releases) and copy it to the OPPO phone.

Requirements:

1. **[Shizuku](https://shizuku.rikka.app/)** is installed and its service is running.
2. Open 「别装」 and allow it to use Shell in Shizuku's permission dialog.
3. The top-right must show **Shell 在线** before the switches work.

> Note: this APK is not in OPPO's app store, so the first installation of 「别装」 itself may also be flagged as “high risk” or an unknown source by the same installer. That is exactly why this app exists. Download it only from this repository's Releases and decide for yourself whether you want to disable system components.
>
> If ColorOS blocks the install outright, temporarily use ADB on a computer:
>
> ```sh
> adb shell pm disable-user --user 0 com.oplus.appdetail
> adb install biezhuang-v1.0.0.apk
> adb shell pm enable --user 0 com.oplus.appdetail
> ```
>
> After it is installed, the two switches in the app replace those ADB commands.

### Build from source

Requirements: Windows with Windows PowerShell 5.1+, JDK 17, Android SDK Build-Tools 34 and the `android.jar` from `platforms/android-34`. No Gradle; `libs/` already contains Shizuku API 13.1.5 and its four companion jars plus AndroidX Annotation.

```powershell
# Point this at your own Android toolchain (layout: sdk\, jdk\)
$env:ANDROID_TOOLCHAIN   = 'D:\android-toolchain'
$env:JAVA_HOME           = 'D:\android-toolchain\jdk\jdk-17.0.2'   # optional; defaults to <toolchain>\jdk\jdk-17.0.2
$env:BIEZHUANG_KEYSTORE  = 'D:\keys\my-release.keystore'
$env:BIEZHUANG_KEY_ALIAS = 'myalias'
$env:BIEZHUANG_STOREPASS = 'your-store-password'
$env:BIEZHUANG_KEYPASS   = 'your-key-password'   # optional; defaults to STOREPASS
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

The result is `别装.apk` in the repository root; the script also runs `apksigner verify --print-certs`.

**No signing private key is included in this repository.** `.gitignore` excludes `keystore/`, `build/` and `*.apk`; the published `biezhuang-v1.0.0.apk` is signed with the maintainer's own key. Please do not use that key for your own releases. To check that the source matches what is published, build it yourself and compare code/resources (the signature will differ).

## Usage

1. Make sure Shizuku is running.
2. Open 「别装」. Top-right should say `Shell 在线`; both components should start out as `已启用`.
3. When you need to install an APK that ColorOS blocks:
   - tap **应用安装器** and wait until it says `已停用`;
   - if a block still appears, also disable **手机管家**;
   - install what you need;
   - come back and turn the switches back to `已启用` (strongly recommended).
4. If Phone Manager's home shortcut disappeared: tap **手机管家** in the hint → top-right `⋮` → `设置` → bottom `添加手机管家快捷方式`.

> **Restore both switches after you finish installing.** While they are disabled, ColorOS's security scanning and warnings are off — install only APKs you trust.

## Uninstall / restore

1. Turn both switches back to **已启用**.
2. Uninstall 「别装」 from system settings.

If you already uninstalled the app while a component was disabled, use ADB to restore:

```sh
adb shell pm enable --user 0 com.oplus.appdetail
adb shell pm enable --user 0 com.coloros.phonemanager
```

Uninstalling 「别装」 does **not** automatically re-enable the components; Android stores that state separately.

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| Top-right says 「Shell 离线」 | Shizuku service is not running, or Shizuku is not installed. Open Shizuku first |
| Top-right says 「Shell 待授权 / 未授权」 | Enable 「别装」 in Shizuku's authorised apps, or reopen the app to trigger the permission dialog |
| Stuck on 「检查中…」 | Check the red error text below the cards; tap a switch to request another refresh |
| Still blocked after disabling 应用安装器 | Also disable 手机管家. Our successful Shizuku Next install used both disabled |
| Phone Manager icon disappeared | Expected: it was a pinned shortcut. Re-add it using the hint |
| Still 「已停用」 after a reboot | Normal. `disable-user` persists until you tap it back, reset the phone, or an update resets it |
| 「Shell 离线」 after a reboot | Shizuku needs to be started again; auto-start differs between Shizuku versions |
| Shows 「未安装」 after a system update | The new OS may have changed or removed a package; do not blindly apply other tools |

## Known limitations

- Targets **only the two OPPO / ColorOS package names** above. Other brands normally show 「未安装」. OnePlus / realme international builds and other ColorOS versions are **untested**.
- Tested only on **OPPO K13 Turbo Pro (PLE110, ColorOS 16, Android 16)**. No root is needed or supported.
- Requires a **running** Shizuku service. If Shizuku does not auto-start after a reboot, start it first.
- Disabling `com.oplus.appdetail` removes the “high-risk app” gate, but it is part of ColorOS's installation flow: OPPO's store, app details, or install-guide pages that rely on it may misbehave or fall back to the stock installer. Disabling `com.coloros.phonemanager` disables security scanning, cleaning and optimisation, and may remove its home shortcut (see above).
- **There is no promise of permanently removing security.** System updates, factory resets or future OPPO policy changes can restore the components or break the switches.
- This app only changes enabled state. It cannot recreate a missing launcher shortcut and it never touches files.
- It has no capability for any other package: `toggle(int)` in Java accepts only index 0 or 1.

## Compatibility

- **Test device**: OPPO K13 Turbo Pro 5G (PLE110), ColorOS 16, Android 16, Shizuku 13.6.0.
- **Build targets**: `minSdkVersion 24`, `targetSdkVersion 34`; the commands `pm list packages`, `pm disable-user` and `pm enable` ship with Android.
- **Toolchain**: no Gradle; JDK 17 + Android Build-Tools 34 (`aapt2`, `d8`, `apksigner`) via `build.ps1`.
- Measured on the test device:
  - 应用安装器: `enabled → disabled → enabled` (also verified with `pm list packages -d`)
  - 手机管家: `enabled → disabled → enabled`
  - The app requests no storage permission and never reads or writes user files

## FAQ

**Does it need root?**

No. Only Shizuku, which obtains a shell identity through ADB or wireless debugging. The app never asks for or attempts root.

**Does it use the network or scan my files?**

No. `AndroidManifest.xml` declares only `moe.shizuku.manager.permission.API_V23` — no `INTERNET`, storage, media or accessibility permissions. The UI is bundled in the APK. The only code paths are the four kinds of shell commands above and one Intent that opens Phone Manager's home.

**Why not Xposed or modify the installer?**

Those work too but need more privileges or system modification. `disable-user` is built into Android, reversible and needs no root; a tiny app with only two fixed package names is less likely to hit the wrong thing.

**Is “temporarily disabled” timed? Does it restore itself?**

No. `disable-user` persists across reboots until you tap it back, factory-reset the phone, or an update resets it. “Temporarily” here means reversible, not scheduled.

**What happens to APK installs after disabling 应用安装器?**

You get the stock Android installer instead of OPPO's high-risk block page. In our test, with both components disabled, Shizuku Next (previously blocked by OPPO) installed normally. Whether disabling only 应用安装器 is enough for every package was not separately verified.

**Why also disable 手机管家?**

Some installation blocking is handled by Phone Manager. When we tested Shizuku Next, both were disabled; the effect of disabling only 应用安装器 was not verified for every package. Try one first and disable the second only if the block remains.

**Why did Phone Manager's home icon disappear?**

The icon is a pinned shortcut, not a fixed launcher item. Disabling the component can remove it and re-enabling does not re-add it. Open 手机管家 → top-right `⋮` → `设置` → bottom `添加手机管家快捷方式`. This is the hint at the bottom of the app's UI.

**What does tapping 手机管家 in the hint do?**

It opens Phone Manager's home with an ordinary system Intent. No extra permission is requested, and it does not tap anything for you; adding the icon is still your choice. In our test it opened the Phone Manager dashboard.

**Can it disable or delete something else by accident?**

No. Package names are hard-coded in the `PACKAGES` array in Java and the bridge only accepts `toggle(0)` or `toggle(1)`; out-of-range indices return immediately. There is no package text field and no “select all”.

**Why does the icon look like OPPO's installer with a red cross?**

So you can recognise what it controls at a glance. It is based on the icon of `com.oplus.appdetail` on the test device and modified for identification only; it is not official OPPO software. OPPO and ColorOS are trademarks of their respective owners. If you publish a fork, please use your own icon.

**How is this different from Hail or App Freezer?**

They are good general-purpose tools that can freeze/disable many apps. This project deliberately does **two fixed switches only**: small, auditable and with no room for mis-taps. Use a general tool for general needs.

**Why no Gradle?**

The app is one Activity plus one local HTML file, with only the bundled Shizuku/AndroidX jars. One PowerShell script calling aapt2, d8 and apksigner is enough; it keeps the repo small and transparent. You can still open `app/src/main` in Android Studio if you wire up a Gradle project.

**How can I verify the APK?**

The release page includes the APK's SHA-256. Clone the repo and build it yourself to compare code/resources. The release APK is signed with the maintainer's private key (not published), so matching the certificate alone is not a proof; a matching SHA-256 simply means you have the same release file.

**Is it safe?**

Source and permissions are public, and it has no network access or background service. Functionally, however, it disables the system install gatekeeper and Phone Manager scanning — that is a real risk. Install only APKs you trust and restore the switches afterwards.

## Quick reference

| Need | How | Why |
|---|---|---|
| Know if a package is enabled | `pm list packages` + `pm list packages -d` | Real system state, not a cache |
| Disable / restore | `pm disable-user --user 0` / `pm enable --user 0` | Reversible, keeps data, no root |
| Avoid double-taps reversing twice | single-thread `ExecutorService` + `toggling` flag | Taps queue; card is blocked while switching |
| Execute shell | Shizuku's `newProcess` (reflection) | Borrow Shizuku only, no root |
| Restore Phone Manager shortcut | hint's `手机管家` → `⋮ → 设置 → 添加桌面图标` | Its icon is a pinned shortcut |
| No network guarantee | no `INTERNET` in manifest; local WebView | no network permission or CDN |

## License

MIT License © 2026 maomao1OvO1. Full text in [LICENSE](LICENSE).

Third-party components: Shizuku-API 13.1.5 (MIT, © 2021 RikkaW, `libs/Shizuku-API-LICENSE.txt`); AndroidX Annotation 1.3.0 (Apache-2.0). See [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

Special thanks to RikkaW for [Shizuku](https://github.com/RikkaApps/Shizuku).
