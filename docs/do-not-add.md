# Opagent — non-goals

The full "do not add" list. The short form and its pointer are in `AGENTS.md`; this is the detail.

## Do not add

- Car surfaces: Android Auto, the car board and Call OpenCode were removed in 2.8.0. Do not bring
  them back, and do not add any of the things they needed: no widget host (nothing is ever drawn on
  the home screen), no overlay permission (`SYSTEM_ALERT_WINDOW` is not declared), no foreground
  service, no media3, and no car templates or voice search. `RECORD_AUDIO` is solely for a voice
  note while the owner holds the record slab on the visible Notebook page (ten minutes maximum).
  No background listening. At the owner's request only Settings › Routine holds reminder alarms
  and posts Opagent's own notifications, on the Routine channel only. Nudges default on; without
  exact alarm access the next check is armed at most ten minutes ahead. Settings says
  “Nudges can be up to ~10 min late — tap to allow exact times”. Android can defer a check
  longer in idle mode. Without notification access only home lines remain.
  There is no morning wake-up alarm. A session's title or
  text is never logged: the now-playing metadata comes from the system's notification listener, and
  session data goes nowhere beyond the OpenCode calls described below. The short follow-up lines
  he sends are counted on the phone to offer as reply chips, are never sent anywhere except as the
  follow-up he taps, never reach telemetry or logs, and are cleared from Settings › Advanced.
- Icon packs,
  news/feed, accounts, ads, network beyond Bing wallpaper, GitHub's releases API and Opagent's own
  release APK (self-update only, Settings › Updates and its `update/` package), OpenRouter (Jev +
  DeepSeek, only with the user's own key), the user's own OpenCode server — only the https address
  and password entered in Settings → OpenCode, plain-https GETs (plus `/api/event` SSE while on
  screen) plus exactly five POSTs (a form answer, a permission decision once or reject — never
  "always" — a session create, a prompt / follow-up prompt, and a hold-to-stop interrupt),
  only on a press: Send, Deny, a full approve-hold or stop-hold on the docket, or Ask's Send with
  OpenCode chosen — EXCEPT the home refresh (off switch in Settings › OpenCode › Phone tools; one
  word, `refresh`; at most 24 a day), with Basic auth; plus the client-MCP WebSocket (`/api/experimental/client-mcp`,
  wss, saved server only, saved pair only, only while Opagent is on screen, on by default and
  answering only the phone tools the owner has left on and permitted); the owner's own hub
  (Settings › Hub address and device token, `https` only, stored in `Prefs` only; `GET /health` and
  `POST /v1/sync` plus `/v1/notes` and its audio and item routes with the token only in the Authorization header to that address; background sync
  with WorkManager, no foreground service, and background location only with
  `ACCESS_BACKGROUND_LOCATION`; the snapshot carries no notification or message text; lines go to
  `tidbits.json` and events stay in the phone's own `hub_events.json` queue until a 200); and the diagnostics
  endpoint baked in by release CI (`FOLIO_DIAGNOSTICS_URL`; crash reports, errors and start-up time
  only, no content, no keys; off via Settings › Advanced › Diagnostics). Phone tools mostly read;
  two (`settings_set`, `layout_set`) change Opagent's own settings and layout through an explicit
  allowlist (`home_style`, `motion_speed`, `show_clock`, `ask_provider`, `pass_held`, the four dock
  pins and hidden apps). The connected hub (e.g. `https://hub.example`) can change Opagent's
  settings and layout through those same tools and allowlist, logged as Hub with Undo.
  `hub_receipts.json` keeps IDs, results, times and acknowledgement state, never payloads.
  No tool acts outside Opagent: no other app, no Android setting, no
  message, no money. Never settable by any tool, now or later: the OpenCode address or password,
  the hub address or token, any key, `automatic_updates` and anything under Updates, diagnostics,
  the phone-tools master switch and per-tool switches, and every home-refresh field
  (`homeRefresh`, its counters and timestamps). Phone tool results never reach logs, telemetry or
  prefs: only the tool's name and call time are stored, and no tool ever returns the OpenCode
  address or password, the hub address or token, the OpenRouter key or any token. Stored on the
  phone: lines an agent sends with `home_show` or the hub syncs in `tidbits.json` to be drawn, the
  hub's event queue and config in `hub_events.json`/`hub_config.json` and its sync state in
  `hub_state.json`, and the last 20 agent changes in their own `folio_agent_changes` DataStore
  (time, tool, a human line with setting names and app labels only, and undo data); none reach
  logs or telemetry. Health Connect is read on-device only, only with the owner's grants in
  Settings › Health: sleep, steps, heart and workouts never reach logs or telemetry, and only
  readings, times and an exercise session's own title and type go to the owner's own hub and
  allowed agents. Gym Finish can separately save the session times as strength training with
  `WRITE_EXERCISE`. The hub workout plan and open log are cached in `hub_gym.json`.
- Never write that URL in code, tests, docs or commits. Never build an API key or server credential
  into the APK or CI: the repo and its Releases are public.
- The OpenRouter key is pasted in Settings → Advanced → Jev and lives only in `Prefs`; the OpenCode
  address and password are entered in Settings → OpenCode and live only in `Prefs` too (Basic auth;
  any other scheme is refused before anything is saved); No cleartext anywhere:
  `res/xml/network_security_config.xml` is the `base-config cleartextTrafficPermitted="false"` rule
  alone (no `*.ts.net` exception).
- `ACCESS_NETWORK_STATE` is declared here in Opagent's own manifest and read by
  `data/Connectivity.kt` alone: the OpenCode poll stops while there is no network and backs off
  while the link fails. It reads the default network's capabilities only — no data, nothing logged.
- `ACCESS_BACKGROUND_LOCATION` is shared by Settings › Hub and Places: Play Services geofences
  notice arrivals and departures only with precise and background grants. The hub's background sync
  reads location only when "Allow all the time" is granted, never message text, and nothing is
  logged. The Settings › Hub row asks for fine location first, then opens App info for this.
