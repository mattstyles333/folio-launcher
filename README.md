# Opagent

An Android 12+ (API 31) home-screen launcher, sideload only. Idle is a print: a Bing photograph or your own, with a quote above the clock. With your own OpenCode server connected, the pass of its sessions is one swipe to the right of the photograph. Apps are four icons, a Search pill and a pull-up grid. The ringer is the theme: **Sound** is full colour, **Vibrate** half saturation, **Silent** black and white. No ads, no feed, no account.

Primary device: Galaxy S23 on Android 14+ (6.1", 1080×2340, 120 Hz AMOLED, centre punch-hole); requires Android 12+.

## Install

Sideload from [GitHub Releases](https://github.com/mattstyles333/folio-launcher/releases). The APK is `folio-X.Y.Z.apk`, signed with the Opagent release key.

Certificate SHA-256:

```
C3:BD:A2:A1:0C:A2:66:0B:D2:36:42:06:39:94:3A:A7:7F:02:16:C4:71:84:EE:E7:A5:67:44:13:95:31:74:B4
```

[Obtainium](https://github.com/ImranR98/Obtainium) can watch that same repo and apply later updates; have it filter APKs by the regular expression `^folio-.*\.apk$`. Builds **v1.2.7 and earlier** used the debug key — uninstall those before installing 1.2.8+, then press Home and pick **Opagent**.

From source:

```bash
[ -n "${JAVA_HOME:-}" ] || { jdk=$(mise where java 2>/dev/null) || jdk=; [ -z "$jdk" ] && [ -x "$HOME/.local/opt/jdk-17/bin/java" ] && jdk="$HOME/.local/opt/jdk-17"; export JAVA_HOME="$jdk"; }
[ -n "${ANDROID_HOME:-}" ] || ANDROID_HOME="${ANDROID_SDK_ROOT:-$([ -d "$HOME/Android/Sdk" ] && echo "$HOME/Android/Sdk" || echo "$HOME/.android-sdk")}"
export ANDROID_HOME
./gradlew :app:assembleRelease
```

`assembleRelease` needs `keystore.properties` (copy `keystore.properties.example`).

## Use

| Gesture | What |
|---|---|
| Tap Search | Spotlight finds apps, forgives one typo, answers maths, units and time zones offline. With a key, Jev routes to app, web, answer, Ask or Spotify. |
| Triple-tap print, or long-press Search | Ask: Grok, ChatGPT, Gemini, Claude or OpenCode. Settings → Ask picks one. With OpenCode chosen, pick a project and Send starts a session there. |
| Swipe left / right on home | Print style: AI app / Google Search. Sessions style: left for pass, right for Google; on pass, right returns. |
| Drag the four icons up | App sheet, most-used first. Short swipe peeks; pull further to scroll. Swipe an icon right to hide; long-press for shortcuts and App info. |
| Long-press one of the four icons | Pin an app in that slot; drag to reorder. Settings → Advanced → Reset pins fills the four from use again. |
| Swipe down on print | Android notification shade. |
| Double-tap print | Next Bing print and quote; on Your photos, the next photo. |
| Tap a session or ticket | Open its docket: answer questions, Deny, hold to approve once, send a follow-up, hold to stop, or Open in OpenCode. |
| Swipe a waiting ticket right | Answer a Yes/No or first-choice question after a 3 s Undo; swipe left to decline a Yes/No. |
| Tap HOLD on the pass | Hold incoming asks under a clip. The oldest waiting ticket past 15 minutes buzzes through as RUSH. |
| Hold a session mark, headline or row | Open that session straight in OpenCode; without the app, open its docket instead. |
| Long-press print, quote or session rail | Cycle Sound → Vibrate → Silent and develop the new grade. |
| Long-press the clock | Settings: choose a photo or up to 30 rotating Your photos. |
| Plug in | Charge oval around the clock fills; green on Sound, closed at 100%, also shown at 15% or below unplugged. |
| Music strip | Previous, play, next above the four icons. Play starts Spotify if nothing is playing; long-press play opens the player. |
| Settings → Home | Print or Sessions; Sessions makes the pass a second page one swipe right, Print the photograph only. |
| Settings → Motion | Cycle Calm, Normal or Lively pass motion. |
| Settings → Hidden apps / Advanced | Unhide apps; Advanced has Jev, Diagnostics and Reset pins. |

A session that starts needing you while Opagent is showing buzzes once; it won't buzz again for the same session until it stops needing you and asks again.

Quotes sit above the clock, one line a day from an on-device bank; with a key, Jev picks one to suit a new Bing print. While the server is offline or not answering, the last board stays dimmed with "last seen". In Sessions style the pass is one swipe to the right of the photograph; the photograph is home on every start, and a refused password opens on the pass.

## OpenCode

Connect your own OpenCode server in Settings → OpenCode. In Sessions style the pass is one page to the right: waiting tickets, running rows with live tool activity and to-do progress, finished rows. The Pulse Rail sits where the quote was, with a line for the first session and up to eight solid marks; tap a mark for its docket or hold it to open straight in OpenCode.

The docket is a bottom sheet showing ASKS and LAST SAID. Answer questions, Deny, or hold to approve once (never "always"); send a follow-up, hold to stop a running session, or open it in OpenCode. A waiting ticket's simple question can be swiped, with 3 s Undo. When the last waiting or running session clears while the pass page is on screen, it shows "Service." once a day.

Opagent reads only while it is on screen, and writes only on a press — five kinds of POST (form reply, permission reply, session create, prompt or follow-up, interrupt), each sent once and never retried — EXCEPT the home refresh (off in Settings › OpenCode › Phone tools; one word, `refresh`; at most 24 a day), which uses the session-create and prompt POSTs to let your own agent dress the home. Detail: [docs/opencode.md](docs/opencode.md).

## Safe mode

If Opagent dies twice in a row while starting, the next start opens a bare safe-mode home with app search, **Update Opagent**, **App info**, **System settings** and **Try normal mode**. Safe mode ends when a start stays up or an update installs. A bad release can be pulled on GitHub (mark prerelease or delete); a phone drops it at its next check. Detail: [docs/system.md](docs/system.md).

Phone tools (Settings → OpenCode → Phone tools, on by default) let your agents ask this phone for its status, location, calendar, notifications, clipboard, apps, settings or media, see Opagent's own screen, set short lines for the home, and change Opagent's own settings and layout through an allowlist. Each tool has its own switch, every change is logged in Settings with an undo, and tools are reachable only while Opagent is on screen.

## Permissions

First launch: **Set as Home**; today's Bing print loads itself; one **Allow** walks Do Not Disturb, usage access and notification access. Skip any; they stay in Settings.

| Access | Why | Optional? |
|---|---|---|
| Internet | Bing prints, Jev/DeepSeek with your key, your OpenCode server, GitHub updates, diagnostics. | Required for features; no key, no OpenRouter calls. |
| Network state | Stops OpenCode polling offline and backs off on failure; capabilities only. | Required (declared), no data. |
| Install updates | Settings → Updates checks, downloads, verifies and installs releases; install permissions. | Optional switch; buttons work by hand. |
| Photos | Choose photo or Your photos (up to 30); keeps print-sized copies, never your library. | Optional. |
| Do Not Disturb | Silent sets and restores your DND policy; without it Silent still looks silent. | Optional, asked once. |
| Usage access | Recent opens (about ten days) rank the app sheet and rail. | Optional, asked once. |
| Notification access | Spotify controls on the print; Settings → Now playing. | Optional. |
| Location, Calendar | Phone tools only: read when one of your agents asks, while Opagent is on screen. | Optional, on by default. |

What leaves the phone: [docs/search-and-ai.md](docs/search-and-ai.md) for search, Jev and Ask, and [docs/opencode.md](docs/opencode.md) for your OpenCode server; diagnostics and updates are in [docs/system.md](docs/system.md).

## Build

JDK 17, Android SDK 37 (compile) / 35 (target).

```bash
./gradlew :app:compileDebugKotlin :app:lintDebug assembleDebug assembleRelease
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`. See `AGENTS.md` if you are a coding agent working in this tree.

## Docs

- [docs/home.md](docs/home.md) — home, gestures, touch rules, accessibility.
- [docs/opencode.md](docs/opencode.md) — OpenCode reads, writes, docket, Ask with OpenCode.
- [docs/search-and-ai.md](docs/search-and-ai.md) — local search, Jev, Ask providers, what leaves the phone.
- [docs/system.md](docs/system.md) — updater, safe mode, diagnostics.
- [docs/build-and-release.md](docs/build-and-release.md) — toolchain, signing, releases.
- [docs/hard-rules.md](docs/hard-rules.md) — the two absolutes.
- [docs/do-not-add.md](docs/do-not-add.md) — the non-goals list.

## License

MIT. See `LICENSE`.
