# KeyFlux

KeyFlux is a modern libxposed (API 102) module for customizing Google Keyboard (Gboard), with automatic hot-reload support.

It exposes selected hidden or experimental Gboard feature flags, expands clipboard history and retention, adds privacy and typing tools, and injects its settings into the keyboard's own settings screen.

## Features

* **Feature Flags**
  * Toggles for selected Gboard flags: Smart Compose / inline suggestions, grammar checker, multilingual typing, floating & split keyboard, Emoji Kitchen, proactive Emoji Kitchen, access-point redesign, metered downloads, TFLite engine, and the fast-access bar.
  * On first load of each Gboard build, KeyFlux runs one DexKit scan (cached per Gboard and module version) to verify flag presence; toggles whose flags are gone from that build are hidden or shown as unavailable.

* **Privacy & Offline**
  * **Disable personalized learning** — sets `IME_FLAG_NO_PERSONALIZED_LEARNING` on input fields so Gboard does not learn from or store what you type in them. Because Gboard disables microphone voice dictation when this flag is set, prefer Per-App Profiles if you use voice typing.
  * **Privacy & analytics flags** — forces telemetry and training-cache flags off and privacy flags on.
  * **Block telemetry (Clearcut)** — drops Gboard's Clearcut logging calls at runtime before they leave the process.
  * **Airplane mode** — blocks outbound `URL`, `Socket`, `SocketChannel`, and Cronet (`newUrlRequestBuilder` / `newBidirectionalStreamBuilder` / `openConnection`) traffic inside the keyboard process while leaving loopback open. Voice typing requires on-device models.

* **Clipboard & Paste**
  * Configurable history size (1–1000) and retention period (enter `0` days for forever).
  * **Clipboard protection** — blocks passwords, card-like numbers, and OTP-like text from being read or stored inside the keyboard process (including `SemClipboardManager` on Samsung ROMs).
  * **Paste sanitizer** — strips tracking parameters (`utm_*`, `fbclid`, `gclid`, etc.), shortens Amazon links to `/dp/ASIN`, and collapses extra whitespace while preserving multiline indentation.

* **Typing & Productivity**
  * **Text macros** — expands built-in `;dt`, `;dtt`, `;time`, `;clip`, `.date`, and custom `;name` macros managed from the built-in Macro Manager dialog.
  * **Undo / Redo** — type `;undo` or `;redo` followed by a space to revert or replay recent commits and deletes.
  * **Per-app profiles** — override live KeyFlux behaviors (incognito, clipboard protection, paste sanitizer, macros, undo/redo, `.date`) and Gboard flags per app, with a picker for the last focused app, already-profiled apps, or all installed apps.

* **AMOLED theme**
  * Deepens known dark surface colors (including `ColorStateList` selectors) and system colors to pure black while dark mode is active. Matching uses color values rather than resource names, so it survives obfuscated builds.

* **Settings & Diagnostics**
  * Injects KeyFlux settings under a dedicated `KeyFlux` header in Gboard settings.
  * **Feature status report** — lists every feature with the actual runtime state (works, works partially, off, missing in this build, or broken hook) plus reach caveats.
  * **Supported versions & update check** — shows measured Gboard builds, checks `NawafCode/KeyFlux` releases on GitHub (via conditional ETag requests; skipped when Airplane Mode is enabled), displays an automatic update banner at the top of KeyFlux settings when a newer release exists, and downloads/installs verified release APKs directly from the in-settings changelog dialog without opening a browser.

## What KeyFlux does NOT do

* It does **not** include an AI assistant (`/ai` was removed).
* It does **not** encrypt preferences. Values are stored as plain text in the module's SharedPreferences inside the keyboard context; legacy obfuscated values from pre-1.1.0 builds are migrated automatically.
* Clipboard protection covers the keyboard process only — other apps reading the system clipboard directly are outside the keyboard's process.
* It does **not** force a real Gboard incognito session; "Disable personalized learning" applies `IME_FLAG_NO_PERSONALIZED_LEARNING`.

## Compatibility

Compatibility varies by Android version, ROM, keyboard version, and hook framework.

| Component | Notes |
|---|---|
| Target app | Google Gboard (`com.google.android.inputmethod.latin`, static scope) |
| Hook frameworks | libxposed API 102 required ([Vector](https://github.com/JingMatrix/Vector) 2.2+ or any API 102 framework; supports `autoHotReload`) |
| Architecture | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |
| Android versions | 8.0 (API 26) and newer |
| Gboard versions | Measured on `18.8.3.1022711984` and `18.8.4.1022711984`; other versions run on live DexKit scanning and disable missing toggles instead of crashing |

* Some Gboard flags are controlled remotely by Google and may not activate even when forced locally.
* On Samsung ROMs running Gboard, Samsung clipboard reads (`SemClipboardManager`) are hooked alongside the AOSP manager; other OEM clipboard forks are not covered.

## Installation

1. Install a libxposed API 102 framework (such as Vector 2.2+) on a rooted device.
2. Download the latest KeyFlux APK from the Releases page.
3. Install the APK.
4. Enable KeyFlux in your framework manager (Gboard scope is declared statically).
5. Force stop Gboard once for initial load (future KeyFlux updates hot-reload automatically without restarting Gboard).
6. Open Gboard settings and configure the **KeyFlux** section.

## Build Instructions

```bash
./gradlew test          # unit tests
./gradlew lintDebug     # Android lint
./gradlew assembleDebug # debug APK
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

KeyFlux does not log clipboard contents, macro expansions, or sensitive text. Its `INTERNET` and `REQUEST_INSTALL_PACKAGES` permissions are used solely for conditional ETag GitHub release checks and user-confirmed APK updates downloaded directly from `https://github.com/NawafCode/KeyFlux/releases/download/` (both skipped when Airplane Mode is enabled).

## Troubleshooting

1. Make sure the keyboard is selected in the module scope.
2. Force stop the keyboard after enabling KeyFlux or changing flag toggles.
3. Check the **Feature status on this build** row inside KeyFlux settings to see which hooks or flags are active.
4. Enable **Log Switch** and check LSPosed/Vector logs if something fails.
5. Open an issue with your Android version, device/ROM, keyboard version, KeyFlux version, and relevant logs.

## License

This project is licensed under the MIT License.
