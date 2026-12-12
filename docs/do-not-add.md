# Opagent — non-goals

The full "do not add" list. The short form and its pointer are in `AGENTS.md`; this is the detail.

## Do not add

Android Auto beyond the two doors in `car/` (Settings › Car): a sideloaded app gets no car screens
of its own — `androidx.car.app` templates need a Play install — so no templates and no microphone
(no `RECORD_AUDIO`, no voice search beyond the session's empty default). The media service
(`car/CarMediaService.kt`) and the mediaPlayback foreground service it becomes while playing are the
only media3 and foreground-service use allowed, the probe's `MessagingStyle` notification is the
only notification Opagent posts itself, and a session's title or text is never logged: outside Android
Auto's own browse lists, the now-playing metadata and the media notification the system posts while
it plays, session data goes nowhere, and the probe carries fixed test text only.

- Widget host beyond the one "Call OpenCode" holds (brief aa-2: `car/CallButton.kt` hosts the
  OpenCode app's own Start-call widget, unattached and listening only while a press is in progress,
  and nothing is ever drawn on the home screen; `SYSTEM_ALERT_WINDOW` is declared for it and is what
  lets a press from the car start the call, and it is the only overlay Opagent asks for), icon packs,
  news/feed, accounts, ads, network beyond Bing wallpaper, GitHub's releases API and Opagent's own
  release APK (self-update only, Settings › Updates and its `update/` package), OpenRouter (Jev +
  DeepSeek, only with the user's own key), the user's own OpenCode server — only the https address
  and password entered in Settings → OpenCode, plain-https GETs (plus `/api/event` SSE while on
  screen) plus exactly five POSTs (a form answer, a permission decision once or reject — never
  "always" — a session create, a prompt / follow-up prompt, and a hold-to-stop interrupt),
  only on a press: Send, Deny, a full approve-hold or stop-hold on the docket, or Ask's Send with
  OpenCode chosen, with Basic auth — and the diagnostics endpoint baked in
  by release CI (`FOLIO_DIAGNOSTICS_URL`; crash reports, errors and start-up time only, no content,
  no keys; off via Settings › Advanced › Diagnostics).
- Never write that URL in code, tests, docs or commits. Never build an API key or server credential
  into the APK or CI: the repo and its Releases are public.
- The OpenRouter key is pasted in Settings → Advanced → Jev and lives only in `Prefs`; the OpenCode
  address and password are entered in Settings → OpenCode and live only in `Prefs` too (Basic auth;
  any other scheme is refused before anything is saved); No cleartext anywhere:
  `res/xml/network_security_config.xml` is the `base-config cleartextTrafficPermitted="false"` rule
  alone (no `*.ts.net` exception).
- `ACCESS_NETWORK_STATE` is declared here in Opagent's own manifest (as well as by
  `androidx.media3:media3-common`) and read by `data/Connectivity.kt` alone: the OpenCode poll
  stops while there is no network and backs off while the link fails. It reads the default
  network's capabilities only — no data, nothing logged.
