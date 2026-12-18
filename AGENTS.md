# Opagent — notes for coding agents

Sideloadable Android 12+ (API 31) home-screen launcher. Package `com.folio.launcher`, label Opagent. Idle is a print. No ads,
no feed, no account. Primary device: Galaxy S23, Android 14+ (One UI), 6.1" 1080×2340, 120 Hz AMOLED, centre punch-hole.

## Hard rules

- **No tests.** Write no test code (unit, instrumented, UI, screenshot, fixtures) and run none. Verify with `compileDebugKotlin`,
  `lintDebug` and CI, then read the diff. Existing test files are deleted only in their own PR.
- **No emulator.** Do not start, install to or drive an Android emulator or any virtual device (`adb` included) as proof. A
  change is seen on the owner's phone after release; say "not seen on a device" in reports until then.
- **Do not add** (full list and reasons: `docs/do-not-add.md`): car surfaces, widget host, icon packs,
  news/feed, accounts, ads, microphone use outside held Notebook voice notes, network outside `docs/do-not-add.md`.
- **OpenCode is the only server Opagent writes to, apart from the owner's hub.** Every OpenCode write is on a press — plain-https GETs (plus `/api/event` SSE while on screen) plus exactly five POSTs
  (`form/<id>/reply`, `permission/<id>/reply`, `/api/session`, `/api/session/<id>/prompt`, `/api/session/<id>/interrupt`), each sent once, never retried —
  EXCEPT the home refresh (off switch in Settings › OpenCode › Phone tools; one word, `refresh`; at most 24 a day);
  plus the client-MCP WebSocket (`/api/experimental/client-mcp`) for phone tools, on by default, only while on screen, answering only the tools the owner left on; two tools change Opagent's own settings and layout, allowlisted; never the server pair, keys, updates, diagnostics, tool switches or refresh counters.
- **The hub (Settings › Hub) is the owner's own always-on mirror** (`docs/hub.md`, contract `opagent-hub-contract`): with its https address and device token saved, Opagent calls `GET /health` and `POST /v1/sync` (plain https, token only in the Authorization header to that address), syncs in the background with WorkManager (no foreground service), and draws the lines it sends; location is read in the background only with `ACCESS_BACKGROUND_LOCATION`; nothing of a session or notification text goes to the hub; no tool returns the hub address or token, and telemetry carries only status codes and counts.
- **Never "always".** A permission is approved once (hold) or denied; "always" is never sent.
- **Nothing of a session's content is logged.** No titles, text, prompts or URLs; telemetry carries names, codes and statuses only.
- **Health Connect:** Gym Finish can write a strength session with its own grant. Sleep, steps, heart and workouts are read only with the owner's grants in Settings › Health; what is read is never logged or sent to telemetry and goes only to the owner's own hub and allowed agents, as readings, times and an exercise session's own title and type (never notes or routes).
- **No secrets in the build, the repo or prose.** Never build an API key or server credential into the APK or CI; never write
  the diagnostics URL in code, tests, docs or commits; the OpenRouter key and the OpenCode pair live only in `Prefs`. No cleartext.
- **Release only through a tag.** Never `gh release create` by hand.

## Layout

One package per decision under `app/src/main/java/com/folio/launcher/`:

- `home/` — print, Notebook and Sessions home, pass layout/motion, Pulse Rail, the peek docket (`SessionPeek.kt`, `SessionPeekParts.kt`), sheet, rail, long-press menus.
- `notebook/` — held voice notes only while Notebook is visible, typed notes, private queue and the owner's `/v1/notes` routes. No note content in logs or telemetry.
- `data/` — state and edges: prefs, ranking, Bing, quotes, OpenCode client/board, search brain, ringer and DND.
- `places/` — Play Services geofences, local fixes and transition-only profiles (Settings › Places, `docs/hub.md`).
- `hub/` — the owner's hub link: `HubClient`, `HubProtocol`, `HubSnapshot`, `HubStores` (events and state), `HubSync` (serial sync), `HubSyncPart` (config and allowlisted settings/layout outbox with Undo; registered in `FolioApp`) and `HubScheduler` (WorkManager).
- `search/` — search overlay, Ask overlay and the OpenCode Ask pane.
- `phone/` — phone-tool MCP server for the owner's agents: handler, tools, link, coordinator.
- `health/` — Health Connect reader (`HealthReader.kt`) and its permissions-rationale activity.
- `gym/` — cached plan and optimistic workout log over the hub event queue; `home/GymPage.kt`, `health/GymHealth.kt`.
- `routine/` — offline hub plan, wake and ticks, alarms and Opagent's only notifications (Routine); `home/DayPage.kt` shows the checklist and health.
- `update/` — self-updater; `safemode/` — crash-loop ledger, decision, bare home.
- `settings/` — the one Settings screen and the OpenCode connect form.
- `telemetry/`, `ui/`, `recents/`, `onboarding/` — diagnostics install, theme/icons, dock, first-run walk.
- `HomeViewModel.kt` is the only state owner: it builds the state and delegates to one coordinator per concern in `data/`
  (`OpenCodeCoordinator` poll and link, `DocketCoordinator` docket reads and sends, `AskCoordinator`, `SearchCoordinator`,
  `AppsRailCoordinator`, `RingerAccessCoordinator`, `MediaCoordinator`). `FolioApp.kt` builds the singletons; `MainActivity.kt` routes.
- `data/OpenCodeClient.kt` holds every request and all five POSTs; `OpenCodeBoardTick.kt` is the board read, `OpenCodeProbe.kt`
  the ask and to-do helpers, `OpenCodeParse.kt` the pure parsers.

## The fast check

```bash
[ -n "${JAVA_HOME:-}" ] || { jdk=$(mise where java 2>/dev/null) || jdk=; [ -z "$jdk" ] && [ -x "$HOME/.local/opt/jdk-17/bin/java" ] && jdk="$HOME/.local/opt/jdk-17"; export JAVA_HOME="$jdk"; }
[ -n "${ANDROID_HOME:-}" ] || ANDROID_HOME="${ANDROID_SDK_ROOT:-$([ -d "$HOME/Android/Sdk" ] && echo "$HOME/Android/Sdk" || echo "$HOME/.android-sdk")}"
export ANDROID_HOME
./gradlew :app:compileDebugKotlin :app:lintDebug
```

JDK 17, AGP 9 (built-in Kotlin), Gradle 9, compileSdk 37, targetSdk 35, minSdk 31. CI runs the `Version bump` check (a changed
versionName needs a higher versionCode) and `assembleDebug`, no tests. A build proves nothing on its own: read the diff.

## Ship

Bump `versionCode` / `versionName` in `app/build.gradle.kts`, push `main`, then tag `vX.Y.Z` with the same numbers and push the
tag. The workflow builds and signs `folio-X.Y.Z.apk` and publishes a GitHub Release with its SHA-256 and R8 map. Pull a bad
release by marking it prerelease (or deleting it); a phone drops it at its next check. Detail: `docs/build-and-release.md`.

## Gotchas

- Values that change every frame are read in layout/draw, never in composition (`SheetPull.px`, the pass motion).
- One shared `rememberInfiniteTransition` for the rail, and none when nothing is working or waiting.
- Home never scrolls; only the sheet's grid and the board behind "+N more" do; the home's two pages swipe sideways.
- Safe mode touches no ViewModel and no prefs, and composes `SafeModeHome` from the ledger alone.
- A tap is a tap and a hold is a hold, never both; the peek docket ignores presses begun in its first 350 ms.
- Silent stashes the owner's DND policy in `folio_dnd` and restores it on every ringer/DND broadcast and resume.
- The OpenCode poll runs only while Opagent is on screen; without both address and password nothing is read.

## Pointers

- `docs/home.md` — panel and insets, print and Sessions home, touch contracts, accessibility.
- `docs/search-and-ai.md` — local ranking, Jev, Ask providers, what leaves the phone.
- `docs/opencode.md` — the edge, poll, board, docket and the five writes, Ask with OpenCode.
- `docs/health.md` — Health Connect read, permissions, rationale, Settings › Health and the `health` tool.
- `docs/hub.md` — the hub link, snapshot, lines and events, Settings › Hub and the background sync.
- `docs/system.md` — updater and its automatic rules, safe mode, diagnostics.
- `docs/build-and-release.md` — toolchain, R8, serializers, keystore, tag flow, pulling a release.
- `docs/hard-rules.md` — the two absolutes and where they came from.
- `docs/do-not-add.md` — the full non-goals list.
