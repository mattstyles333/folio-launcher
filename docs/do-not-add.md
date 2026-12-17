# Opagent — non-goals

The full "do not add" list. The short form and its pointer are in `AGENTS.md`; this is the detail.

## Do not add

- Car surfaces: Android Auto, the car board and Call OpenCode were removed in 2.8.0. Do not bring
  them back, and do not add any of the things they needed: no widget host (nothing is ever drawn on
  the home screen), no overlay permission (`SYSTEM_ALERT_WINDOW` is not declared), no foreground
  service, no media3, and no car templates or microphone (no `RECORD_AUDIO`, no voice search beyond
  the session's empty default). Opagent posts no notification of its own, and a session's title or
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
  answering only the phone tools the owner has left on and permitted); and the diagnostics
  endpoint baked in by release CI (`FOLIO_DIAGNOSTICS_URL`; crash reports, errors and start-up time
  only, no content, no keys; off via Settings › Advanced › Diagnostics). Phone tool results never
  reach logs, telemetry or prefs: only the tool's name and call time are stored, and no tool ever
  returns the OpenCode address or password, the OpenRouter key or any token. The one exception to
  "not stored": lines an agent sends with `home_show` are kept on the phone in `tidbits.json` to
  be drawn, and never reach logs or telemetry.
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
