# Changelog

All notable changes to this project will be documented in this file.

## [1.2.2] - 2027-01-02

### Added
- **Gboard 18.6.9 support**: measured `18.6.9.1002251336` (`176072102`) in `VersionCatalog`.

### Changed
- **Undo takes back the whole typed word**: `;undo` used to remove one letter at a time. Scripts written without spaces between words, such as Chinese, Japanese, and Thai, still go key by key.
- **Paste sanitizer keeps `ref` and `source`**: some sites use them to choose what a page shows.
- **Feature status**: clipboard size and retention show "works partially", with the reason, while a limit built into Gboard still applies. The badge now updates right after a switch is flipped.

### Fixed
- **Paste sanitizer** removed text, brackets, or punctuation that touched a link. Only the link itself is rewritten now, and Amazon links that carry a product name are shortened too.
- **Pinned clipboard items** could be hidden by the history size on Gboard builds that use the older clipboard query.
- **Clipboard history stuck at 5 items** after upgrading from 1.2.0 on the Gboard 18.8 betas: searches stored as empty now run again after a KeyFlux update.
- **Cronet diagnostics** reported Cronet as missing while Airplane Mode was already blocking it.
- **Settings**: corrected descriptions that were not accurate, and removed stray divider lines from search results.

## [1.2.1] - 2027-01-01

### Added
- **Gboard 18.6 and 18.8.4 lite support**: measured `18.6.8.1002251336` (`176072046`), `18.6.10.1002251336` (`176072158`), and the `18.8.4.1022711984` lite release (`176125098`) in `VersionCatalog`.
- **Hook health diagnostics**: the status report now shows, for each hook, whether it is installed, how it was found, and how often it ran and took effect. The report can be copied.
- **Settings search**: filter the settings list by text.

### Changed
- **Redesigned settings screen**: card layout that follows the system light/dark mode and uses the system's dynamic colors on Android 12+.
- **More resilient Gboard discovery**: fallback searches for the flag reader, clipboard retention limit, and clipboard list trim, based on strings Gboard keeps across builds. A cached hook target that no longer works is dropped and searched for again.

### Fixed
- **Images pasted from Gboard** could not be opened by the receiving app (#6).
- **Clipboard provider detection** no longer falls back to a provider that is not a clipboard one.
- **Feature status accuracy**: a DexKit failure no longer marks flag toggles as unavailable when the flag hook itself is working.

## [1.2.0] - 2026-12-19

### Added
- **Standalone `SettingsActivity` backed by libxposed Remote Preferences**: manages every toggle, clipboard limit, custom macro, per-app profile, supported versions list, and live feature status report independently via `io.github.libxposed:service:102.0.0` (`XposedService#getRemotePreferences`), with automatic one-time migration from v1.1.3. Open from your Xposed manager or KeyFlux's App Info (**Additional settings**); no launcher icon.
- **Instant Hot Reload button**: triggers `XposedService#hotReloadModule` directly from `SettingsActivity` to reload KeyFlux inside the running Gboard process without force stopping.
- **Central idempotent `HookRegistry`**: prevents duplicate hook registrations per `(Executable, id)` and cleanly coordinates hook replacement across hot reloads.

### Changed
- **Lean architecture & package layout**: reorganized sources into `com.keyflux.{config,hooks.gboard,ui,util}` (~41% fewer production Kotlin lines; `classes.dex` reduced to ~202 KB) with unidirectional settings sync (SettingsActivity writes, Gboard reads) and read-only diagnostics over `SettingsBridge`.
- **Standard Android string resources**: migrated all 9 languages from in-memory `Localization.kt` to `res/values*/strings.xml` with a compile-time `Strings` resource map.
- **Lightweight update check**: replaced the in-app APK downloader/installer with conditional ETag release checks in `SettingsActivity` that open GitHub Releases in the browser.
- **Build toolchain**: upgraded to Gradle 9.9.3, AGP 9.5.3 (Built-in Kotlin 2.2.10), `compileSdk 37`, and `io.github.libxposed:service:102.0.0` with native `libxposed:lint`.

### Removed
- Gboard settings screen UI injection (`SettingsInjector`, `PreferenceUIHelper`, `SectionProfile`), exported `ContentProvider` sync, in-app APK installer (`UpdateInstallerActivity`), and `REQUEST_INSTALL_PACKAGES` permission.
- Hardcoded legacy AES preference decryption key/IV.

### Fixed
- **Hot-path performance**: replaced `java.lang.reflect.Proxy` in `TextMacroHooker` with `InputConnectionWrapper` (+ `Api33KeyFluxInputConnection`), added O(1) `FlagCatalog` lookup maps, and cached reflected `Field[]` arrays in `FlagsOverrideManager`.
- **Android 12+ clipboard toast spam & retention underflow**: `ClipboardHooker#hasPrimaryClip` now checks `ClipDescription` metadata (`EXTRA_IS_SENSITIVE` + `lastBlockedClipTimestamp`) without calling `getPrimaryClip()`, caches `SemClipData#getClipData`, and clamps retention cutoffs against negative timestamps.
- **AMOLED `ColorStateList` & hook ordering**: added public-API fallback in `ThemeHooker` and ensured clipboard hooks install before `FlagsManager` reads `listHooked`.
- **Redesign Access Point Menu**: the description no longer promises a silk theme, system font and custom themes, which no flag behind it provides.
- **Feature status accuracy**: the flag scan now matches whole names. It used to match substrings, so flags Gboard had dropped still counted as present when a longer name contained them.
- **Flag catalog**: removed 15 names that no Gboard build from 18.6.8 to 18.8.4 registers as a flag (preference keys and leftovers).
- **Proactive Emoji Kitchen**: the toggle now drives the two flags Gboard actually reads. They used to sit under Smart Typing Features, which no longer turns them on.
- **Grammar checker privacy**: the toggle no longer enables the writing-tools metrics flag, and Privacy & Analytics Flags forces it off.

## [1.1.3] - 2026-12-15

### Added
- **Gboard 18.8.4 support**: measured `18.8.4.1022711984` (`176125094`) in `VersionCatalog` and `SectionProfile`.
- **In-settings GitHub updates & direct installer**: shows an automatic update banner at the top of the KeyFlux section when a newer release is published on `NawafCode/KeyFlux`, opens an in-settings releases dialog with changelogs and on-demand ETag refresh, and downloads, verifies, and installs the release APK directly via Android's `PackageInstaller` without leaving to a browser.
- **API 102 live hot reload (`autoHotReload=true`)**: implemented `onHotReloading` and `onHotReloaded` with deterministic hook IDs (`setId`) for atomic hook replacement, classloader-neutral state transfer, runtime Cronet re-hooking, clean worker shutdown, and generation-unique DexKit `.so` extraction.

### Changed
- **Full libxposed API 102 migration**: migrated the entire module from legacy Xposed API 82 (`de.robv.android.xposed`) to `io.github.libxposed:api:102.0.0` (`XposedModule`, `HookBuilder`, `Hooker`, `Chain`, `ExceptionMode.PASSTHROUGH` for Airplane Mode blocking hooks, `detach()` for non-Gboard processes, and `META-INF/xposed/` packaging with `staticScope=true` and `minSdk=26`).

### Fixed
- **Clipboard capacity & retention**: hooked Gboard's unified clipboard list loader (`ClipboardContentProviderUtils`) and adapter trim method (`ClipboardAdapter`) via DexKit to replace hardcoded 5-unpinned / 100-total caps and `clipboard_unpinned_item_threshold_time` cutoffs with `keyflux_clip_size` and `keyflux_clip_days`; hooked `getUnpinnedItemTimeLimitInMilliSeconds` and expiration `delete` queries so unpinned items are not purged after one hour.
- **Airplane Mode Cronet & HttpEngine**: hooked `CronetEngine$Builder#build`, `ExperimentalCronetEngine$Builder#build`, and `HttpEngine$Builder#build` so dynamically loaded GMS Cronet Dynamite and Mainline engines are blocked at runtime.
- **Settings UI & reflection**: resolved obfuscated `mPersistent` and `setEnabled` roles cleanly, applied initial switch state after attaching so toggles sync with `keyflux_prefs.xml` without writing to Gboard's default prefs, guarded leaf preferences against traversal SIGSEGV (`FontSizeSliderPreference`), and fixed KeyFlux rows disappearing after returning from settings subscreens.
- **Undo / redo with Backspace**: recorded `sendKeyEvent` (`KEYCODE_DEL` / `KEYCODE_FORWARD_DEL`) and `deleteSurroundingTextInCodePoints` deletions with surrogate-pair safety.

## [1.1.2] - 2026-12-12

### Fixed
- **Privacy logging**: `savePreference` no longer logs preference values (preventing custom macro text from entering Xposed logs) and syncs `prefsMap` directly.
- **Status & init accuracy**: linked `ThemeHooker` tags, Airplane Mode overloads, and init failures to `FeatureStatus` (`NO_HOOK`), included DEX-scanned missing flags in the status report, localized the missing-flag label, and guarded `isInitialized` against early null contexts.
- **Undo / redo & macros**: verified surrounding text before `;undo`/`;redo` deletes so cursor movement never erases unrelated text; preserved forward-delete direction; recorded sanitized pastes and macro/`.date` expansions; added thread safety and input-session clearing.
- **Network, theme, settings & preferences**: allowed local non-network URLs (`file:`, `jar:`, `content:`) and full `127.0.0.0/8` loopback in Airplane Mode; preserved alpha in AMOLED overrides; prevented `headerKeyField` null overwrites; enforced privacy precedence over per-app overrides; added confirmation before removing a profile; validated `https://` update URLs and capped update response size and clip-day bounds.

## [1.1.1] - 2026-12-12

### Added
- **Custom macro manager**: add and delete custom `;name` text shortcuts in settings.
- **Cronet & NIO airplane mode**: blocks `CronetEngine` and `SocketChannelImpl#connect` in addition to `URL` and `Socket`.
- **Upgraded per-app profiles**: live per-app toggles (`force_incognito`, `secure_clipboard`, `paste_sanitize`, `enable_macros`, `enable_undo`, `enable_date_macro`) plus app picker.
- **Settings headers & voice-typing warning**: groups rows under `KeyFlux` and `AI & Experimental Features` headers and warns that "Disable Personalized Learning" disables Gboard voice typing.

### Changed
- **Unified DexKit pass**: runs one cached scan per Gboard/module version instead of multiple concurrent bridges.
- **Complete 9-language translations**: filled missing status, update, macro, and profile strings across all 9 languages.
- **Removed Samsung Keyboard support**: KeyFlux now targets Google Gboard only (Samsung ROM `SemClipboardManager` support for Gboard stays).

### Fixed
- Gboard 18.8.3+ `ReadConfig` discovery (0-arg probe), Zygote main-looper crash, `setSummary` vs `setTitle` reflection, `;undo` / `;redo` space coalescing and redo direction, Gboard update cache invalidation, update-check main-thread dispatch, `hasPrimaryClip` blocking, status report accuracy, privacy log redaction, paste sanitizer multiline/case handling, AMOLED cache key, and `TelemetryHooker` void-dispatcher filtering.

## [1.1.0] - 2026-12-11

### Added
- **Feature status row**: one row in Gboard settings lists every KeyFlux toggle with the state the injector actually reached (works, works partially, off, not in this build, broken by a failed hook), plus the flags the installed build no longer ships. The report and the disabled toggles read the same `FeatureStatus` code, so they cannot disagree.
- **Supported versions row**: the Gboard builds KeyFlux was measured against, from the version table.
- **Update check**: reads the latest release of `NawafCode/KeyFlux` (one request per six hours, cached) and opens that release page.
- **Wider device support**: `minSdk` lowered to 22 (Android 5.1) and the declared Xposed version aligned to the 82 API the module compiles against, all four ABIs kept in the APK (`armeabi-v7a` and `x86` included), and API-gated hooks skipped instead of failing (theme-taking resource getters below API 23, `CancellationSignal` query overloads below API 26, device-protected storage below API 24).
- **Samsung ROM clipboard support**: `SemClipboardManager#getClip`/`#hasClip` are hooked on Samsung devices running Gboard, where apps read through that service instead of the AOSP manager.
- **Stable AOSP clipboard hooks** (`android.content.ClipboardManager#getPrimaryClip`, `#hasPrimaryClip`, `#getPrimaryClipDescription`). Sensitive clipboard reads are now blocked at the framework boundary, so passwords/OTPs never reach Gboard's clipboard history regardless of the installed Gboard version or of its internal `ClipboardContentProvider` layout.
- **Stable `ContentResolver` fallback** (`query` 5/6-arg and `insert`): when Gboard's clipboard provider class cannot be discovered, retention limits and sensitive-clip blocking are applied through the AOSP resolver API on clipboard-looking URIs instead of silently disabling the feature.
- **`ColorStateList` coverage for AMOLED** (`Resources#getColorStateList(int)`, `(int, Theme)` and `TypedArray#getColorStateList(int)`): dark surface colours are also deepened when Gboard reads them as state lists (selectors) rather than scalars.
- **Paste sanitizer**: strips tracking parameters from pasted links, shortens Amazon links to `/dp/ASIN`, and collapses extra whitespace.
- **Text macros**: `;dt`, `;dtt`, `;time` and `;clip` expansions alongside the existing `.date` shortcut.
- **Undo/redo**: `;undo`/`;redo` replay the recent commits and deletes in a batch edit (stack capped at 50, `MAX_COMMIT=500`).
- **Per-app profiles**: a profile manager (AlertDialog) stores per-app flag overrides that win over the global toggles; profiles are read from JSON at startup and tracked from `onStartInput`.
- **Telemetry block**: no-ops the clearcut/telemetry calls discovered by DexKit (matched on the `...clearcut/BaseClearcutAdapter` source string).
- **Airplane mode**: `URL.openConnection` and `Socket.connect` are blocked for the keyboard process (loopback excepted) so it stays offline.

### Changed
- Context acquisition now prefers the stable Xposed API `AndroidAppHelper.currentApplication()` and only falls back to the `attachBaseContext` argument.
- Clipboard availability is reported per feature: sensitive-clip protection stays enabled when only the retention hooks failed (it is backed by the framework hook), instead of disabling every clipboard toggle.
- **Shared specs list (`PreferenceSpecs`)**: the injector and the unit tests read the same list, instead of tests validating a separate copy.
- **Performance**: AMOLED colour overrides are cached per resource id (they previously ran a resource-name lookup on every `Resources#getColor` call, i.e. per frame), and `moveSharedPreferencesFrom` runs once per preference file instead of on every read/write.
- **Clipboard hooks**: the `query` hook now covers both the 5-argument and the `CancellationSignal` overload, and `isCurrentFieldSecure` is reset on `onFinishInput`.
- **InputConnection proxy** now implements `equals`/`hashCode`/`toString` itself instead of forwarding them to the wrapped connection.
- Integrated Kotlin Coroutines so DexKit scanning runs off the main thread, and standardized error logging across empty catch blocks.
- Improved conditional flag mapping to allow conflict-free toggling of overlapping Gboard flags.
- Removed unused `io.github.libxposed:api` dependency, unused preference getters and the dead `keyflux_category_title` string; aligned `targetSdk` with `compileSdk`, switched to the `lint { }` DSL and dropped the unnecessary Jetifier flag.

### Fixed
- **Duplicate settings entries**: `getPreferenceKey` matched `toString()` (the title) instead of the real key, so `findPreference` never recognised already-injected preferences and every settings load injected a second copy.
- **Obfuscated getKey/setKey resolution**: the key getter/setter pair is now identified from real Gboard preferences instead of by guessing between `getKey`/`getFragment` and `setKey`/`setDependency`/`setFragment`. Anchors (and therefore section placement) and the already-injected check were silently failing on obfuscated builds, dumping every KeyFlux preference at the bottom of the screen.
- **Title replaced by summary**: `setTitle(CharSequence)` and `setSummary(CharSequence)` share the same erased signature on Gboard's obfuscated androidx build, so both setters resolved to the same method and the summary overwrote the title. The real title/summary fields are now identified from the live screen and each setter is mapped to its field.
- **`addPreference` could call `removePreference`**: both share `(Preference) -> boolean`, and the dynamic scan accepted whichever came first. It now verifies that the child count grew before accepting a candidate.
- **`getPreferenceCount` could return `getOrder()`**: counts are now derived from `getPreference(0..n)` instead of an ambiguous zero-arg int getter.
- **`setPreferenceChecked` could set the wrong flag**: framework switches such as `setVisible`/`setPersistent`/`setSelectable` share `(boolean) -> void`; they are now skipped.
- **Crash safety**: the DexKit coroutine had no top-level `try/catch`, so an unexpected throwable would reach the default handler and kill Gboard. Also removed the 5-second `awaitTermination` that blocked app startup.
- **Secure clipboard blocked ordinary clips**: only String columns of a clipboard insert are inspected now (the numeric timestamp matched the card-number rule), and Latin keywords match on word boundaries ("opinion", "author" no longer trigger). Bare Arabic words "كود"/"توثيق" were replaced by specific phrases.
- **Thread safety**: the in-memory preference map is now a `ConcurrentHashMap`.
- **Clipboard size/days validation**: history size must be 1–1000 and retention ≥ 0; invalid input is rejected with a message.

## [1.0.0] - 2026-06-15
### Added
- Initial Release.
- Clipboard History limitation bypass (keep forever or specific days).
- Native Gboard settings injection (`SettingsInjector`).
- Dynamic layout injection using DexKit (`PluginEntry`).
- Basic Flags overriding engine (`FlagsManager`).
