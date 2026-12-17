# Opagent — updates, safe mode and diagnostics

What keeps the phone starting and up to date: the self-updater and its automatic rules, the crash-loop
guard, and the diagnostics that carry names and codes only.

## Architecture

| Area | Where |
|---|---|
| Safe mode | `safemode/` — `StartLedger` (the start ledger: its own `folio_safe_mode` SharedPreferences, `commit()`, independent of DataStore, read and written first in `FolioApp.onCreate`), `decideStart` (the pure decision), `SafeModeHome` (the bare home) and `BareApps` (its own `LauncherApps`/`PackageManager` query). |
| Diagnostics | `app/src/main/java/com/folio/launcher/telemetry/`, installed first in `FolioApp.onCreate` as service `folio`. Endpoint = release `BuildConfig.DIAGNOSTICS_URL` (from the release CI variable `FOLIO_DIAGNOSTICS_URL`; `""` in debug and local builds) unless Settings › Advanced › Diagnostics (`Prefs.diagnostics`, on by default) is off; `FolioApp.diagnosticsEndpoint`. Bare mode uses the Settings › Advanced › Diagnostics copy the last healthy start left in the safe-mode ledger. Events: `home.start` (start_ms), `safe_mode.enter` (failures), `bing.fetch_failed` (what + http_status), `jev.error` (call + http_status/type), `opencode.error` (call + http_status/type), `opencode.answer` (kind + result + http_status), `opencode.ask` (result + http_status; never the text or a project), `prefs.corrupt` / `usage.corrupt` (type: a store file that couldn't be parsed started over empty), `prefs.decode_failed` (type), crashes and previous exits (ANR, native). Reports carry event names, codes and stack traces, tagged with app version, phone model, Android version and a random install ID; local and debug builds have no endpoint and send nothing. Names and codes only — never typed text, answers, prompts, keys or URLs. |

### Updates

- `update/` — Settings › Updates (one "Automatic updates" switch, one status line and three icon
  buttons: check, download, install): `UpdateRules` (pure: the panel's status line and which button
  can run, tag/version rules, the Automatic decision, candidate and verify decisions),
  `ReleasesClient` (GitHub `releases/latest` and the release's `folio-X.Y.Z.apk`, https only, 60 MB
  cap), `ApkVerifier` (sha256, archive versions, signer), `ApkInstaller` (a PackageInstaller session
  for Opagent itself), `UpdateStore` (its own `folio_update` SharedPreferences, `commit()`), and one
  `UpdateController` (the panel's `StateFlow`) created in normal **and** bare mode.
- Two normal permissions support self-update: `REQUEST_INSTALL_PACKAGES` (Android asks once; the
  install button opens "Install unknown apps" for Opagent) and
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (Opagent updating itself may install without the
  per-release dialog). Nothing installs unless the downloaded APK's SHA-256 matches the release's,
  its package name is Opagent's, its versionCode is higher, its versionName is the release tag's,
  and its signing certificate is Opagent's own.
- The switch is the whole automatic policy. On, Opagent checks once a calendar day on resume,
  downloads and verifies a newer release, and installs it by itself when every rule-6 condition
  holds. Off, nothing runs by itself and the three buttons are the only way in.
- The check button asks GitHub at any time, whatever the switch says, with no once-a-day bar; the
  download button fetches and verifies the newer release it already knows; the install button
  installs the verified file (rule 8's recheck first), and the one-time "install unknown apps" allow
  is the only step it opens the system for. While a step runs, its button shows a spinner and none
  of the three responds.
- Automatic installs by itself when every rule-6 condition holds: the switch on, the verified
  candidate's tag first seen at least 6 h ago, `ACTION_SCREEN_OFF` received by the controller's
  runtime receiver (re-checked with `PowerManager.isInteractive` right before the commit), no
  automatic attempt ever made for that versionCode, no live session, and the install permission —
  one attempt per versionCode, ever.
- That check runs while a candidate is ready too: the candidate survives only while GitHub still
  names its tag with the same digest, a higher release replaces it (its 6 h starts then), and a
  pulled, changed or older release drops it silently without spending an attempt.
- The automatic trigger asks GitHub once more immediately before it installs (a failed ask waits 60
  minutes, stored).
- The system's "Tap to finish the update" sheet rechecks too: one `releases/latest` ask before it opens,
  and the tap launches it only while GitHub still names the tag and digest the session was built from
  (not whatever candidate is current), and only from a caller still at least started. A pulled or
  replaced release (a different tag or digest, or a 404) abandons the session, deletes the file and
  says "<version> was pulled; nothing installed."; a session the system won't abandon keeps the tap
  blocked ("Couldn't cancel the old update; try again."); an ask that fails (offline, 403) launches
  and abandons nothing and keeps the confirmation for another tap. A check that finds a newer
  candidate gives up the old session and confirmation before it downloads, and a resume whose session
  the system no longer has drops the waiting confirmation.
- The non-exported install-status receiver records the result, judged again at the next start.
- A non-exported `AfterUpdateReceiver` for the system's `MY_PACKAGE_REPLACED` starts MainActivity
  (explicit, with `AfterUpdateReceiver.EXTRA_AFTER_UPDATE`) only while Opagent is the default Home
  app, the screen is off, and `HomeInFront` says Opagent's home was the screen that went to sleep (its
  own small SharedPreferences flag: set in `MainActivity.onStop` when the display is off, cleared on
  every `onStart`, bare mode included, and written by the automatic install in `UpdateController` —
  from the in-memory `homeStarted` — immediately before it commits, so the disk beats the process
  kill; consumed by the start): an install force-stops Opagent and leaves no Home task, so that
  instance (marked by the extra plus a one-shot flag in the receiver, decided once at create from a
  null saved state) lives like any MainActivity until a create without the mark finishes it with
  `finishAndRemoveTask()`, and an `onNewIntent` carrying the system's own Home start clears the mark
  so it is never finished later. With the screen on, or with another app in front when the screen
  went off, nothing is started.
- The bare home's Update Opagent button is an explicit ask that checks, downloads, verifies and
  installs a newer release whatever the Updates mode is; if Opagent lacks the unknown-sources
  allow it opens that screen for Opagent first, otherwise it checks/downloads/installs in one ask
  (or finishes a waiting confirmation), with the same plain status line as Settings.
- Diagnostics aside, Settings › Updates is the only destination besides Bing, OpenRouter (only
  with a key) and the user's OpenCode server: GitHub sees the phone's address and that Opagent
  asked — no account, no data, no other URL. With Automatic off, nothing runs by itself; the Settings check, download and
  install buttons still contact GitHub when pressed, and the bare home's Update Opagent asks once
  too.

## Safe mode

- **Safe mode** is the crash-loop guard. The ledger is judged first in `FolioApp.onCreate`, before
  Telemetry and before anything else is constructed, and it can never itself cost a start: any
  failure, including a ledger write the disk refused, runs that start normally.
- An arm is taken at the process start and at every `MainActivity.onCreate`; a counted failure is a
  crash-kind death within 20 s of the latest arm — our uncaught-exception mark (chained in front of
  Telemetry's handler, which still runs) or an `ApplicationExitInfo` record for a crash, native
  crash, ANR or initialisation failure.
- A death later in the process's life never counts, nor do force-stop, a user or system kill, low
  memory, an update, a bound dependency dying or a normal background death, and a changed
  versionCode starts the count over.
- A start is healthy 20 s after an activity create with the process still alive (one process-wide
  tick, re-armed by each create and not cancelled on stop); that sets the count to 0 in normal mode
  and copies Settings › Advanced › Diagnostics into the ledger, so bare mode honours the switch
  without reading DataStore.
- Two counted failures in a row open the bare home (`SafeModeHome`: a plain dark screen with a
  search field over the installed apps and four actions — **Update Opagent**, **Try normal mode**,
  **App info** and **System settings**), which stays until "Try normal mode" (one failure counted,
  then the process restarts; if the ledger write fails the home stays up and says so) or a version
  update. When Opagent crashes, Android also clears it as the phone's default Home app, so the next
  Home press may ask which Home app to use — pick Opagent again; after two failed starts it opens
  in safe mode.
- Bare mode composes `SafeModeHome` instead of the normal tree and touches no ViewModel or prefs;
  `FolioApp` starts only Telemetry, `RingerController`'s restore of the user's own DND policy and
  the updater (which checks and downloads there, and whose "Update Opagent" button — an explicit ask,
  whatever the mode — checks, downloads, verifies and installs a fixed release), so a crash loop can
  never leave the phone silenced and a fixed release can be ready. CI's "Version bump" step fails a PR whose versionName moved
  without a higher versionCode.
