# Velvet Agent Rules

Velvet is an open-source (GPL-3.0) native Kotlin Google TV client for existing Stremio addons, accounts, and user-configured remote streaming servers. Read `VISION.md`, `MISSION.md`, and `OBJECTIVE.md` before changing scope.

## Build and test commands

Run Gradle with OpenJDK 17 and Android SDK 35 (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 28`, ABIs `armeabi-v7a` and `arm64-v8a`):

```sh
./gradlew testDebugUnitTest assembleDebug
```

- Run unit and contract tests (`:core:model`, `:core:stremio`, `:core:storage`, `:player`) via `./gradlew testDebugUnitTest`.
- Test a change to controller wiring through the real `VelvetPlayerController` with Robolectric (`player/src/test/kotlin/com/velvet/player/ControllerWiringTest.kt`), not only the extracted state classes.
- Use the Google TV emulator (`velvet_googletv_34`) for build, install, and UI-flow checks only.
- Set `ANDROID_SERIAL` to the emulator's serial before any Gradle task that touches a device (`generateBaselineProfile`, `connected*`). Without it Gradle also installs on the reference TV when that TV is connected over ADB.
- After changing a screen's composables or navigation, regenerate the profile with `ANDROID_SERIAL=<emulator serial> ./gradlew :tv:generateBaselineProfile` and commit `tv/src/release/generated/baselineProfiles/`.
- The profile run uninstalls `com.velvet.tv` from the emulator. Its sign-in and streaming server address are gone afterwards: install the build again, sign in and set the address before any check that needs the account.
- The emulator decodes video in software and fails on 10-bit HEVC, which most 4K and many 1080p sources are. To see a picture on the emulator pick an H.264 source; a source that fails there says nothing about the reference TV.
- Launch with `--ez velvet.demo true` for demo mode: the synthetic catalog, no account, nothing sent anywhere. The Baseline Profile run uses it, and so must every screenshot that goes into Git, an Issue or a PR; a signed-in app shows the user's library.
- Playback and bookmark smoke on the real account uses a title that is not in progress or in the library, or demo mode; any change to the account is reverted to its exact prior row before the report.
- Score scrolling with `TV_ADB=<serial> scripts/bench/dpad-scroll.sh` (18 D-pad keys, `dumpsys gfxinfo`). Its gate applies on the reference TV only.
- Run all 4K Dolby Vision, HDR10+, Dolby Atmos, memory (PSS), and smoothness proofs on the physical reference Google TV.

## Module boundaries

| Module | Ownership |
| --- | --- |
| `:core:model` | Pure JVM Kotlin models (`StreamSource`, `RemoteServerConfig`, `TelemetryRedactor`). Zero Android dependencies. Local on-device P2P torrenting must stay unrepresentable. |
| `:core:stremio` | Pure JVM Kotlin remote streaming server and Stremio protocol clients (`RemoteStreamingServerClient` matching `Stremio/stremio-video` `createTorrent.js @cba59fe`). |
| `:core:storage` | Room SQLite persistence (resume positions, cache) and app-private runtime preferences. |
| `:player` | Media3 playback engine pinned to match `org.jellyfin.media3:media3-ffmpeg-decoder`, `SurfaceView` rendering, HTTP/1.1 keep-alive `OkHttpDataSource`, bounded `LoadControl`, `OnFrameRenderedListener` freeze and `DecoderCounters` drop telemetry. |
| `:app` | Milestone 1 debug benchmark harness (`com.velvet.tv.debug`). Not the product app. |
| `:tv` | The product app (`com.velvet.tv`, code in `com.velvet.tv.app`): screen stack, remote-key dispatch, image loader, Watch Next. Chooses what implements the data interfaces: `data/RealData.kt` adapts `:core:data`'s `VelvetDataClient`, and `:fake` serves demo mode. `data/Mapping.kt` holds every translation between the two model sets as pure, unit-tested functions; put new ones there. |
| `:feature:api` | Pure JVM Kotlin data interfaces and models the screens read (`HomeRepository`, `WatchStateRepository`, `TitleRepository`, `SearchRepository`). The browsing and player screens depend on these, never on `:core:*`. |
| `:feature:home`, `:feature:details`, `:feature:search`, `:feature:player` | One screen each, Direction B (Cinema): a state holder that takes remote keys, and its composables. `:feature:player` wraps `:player`'s `VelvetPlayerController`. |
| `:feature:account` | Sign-in (QR and email), Settings, Trakt connect, Addons, About, and the one text-entry screen. These read `:core:data`'s `AccountRepository` directly: a second set of account interfaces would only repeat it. |
| `:ui` | Shared Compose kit: fonts, icons, cards, buttons, and `ZoneFocus`, the D-pad focus model every screen uses. |
| `:fake` | Synthetic catalog and generated artwork behind `:feature:api`. Invented titles only. |
| `:baselineprofile` | Baseline Profile generator for `:tv`. |

Screens draw focus from `ZoneFocus` state and `MainActivity.dispatchKeyEvent` sends every remote key to the screen on top. Do not add Compose `focusable` or `FocusRequester` navigation to a screen: two focus systems on one screen disagree about where focus is. Two places hand the remote to the TV's own keyboard: `TextEntryScreen` for every typed setting or credential, and Search's query field (`KeyboardField.kt`), which stays on the Search screen so results and keyboard completions update as the viewer types. Route every other typed value through `TextEntryScreen`.

Keep Media3 pinned to the exact version matching `org.jellyfin.media3:media3-ffmpeg-decoder` (currently Media3 `1.9.0` with `1.9.0+1`). Keep `android:largeHeap="false"` unless a measured benchmark justifies an experiment.

## Public-repository privacy rules

`lukemaj/velvet` is a public repository. Treat the following as secrets and never put them in Git, commits, Issues, PRs, committed scripts, `logcat`, telemetry output, or public APKs:

- LAN or private IP addresses and local hostnames.
- Personal names, account identifiers, credentials, tokens, or API keys.
- Addon transport URLs, torrent `infoHash` values, magnet links, or tracker lists with tokens.
- Personal media titles, file paths, or library contents.
- Raw benchmark logs, `dumpsys` dumps, screenshots containing private content, or private thread links.

Supply runtime server URLs and test fixtures only via `adb shell am start --es` extras, environment variables to `scripts/bench/` scripts, or app-private storage. Pass every logged stream string through `TelemetryRedactor`. Public benchmark tables report sanitized fixture IDs and aggregate numbers only.

For public or distributed APKs, build with shared third-party API keys empty. Local-only builds may read keys from untracked `local.properties`, never committed.

## GPL-3.0 and reuse hygiene

- Permitted references (with attribution and GPL-3.0 compliance): GPL-3.0 projects (`NuvioMedia/NuvioTV`, `aradhyas8/Alder`, `sauliiin/open-Stremio`, `allecsc/Stremio-Kai`, `jellyfin/jellyfin-androidx-media`) and MIT projects (`usegreymatter/glassplayer`, `Stremio/stremio-core`).
- Never copy code from GPL-2.0-only repositories (`damontecres/Wholphin`, `Stremio/stremio-web`) or AGPL-3.0 repositories (`torsher-app/torsher`).
- Never use Stremio trademarked names or logos in Velvet branding or UI assets.
- Keep third-party notices and GPL-3.0 corresponding source obligations accurate for bundled native libraries, including `media3-ffmpeg-decoder`.

## Physical TV ADB benchmark protocol

Before every ADB install, update, launch, or benchmark run on the reference TV:

1. Check whether anyone is using the TV using `TV_ADB=<host:port> scripts/bench/check-tv-idle.sh` (verifies foreground app, wakefulness, HDMI active source, and `dumpsys media_session`). Stop immediately and report if the TV is in use.
2. Never modify TV system settings (`settings put`, `pm disable`, picture or sound menus).
3. Keep tunneled playback OFF (enabling it crashed `audioserver` on this firmware) and disable frame-rate switching when `display.supportedModes.size <= 1`.
4. Never run `dumpsys meminfo` mid-playback or at start-of-soak; it triggers an explicit GC pause. Run `dumpsys meminfo` once at end-of-run only.
5. Check `logcat` and `dumpsys` on every run for external `screencap` or `dumpsys` polling interference (`scripts/bench/check-interference.sh`). Record and repeat any contaminated run.
6. Run post-window `SurfaceFlinger` dumps and `screencap` checks only during a 10 s tail after the scored window closes.
7. Run the on-TV `MediaCodec.OnFrameRenderedListener` injected-gap self-check (cross-checked against `DecoderCounters.renderedOutputBufferCount`) before scoring passes.
8. Keep the TV muted for every playback: confirm `dumpsys audio` shows `STREAM_MUSIC` `Muted: true` before playing, mute it if not (`KEYCODE_VOLUME_MUTE` toggles, so check first), and leave it muted afterwards (user, 2026-12-10).
9. Require human confirmation on the TV's own Dolby Vision and HDR10+ indicators for pre-flight HDR/DV calibration.

## Versioning and delivery

`versionctl` manages versions through `.version-policy.json`, `VERSION`, and `CHANGELOG.md`. Never edit `VERSION` by hand.

Merging a reviewed PR to `main` is pre-approved (user, 2026-12-09) when every check on the exact PR head is green. Green means the newest `review/independent` status on that head is `success` and every CI check on it passes. Until the repository has a CI workflow, the green check is `review/independent`, posted only after the full Gradle gate above passed and independent review found no blocking issue. Merge with a merge commit and `--match-head-commit` (or `expectedHeadSha`), then retarget the next stacked PR to `main`. Tagging `v{version}` per `.version-policy.json` and publishing a GitHub Release of a merged, green version on `main` are pre-approved too (user, 2026-12-09). Any other tag, release or publication needs explicit human authorization.

Do not ask whether to publish a merged, green version on `main` or install it on the reference TV (user, 2026-12-31). After the merge and the `v{version}` tag, complete both steps:

1. Publish the GitHub Release. Build the unsigned release APK from the tagged commit with empty `TRAKT_CLIENT_ID` and `MDBLIST_API_KEY` (no keys in `local.properties`, no `VELVET_*` key variables). Publish it only after an `apkanalyzer` and `strings` audit finds zero keys, private IPs, local hostnames or personal data in it.
2. Install it on the reference TV. Run `TV_ADB=<host:port> scripts/bench/check-tv-idle.sh`; if the TV is in use, skip the install and report it. If it is idle, build the release APK from the tagged commit with the local keys and sign it with the keystore that matches the installed app. Re-run the idle check immediately before `adb install -r`, an in-place upgrade that keeps app data, then confirm the installed `versionName`. Delete the temporary APK and the keyed build outputs afterwards. Never publish this keyed APK.
