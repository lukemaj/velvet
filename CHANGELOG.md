# Changelog

## [0.14.2] - 2027-01-02

### Changed

- Prompt to reconnect when Trakt rejects a session

## [0.14.1] - 2027-01-01

### Changed

- Fix AV1 Matroska playback with incompatible Dolby Vision profiles

## [0.14.0] - 2027-01-01

### Added

- Refresh Trakt watchlist and personal lists when Velvet returns to the foreground or the viewer opens Lists or Watchlist (#82)

## [0.13.0] - 2027-01-01

### Added

- Recognize voice search in multiple languages via ElevenLabs Scribe v3 (#78)

## [0.12.0] - 2026-12-31

### Added

- Settings has a Library page that picks which addon catalogs Library shows instead of the Stremio library (#79)

## [0.11.4] - 2026-12-31

### Changed

- Eliminate double full-table Room reads and 6x redundant library JSON decoding

## [0.11.3] - 2026-12-31

### Changed

- Enable Gradle Configuration Cache and parallel test forks, bound TV in-memory caches, and batch RealData seenAll() updates

## [0.11.2] - 2026-12-31

### Changed

- Direct HTTP sources play before torrents by default

## [0.11.1] - 2026-12-31

### Changed

- Search lists titles without a poster after every title with one (#74)

## [0.11.0] - 2026-12-31

### Added

- Holding Left or Right on the player timeline seeks faster the longer it is held (#72)

## [0.10.2] - 2026-12-31

### Changed

- Poster cards name the title when the poster fails to load (#70)

## [0.10.1] - 2026-12-30

### Changed

- Titles, sources and playback start as soon as a reachable addon answers, instead of waiting for addons that cannot be reached (#68)

## [0.10.0] - 2026-12-23

### Added

- Browse all personal Trakt lists from the Lists tab, including lists hidden from Home.

## [0.9.0] - 2026-12-23

### Added

- The side rail wraps between Search and Settings. Left from Play opens the rail, and Home rotates featured titles every eight seconds (#60)

## [0.8.0] - 2026-12-16

### Added

- Side rail in Velvet's round button style with clear space before content; Search laid out above the TV keyboard with in-app title suggestions and recent searches (#57)

## [0.7.1] - 2026-12-16

### Changed

- Expanded side rail dims the page behind it with a dark left-edge scrim, so its names and the content under them stay readable (#53)

## [0.7.0] - 2026-12-16

### Added

- Side navigation rail with Back to row start then rail, a Cast row on Details, Library as wrapping Series and Movies grids, clearer Movies/Series catalog rows, and Home pins Trakt Recommendations after Watchlist (#53)

## [0.6.2] - 2026-12-10

### Changed

- Original-language audio selection: unambiguous country fallback and live switch on late metadata arrival (#51)

## [0.6.1] - 2026-12-10

### Changed

- Add full-app M4 release gate telemetry launch and third-party notices

## [0.6.0] - 2026-12-10

### Added

- Add the pause cast overlay to the player: episode cast with guest stars from TMDB when you add your own TMDB key, names from your addons otherwise, and no Cast button when there is no cast (#7)

## [0.5.1] - 2026-12-10

### Changed

- Make BulkMkvCuesParserTest and ContainerChaptersTest deterministic under load (#49)

## [0.5.0] - 2026-12-10

### Added

- Search uses the TV's own keyboard with title suggestions, shows each addon's results as they arrive, ranks name matches and your library first, and voice search shows what it hears and picks the hypothesis that names a real title

## [0.4.16] - 2026-12-10

### Changed

- Prefer original audio during next-episode autoplay

## [0.4.15] - 2026-12-10

### Changed

- Prioritize original language in source ranking

## [0.4.14] - 2026-12-10

### Changed

- Recover corrupt torrent stream pieces, auto-fallback on mid-playback errors, fix error-screen source picker focus/HUD, and require muted TV playback in AGENTS.md (#39)

## [0.4.13] - 2026-12-10

### Changed

- Eliminate TV D-pad scroll jank on Home and Details (pre-composited opaque scrims, accessibility semantics throttling, windowed single-layer CardRow, deferred row mounts, bounded Coil RGB_565 decode, ModulateAlpha fades)

## [0.4.12] - 2026-12-10

### Changed

- Wave 2 (#21, closes #17): move FakeVelvetDataClient to Gradle testFixtures, make PlaybackResumeRecord.durationMs nullable with Room v1->v2 migration, fix Lane A subtitle toggle & shrunken-Cues EOF GETs, and fix Lane B waiter-pin cleanup & Trakt network interceptor test

## [0.4.11] - 2026-12-10

### Changed

- Lane B (#21, #16): unified account-stamped intent queue, parallel read-only cache path, cached Keystore credentials, shared OkHttp pool, and fast-cancelling priority fetchMetaParallel

## [0.4.10] - 2026-12-10

### Changed

- Lane D UI, data adapter, and SourceLanguage speed and simplification pass (#21)

## [0.4.9] - 2026-12-10

### Changed

- Bulk MKV Cues parser, parallel StartFlow, and :player simplification (#21)

## [0.4.8] - 2026-12-10

### Changed

- Lane C (#21, #32): unify skip protected-interval guard, cache chapter evidence, fix #32 chapter/guard follow-ups, replace eager LanguageCodes ICU init with static tables + lazy fallback, and simplify feature:player

## [0.4.7] - 2026-12-10

### Changed

- Fix accessibility button nodes (#13), account/settings/addon/server followups (#15), offline Trakt owner, deferred watchlist, and fake client parity (#16), and PCM-retry GET separation plus harness onStart restart (#17)

## [0.4.6] - 2026-12-09

### Changed

- Milestone 4 skip follow-ups: read MKV/MP4 container chapters and map Kitsu ids to MyAnimeList ids for AniSkip (#19, #20)

## [0.4.5] - 2026-12-09

### Changed

- AGENTS.md: tags, GitHub Releases and publication of green versions are pre-approved; published APKs carry no keys

## [0.4.4] - 2026-12-09

### Changed

- AGENTS.md: merging to main is pre-approved when the exact head is green

## [0.4.3] - 2026-12-09

### Changed

- Milestone 4 original language: forward-merge feat/ratings (v0.4.2) and pass originalLanguage through refreshed source fallback

## [0.4.2] - 2026-12-09

### Changed

- Milestone 4 ratings: forward-merge feat/m4-ui-wiring (v0.4.1) and verify ratings with live episode progress

## [0.4.1] - 2026-12-09

### Changed

- Milestone 4 UI wiring: track menus, subtitle timing, skip prompt, lazy external subtitles, and forward-merge of feat/m4-core-logic (v0.4.0)

## [0.4.0] - 2026-12-09

### Added

- Milestone 4 core logic: smart track selection, subtitle timing offset, skip segments, and forward-merge of feat/m3-real-data (v0.3.9)

## [0.3.9] - 2026-12-09

### Changed

- Milestone 3 review round 8: remove unused MediaItem.SubtitleConfiguration plumbing (M4 owns external subtitles) and exclude unchanged siblings when matching rotated mirrors

## [0.3.8] - 2026-12-09

### Changed

- Milestone 3 review round 7: merge duplicate-stream addon rows with deduplicated subtitle union, remove occurrence plumbing, and wire external subtitles into PlaybackRequest and MediaItem

## [0.3.7] - 2026-12-09

### Changed

- Milestone 3 pre-merge fixes: resume pending Watch Next episode on onStart, supersede pending lookups on Back/navigation, preserve chosen row for shared-stream options, and guard PlayerState start against post-release engine creation

## [0.3.6] - 2026-12-09

### Changed

- Milestone 3 review round 5: match refreshed source by exact stream first, then stable identity occurrence, then ranking

## [0.3.5] - 2026-12-09

### Changed

- Milestone 3 pre-merge fixes: carry stopped state and cancel Watch Next episode lookup in AppNavigator.onStop, and pass selected SourceOption by stable identity from Details to PlayerState

## [0.3.4] - 2026-12-09

### Changed

- Milestone 3 review round 3: keep matchRefreshedSourceIndex to exact identity or ranking without binge-group gate, and assert full unclipped row 8 bounds inside 1080p in SettingsScreen test

## [0.3.3] - 2026-12-09

### Changed

- Milestone 3 review round 2: cancel/guard direct-URL refresh on stop, keep failed direct URLs uncached for manual retry, match refreshed direct sources by stable non-URL identity with ranking fallback, remove unused FIRST_FRAME_STATUS, and add composable screen regression tests

## [0.3.2] - 2026-12-09

### Changed

- Milestone 3 review round 1: wire PlayerViews AspectRatioFrameLayout, gate played report on startup cover lift, deduplicate episodes, re-resolve expired direct URLs, scroll Settings, preserve Search focus, read live episode progress, raise CardRow zIndex, label Specials, preserve durationMs on failed reopen, and use exact Watch Next position

## [0.3.1] - 2026-12-09

### Changed

- Milestone 3: forward-merge feat/m2-stremio-trakt-core (c78d1ca, v0.2.1; includes M1 8264cfd v0.1.32) into M3

## [0.3.0] - 2026-12-09

### Added

- Milestone 3: the Cinema TV app on the account's own data: sign-in, Home, Movies, Series, Library, Details, Search, Settings, Addons, Watch Next, and playback through the streaming server with source ranking by picture, sound and seeders and automatic retries

## [0.2.1] - 2026-12-09

### Changed

- Milestone 2: forward-merge feat/m1-player-proof (8264cfd, v0.1.32) into M2

## [0.2.0] - 2026-12-09

### Added

- Milestone 2: pure Kotlin Stremio addon and account clients, Trakt scrobbling and watchlist sync, Room storage, subtitle data and the M3 data interfaces

## [0.1.32] - 2026-12-09

### Changed

- Milestone 1 review round 19 test follow-ups: assert onPlayerRebuilt resets backward-jump baseline on PCM rebuild and attach MkvRetryTest AnalyticsListener before idle()

## [0.1.31] - 2026-12-09

### Changed

- Milestone 1 review round 18 Gemini follow-ups: cancel pending post-seek cooldown runnable on pause and mark selfCheckGapInjected/selfCheckInjectedAtNs @Volatile

## [0.1.30] - 2026-12-09

### Changed

- Milestone 1 review round 18: snapshot decoder counters alongside frame timestamp on the render thread, accumulate HTTP GET counts across PCM retry rebuilds, guard/clear bitmap cue redraw when subtitles are disabled, and assert HTTP read IOException in MkvRetryTest mid-cluster interruption

## [0.1.29] - 2026-12-09

### Changed

- Milestone 1 review round 17 Gemini follow-ups: clear counters and counterHistory on restart, reset video aspect and re-place bitmap cues on resize, post onHardwareFrameRendered work to main handler, reveal paused startup behind cover, share base OkHttpClient across players, and reset E-AC-3 sniffLength on seek

## [0.1.28] - 2026-12-09

### Changed

- Milestone 1 review round 17: count HTTP requests in an OkHttp network interceptor (catching OkHttp-internal retries), retain carried switch position across consecutive switches before first frame, close 200-on-EOF range responses immediately as EOF, and set Content-Length after setBody in MkvRetryTest

## [0.1.27] - 2026-12-09

### Changed

- Milestone 1 review round 16: preserve seek target directly across failed opens without extra GET, count failed HTTP opens in seek GETs, carry stream-switch position in memory, and verify selected-track buffering past seek-back and mid-cluster interruptions

## [0.1.26] - 2026-12-09

### Changed

- Milestone 1 review round 15: MKV retry re-issues the extractor's pending seek (fixes the Cues-retry NPE at its cause), stream switch saves the outgoing position, read-ahead buffer cleared on open

## [0.1.25] - 2026-12-09

### Changed

- Matroska guard re-sends track formats on every new load (fixes UnexpectedLoaderException after a timed-out open); 32 KB read-ahead buffer under the extractors (about 0.5 s faster MKV starts)

## [0.1.24] - 2026-12-09

### Changed

- Milestone 1 review round 14: expired-URL recovery resumes at the session's own position without reading Room, visible text needs an L/N/P/S code point, mismatched resume records rejected, bitmap pixel scans only in the scored window

## [0.1.23] - 2026-12-09

### Changed

- Milestone 1 review round 13: one resume record per relaunch, no start after onStop, cue gate counts only drawn content, patient cold-relaunch lookup, tests for surviving mutations

## [0.1.22] - 2026-12-09

### Changed

- Milestone 1 review round 12: subtitle colors kept only when opaque and light, cue count from drawn cues, relaunch read through the save queue, 2 s resume lookup deadline, bitmap placement against display and storage shape

## [0.1.21] - 2026-12-09

### Changed

- Milestone 1 review round 11: resume lookups read through the save queue, viewer seeks saved before the duration is known, bitmap subtitles placed in the video frame when their canvas matches it, bold/italics kept, per-write timeout

## [0.1.20] - 2026-12-09

### Changed

- am-kill gate is 10 s to visible video (Issue #2 decision); position, 404 and PID checks unchanged

## [0.1.19] - 2026-12-09

### Changed

- Video keeps the stream's display aspect ratio (letterboxed, never stretched); subtitles are outlined white text with no background box, ignoring embedded styles

## [0.1.18] - 2026-12-09

### Changed

- Milestone 1 review round 10: resume saves in one process-lifetime FIFO queue, destroy neither blocks nor cancels the last save, a seek before the first frame is saved, call tracking through enqueue callbacks and byte-stream close

## [0.1.17] - 2026-12-09

### Changed

- Milestone 1 review round 9: position 0 is a real position, gate pause clears on resume, saved state keeps only Velvet extras, release waits for the last save, calls tracked until body close

## [0.1.16] - 2026-12-09

### Changed

- Round 8 second-review follow-ups: stop writing the unread lastResolvedUrl; a PCM retry while paused shows the first frame at once and keeps scoring paused

## [0.1.15] - 2026-12-09

### Changed

- Milestone 1 review round 8: a recreated activity keeps its own source, a seek during expired-URL recovery wins, resume-proof-eval matches fixture ids exactly

## [0.1.14] - 2026-12-09

### Changed

- Fix a race in AbortableCallFactory.abortAll that threw NoSuchElementException when a call finished during abort (release/source switch); make the resolving-subtitle wiring test deterministic

## [0.1.13] - 2026-12-09

### Changed

- Milestone 1 review round 7: one resume save path (no write before a frame or without a duration), stream URL always from the requested source, recovery and PCM retry keep viewer input, recreate falls back to the launch intent, exact fixture-id field matching, bench scripts as test inputs

## [0.1.12] - 2026-12-09

### Changed

- Resume saves start at the current source's first visible frame, so a start position is never saved over the real record

## [0.1.11] - 2026-12-09

### Changed

- Milestone 1 review round 6: cue gate needs cues before and after the first seek with exact fixture ids, activity recreate resumes from Room with the saved subtitle choice, subtitle toggle while resolving is kept, PCM retry retires the old player first

## [0.1.10] - 2026-12-09

### Changed

- Milestone 1 review round 5: cue gate after seek, drop baseline at the visible frame, player-generation frame callbacks, play/pause by playWhenReady, PID gate, PCM retry re-awaits reveal, subtitle choice restored on relaunch, controller wiring tests

## [0.1.9] - 2026-12-09

### Changed

- Review round 4: remove MP4 track pruning (A1 GET gate is report-only); subtitles-on selects a text track immediately; scored window starts at the first visible frame; Locale.ROOT telemetry numbers and strict resume-proof parsing; startup coordinator

## [0.1.8] - 2026-12-09

### Changed

- Review round 3: MP4 pruning follows Media3's actual selection; launch generation for relaunch lookups; full-window completion from reveal; reveal-time drop counters; resume clock at first visible frame; PCM retry re-cover; recovery apply result

## [0.1.7] - 2026-12-09

### Changed

- Startup phase telemetry (process start, resume lookup, URL resolution, prepare, expired-URL 404, READY, first frame, audio playout, reveal) to split the am-kill resume time

## [0.1.6] - 2026-12-09

### Changed

- MP4 track pruning: hide unselected subtitle, secondary audio, cover and data tracks from Mp4Extractor so steady playback and seeks need no extra HTTP opens (Pass A1 GET gate)

## [0.1.5] - 2026-12-09

### Changed

- Process-death proof streams the relaunch log so the TV's wrapping log buffer cannot hide the 404, PREPARE and relaunch marker lines

## [0.1.4] - 2026-12-09

### Changed

- Review round 2 fixes: session token for start and expired-URL recovery, boundary-accurate cold-seek scoring, failed runs on early end of stream, per-seek GET counts, non-finalizing snapshots, reveal-time startup scoring, paused reveal, PCM retry re-cover, resume proof on reveal

## [0.1.3] - 2026-12-09

### Changed

- Startup video gate: keep the first frame covered until passthrough audio playout starts so playback appears already moving; post-window media.metrics cross-check

## [0.1.2] - 2026-12-09

### Changed

- Milestone 1 review fixes: spec freeze scoring with late-callback interval close, AudioSink default-method forwarding incl. release, recovery race, injection-anchored self-check, redacted Media3 logs, stricter bench scripts

## [0.1.1] - 2026-12-09

### Changed

- Milestone 1 on-TV proof fixes: MKV E-AC-3 JOC detection, speaker DTS-HD to FFmpeg PCM, expired-URL recovery reuse, startup and callback-lag aligned scoring, bench script hardening

## [0.1.0] - 2026-12-08

### Added

- Adopt repository versioning for Milestone 1
