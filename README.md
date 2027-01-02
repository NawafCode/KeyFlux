# KeyFlux

KeyFlux is a lean, modern libxposed (API 102) module for customizing Google Keyboard (Gboard), with automatic and on-demand hot-reload support.

It exposes selected hidden or experimental Gboard feature flags, expands clipboard history and retention, adds privacy and typing tools, and manages all settings through a standalone `SettingsActivity` backed by libxposed Remote Preferences.

## Features

* **Feature Flags**
  * Toggles for selected Gboard flags: Smart Compose / inline suggestions, grammar checker, multilingual typing, floating & split keyboard, Emoji Kitchen, proactive Emoji Kitchen, access-point redesign, metered downloads, TFLite engine, and the fast-access bar.
  * On first load of each Gboard build, KeyFlux runs one DexKit scan (cached per Gboard and module version) to verify flag presence; toggles whose flags are gone from that build are automatically disabled in settings.

* **Privacy & Offline**
  * **Disable personalized learning** — sets `IME_FLAG_NO_PERSONALIZED_LEARNING` on input fields so Gboard does not learn from or store what you type in them. Because Gboard disables microphone voice dictation when this flag is set, prefer Per-App Profiles if you use voice typing.
  * **Privacy & analytics flags** — forces telemetry and training-cache flags off and privacy flags on.
  * **Block telemetry (Clearcut)** — drops Gboard's Clearcut logging calls at runtime before they leave the process.
  * **Airplane mode** — blocks outbound `URL`, `Socket`, `SocketChannel`, and Cronet (`newUrlRequestBuilder` / `newBidirectionalStreamBuilder` / `openConnection`) traffic inside the keyboard process while leaving loopback open. Voice typing requires on-device models.

* **Clipboard & Paste**
  * Configurable history size (1–1000) and retention period (enter `0` days for forever).
  * **Clipboard protection** — blocks passwords, card-like numbers, and OTP-like text from being read or stored inside the keyboard process (including `SemClipboardManager` on Samsung ROMs) without triggering Android 12+ clipboard access toast spam.
  * **Paste sanitizer** — strips tracking parameters (`utm_*`, `fbclid`, `gclid`, etc.), shortens Amazon links to `/dp/ASIN`, and collapses extra whitespace while preserving multiline indentation.

* **Typing & Productivity**
  * **Text macros** — expands built-in `;dt`, `;dtt`, `;time`, `;clip`, `.date`, and custom `;name` macros managed from the built-in Macro Manager dialog.
  * **Undo / Redo** — type `;undo` or `;redo` followed by a space to revert or replay recent commits and deletes.
  * **Per-app profiles** — override live KeyFlux behaviors (incognito, clipboard protection, paste sanitizer, macros, undo/redo, `.date`) and Gboard flags per app, with a picker for the last focused app, already-profiled apps, or all installed apps.

* **AMOLED theme**
  * Deepens known dark surface colors (including `ColorStateList` selectors) and system colors to pure black while dark mode is active. Matching uses color values rather than resource names, so it survives obfuscated builds.

* **Settings, Hot Reload & Diagnostics**
  * **Standalone settings screen** — opened from your Xposed manager's module settings action or the **Additional settings** row in Android App Info (no launcher icon). Settings sync unidirectionally to Gboard through libxposed API 102 `RemotePreferences` with zero exported content providers and automatic one-time migration from v1.1.3. The screen follows the system light/dark mode, uses dynamic colors on Android 12+, and has a search field to filter settings.
  * **Instant Hot Reload** — reload KeyFlux inside the running Gboard process directly from settings via `XposedService#hotReloadModule`, without force stopping the keyboard.
  * **Feature status report** — queries live hook health from Gboard over a signature-protected read-only broadcast and displays each feature's actual runtime state (works, works partially, off, missing in this build, or broken hook) plus reach caveats.
  * **Hook health diagnostics** — for each hook, shows whether it is installed, how it was found, and how often it ran and took effect, with a button to copy the report.
  * **Supported versions & update check** — shows measured Gboard builds, checks `NawafCode/KeyFlux` releases on GitHub via conditional ETag requests, and opens the releases page in your browser when tapped.
  * **9 languages** — localized via standard Android `res/values*/strings.xml` (English, Arabic, Persian, Urdu, Spanish, French, German, Russian, Turkish).

## What KeyFlux does NOT do

* It does **not** inject UI rows into Gboard's internal settings screen or export any `ContentProvider`.
* It does **not** download or install APKs in-app (no `REQUEST_INSTALL_PACKAGES` permission); update taps open GitHub Releases in your browser.
* It does **not** include an AI assistant.
* It does **not** encrypt preferences. Values are stored as plain text in libxposed Remote Preferences.
* Clipboard protection covers the keyboard process only — other apps reading the system clipboard directly are outside the keyboard's process.
* It does **not** force a real Gboard incognito session; "Disable personalized learning" applies `IME_FLAG_NO_PERSONALIZED_LEARNING`.

## Compatibility

Compatibility varies by Android version, ROM, keyboard version, and hook framework.

| Component | Notes |
|---|---|
| Target app | Google Gboard (`com.google.android.inputmethod.latin`, static scope) |
| Hook frameworks | libxposed API 102 required ([Vector](https://github.com/JingMatrix/Vector) 2.2+ or any API 102 framework with `XposedService` remote preferences & `autoHotReload`) |
| Architecture | `arm64-v8a`, `armeabi-v7a` |
| Android versions | 8.0 (API 26) and newer |
| Gboard versions | Measured on `18.6.8.1002251336`, `18.6.9.1002251336`, `18.6.10.1002251336`, `18.8.3.1022711984`, and `18.8.4.1022711984` (release and lite); other versions run on live DexKit scanning and disable missing toggles instead of crashing |

* Some Gboard flags are controlled remotely by Google and may not activate even when forced locally.
* On Samsung ROMs running Gboard, Samsung clipboard reads (`SemClipboardManager`) are hooked alongside the AOSP manager; other OEM clipboard forks are not covered.

## Installation

1. Install a libxposed API 102 framework (such as Vector 2.2+) on a rooted device.
2. Download the latest KeyFlux APK from the Releases page.
3. Install the APK.
4. Enable KeyFlux in your framework manager (Gboard scope is declared statically).
5. Force stop Gboard once for initial load (future changes can use **Instant Hot Reload**).
6. Open KeyFlux settings from your Xposed manager (or from KeyFlux's App Info → **Additional settings**).

## Build Instructions

Requires **JDK 21** and **Android SDK 37** (`Gradle 9.9.3` / `AGP 9.5.3`).

```bash
./gradlew testDebugUnitTest # unit tests
./gradlew lintDebug         # Android + libxposed lint
./gradlew assembleDebug     # debug APK
```

Release builds are signed from environment variables and fall back to the debug keystore when none are set:

```bash
export KEYFLUX_KEYSTORE=/path/to/keystore.jks
export KEYFLUX_KEYSTORE_PASS=...
export KEYFLUX_KEY_ALIAS=...
export KEYFLUX_KEY_PASS=...
./gradlew assembleRelease
```

## Privacy

KeyFlux does not log clipboard contents, macro expansions, or sensitive text. Its `INTERNET` permission is used solely inside `SettingsActivity` for conditional ETag release checks against `https://api.github.com/repos/NawafCode/KeyFlux/releases`.

## Troubleshooting

1. Make sure KeyFlux is enabled in your Xposed manager and Gboard is in scope.
2. Tap **Instant Hot Reload** (or **Apply Changes (Force Stop)**) after changing flag toggles.
3. Check the **Feature status on this build** row inside KeyFlux settings to see which hooks or flags are active.
4. Enable **Log Switch** and check LSPosed/Vector logs if something fails.
5. Open an issue with your Android version, device/ROM, keyboard version, KeyFlux version, and relevant logs.

## License

This project is licensed under the MIT License.
