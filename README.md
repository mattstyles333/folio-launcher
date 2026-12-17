# Opagent

An Android home screen. Idle is a photograph — or, with your own OpenCode server connected and something waiting or running, the pass of its sessions; the photograph comes back 30 s after the last one finishes (Settings → Home switches the pass off). Apps are four icons, a Search pill, and a pull-up grid. The ringer is the theme: **Sound** is full colour, **Vibrate** is half the saturation, **Silent** is black and white.

No ads, no feed, no account. Sideload only.

**Primary device:** Galaxy S23 on Android 14+ (6.1", 1080×2340, 19.5:9, 120 Hz, centre punch-hole).

Requires Android 12 (API 31)+; built and tested for Android 14+ on the S23.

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

`assembleRelease` needs `keystore.properties` (copy `keystore.properties.example`). Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Use

| Gesture | What |
|---|---|
| Tap Search | Spotlight: apps by name, a word's start or initials, and a typo forgiven ("spitify" finds Spotify; when only a typo matches, Enter searches the web). With an OpenRouter key (Settings → Advanced → Jev), Jev reads what you type and offers one route: the app you meant ("trains" → Trainline), the web, a one-line answer, your Ask app, or Spotify. Enter follows it. Something you searched earlier this session comes back at once. |
| Triple-tap the print, or long-press Search | Ask: Grok, ChatGPT, Gemini, Claude or OpenCode. Settings → Ask picks which. With OpenCode chosen and your server connected (Settings → OpenCode), the overlay also shows up to four projects — the last path segment of the folder of each recent session (or "<parent>/<last>" when two match; worktrees and temp folders are left out), newest first, the first picked when the overlay opens — and **Send** starts a **new session there** with what you typed as its first message: "Started in `<project>`." holds for a moment, then the overlay closes and the rail shows the session by its usual rules once it is working. The server's own default agent and model run it. What it says when it doesn't: "Couldn't reach OpenCode." (nothing was created), "OpenCode refused that (`<status>`).", "Couldn't tell if it started. Check the rail." (the create's reply was lost and one read by its id couldn't confirm it), "Started an empty session in `<project>`; OpenCode refused the message (`<status>`).", "Started an empty session in `<project>`; the message didn't go.", "Started in `<project>`, but couldn't tell if the message arrived. Check the rail.", and "OpenCode refused the password. Fix it in Settings." A pick that drops off the list asks to be picked again; a server changed since the overlay opened says "OpenCode's address changed. Open Ask again." No projects yet: "Open OpenCode to start a session." Typing nothing and swiping left, or the Open OpenCode chip, still opens the app. |
| Swipe left on the print | Open the chosen AI app |
| Swipe right on the print | Google Search |
| Drag the four icons up | App sheet — follows your finger. A short swipe peeks the most-used apps in thumb reach; pull further to scroll. Most used first. Other launchers stay out of the grid; search still finds them. Swipe an icon right to hide it. Long-press an icon in the sheet or search for its shortcuts (say, a new incognito tab or a recent chat; while Opagent is your Home app) and App info. |
| Long-press one of the four icons | Pick an app to pin in that slot. Long-press and drag to reorder. Settings → Advanced → Reset pins: the four fill from use again. |
| Swipe down on the print | Notification shade |
| Double-tap the print | Next Bing photograph + next quote; on your own photos (Settings → Your photos), the next of them |
| Tap a session | Whenever the photograph is home (Print style, or Sessions with nothing waiting or running), with an OpenCode server set up (Settings → OpenCode), the quote's place shows your sessions while there are any: one line for the first (`title · working · 4m`), a short mark for each (up to eight; a failed one is red). A tap opens that session's docket — a bottom sheet in the pass's look, most of the screen at most, with the home dimmed above it: the docket number, the name in serif, the ticking meta line, then **ASKS** and **LAST SAID** (what it last said, and what it is asking when it needs you), with **Open in OpenCode** and Send pinned at its foot (for a permission, Deny and the approve control are pinned instead, and **Open in OpenCode** sits under the request). Questions are answered there: a full-width row per option, a box for text, Yes/No, several questions numbered ("2 of 3"), each ticked once it has an answer and "optional" where the server lets it be skipped, and Send says what it is waiting for — "Answer 1 more", "Fix answer 2" for a value a field can't take, or "Pick an answer" on a single question — so a tap on it brings the question holding it up into view instead of sending. When it asks for permission, press Deny or hold **Hold to approve once**: it says **Read it first** until the end of the request has been on screen (a tap on it scrolls there), and a tap alone on that control never approves — Opagent never sends "always", and a request it couldn't show in full says "Open it in OpenCode to approve." and can only be denied here. Every press acts on what was on screen when the finger went down: if the request changed on the server in between, nothing is sent and the docket says so. The line peeks at the first. Drag the sheet down, tap the dimmed home or press Back to close it. |
| Settings → Home | **Print** (the photograph) or **Sessions** (the pass while agents work, the photograph when idle): under the clock, waiting tickets, then running rows, then finished ones, in that order — a running row's line is teal: its to-do count and a growing fill when the session has one, a slow band when it doesn't — home never scrolls, and a "+N more" row opens the board that does. Tap the row to switch; it says "Print · connect OpenCode for Sessions" and does nothing until an OpenCode address and password are saved. Left alone, Sessions comes on by itself once OpenCode is connected. While your server is offline or not answering, the pass and the rail dim, their timers and ages hold at the last read, and one quiet line — in the pass's header, or under the rail or the quote — says "Offline · last seen 4m ago" or "OpenCode not answering · last seen 4m ago"; it goes when the server answers. |
| Long-press the print, the quote or the session rail | Cycle Sound → Vibrate → Silent (sets the real ringer; media stays on). Next grade develops from your finger; on the pass a soft wash spreads over its ground instead, and the date line ends **· Vibrate** / **· Silent** until the ringer moves (a hardware change only moves the mark). |
| Long-press the clock | Settings — pick your own photo here too, or up to 30 that take turns, one a day (Your photos). With Show clock off, long-press where it sat. |
| Plug in | Hairline oval around the clock fills with charge. Green on Sound. Closed at 100%. Same oval when the battery is at 15% or below, even unplugged. |
| Music | Previous / play / next above the four icons, always there. Tap play to pause, or to start Spotify if nothing is playing; long-press play opens the player (Spotify if there is none). |
| Settings → Hidden apps | Unhide. |
| Settings → Advanced | **Jev**, **Diagnostics** and **Reset pins**. |

A session that starts needing you while Opagent is showing buzzes once; it won't buzz again for the same session until the session stops needing you and asks again later.

Quotes sit above the clock — one short line a day, from an on-device bank. A new Bing print turns the page; with an OpenRouter key, Jev picks the line that suits the photograph (only its Bing title and caption are sent). Whenever the photograph is home, with an OpenCode server set up and at least one session row to show, your sessions take that line's place instead; with no rows the quote comes back, and while the server isn't answering the last board it sent stays on the rail (aged as of that read) rather than going back to the quote. Opagent opens on the last sessions it read — the board is kept on disk, so an unlock or a restart starts on the pass (or on a rail of finished rows over the photograph), never the photograph for a moment first — and this start's first read updates those rows in place; a board more than two minutes old stands still, its timers at the last read, until that read lands. In Sessions style the pass stays up while the server is out — dimmed, with "last seen" — and only once nothing is waiting or running (30 s after the last of them finishes; while the server is out, nothing was as of the last read) does the photograph (with that rail) come back. The print itself refreshes on the first unlock after midnight (a new Bing, or the next of your photos, offline); Settings → Previous print goes back one.

## Safe mode

If Opagent dies twice in a row while starting, the next start opens a bare safe-mode home instead of the normal one. It has a search over your installed apps, **Update Opagent**, **App info**, **System settings**, and **Try normal mode** — which counts one failure, so a start that dies again comes straight back here. **Update Opagent** checks GitHub, downloads, verifies and installs a newer release whatever the Updates mode is (it opens "Install unknown apps" for Opagent first if that allow is missing), with the same plain status line as Settings. Safe mode ends when a start stays up, or when you install an update. Nothing else of Opagent starts while it is on (the ringer's restore of your Do Not Disturb policy still does, so a crash loop can't leave the phone silenced; the updater still checks and downloads in the background, so a fixed release can be ready). A bad release can't lock you out of your phone: mark it prerelease on GitHub (or delete it) and it leaves the latest release, and any phone that already downloaded it drops it at its next daily check or just before an automatic install, whichever comes first.

When Opagent crashes, Android also clears it as the phone's Home app, so the next Home press may ask which Home app to use: pick Opagent again to continue, and after two failed starts it opens in safe mode.

## Permissions

First launch: **Set as Home**. Today's Bing print loads itself. Then one **Allow** walks Do Not Disturb, usage access, and notification access for Spotify (find Opagent, switch on, Back). Skip any; they stay in Settings.

| Access | When |
|---|---|
| Internet | Bing prints (Bing's crop at the print's size, about 0.6–0.8 MB each; the 3.6 MB UHD original only if that fails). With an OpenRouter key: what you type in search goes to Jev with your app list (labels and package names, most-used first), and a one-line answer is written by DeepSeek V4.1 Flash from what you typed. Opening search sends OpenRouter one small request carrying only the key (at most once a minute), so the connection is open before you type. No key, no calls. With your OpenCode server's https address and password entered in Settings → OpenCode (Connect checks both before saving them), Opagent reads your sessions from that address — the session list, what's running, and any question or permission waiting — with the password in the Basic auth header. It sends exactly four POSTs, each only on a press: from the docket, Send on a question (that form's answers, as it asked them), Deny, or a full hold on **Hold to approve once** (a permission decision of once or reject, never "always"); from Ask's **Send** with OpenCode chosen, a session create in the project you picked, then the prompt with what you typed as its first message. Each is one request, sent only after checking the form or request is still waiting and still shows what you saw; a tap alone on the approve control sends nothing, because approving needs the hold. Each carries an id Opagent makes, so a lost create reply is settled by one read of its id, never a second send; the folder's path is the only other thing sent. It reads only while Opagent is on screen (home or its Settings), never in the background: at once, then every five seconds while the server answers and backing off 5 → 10 → 20 → 40 → 60 s while it doesn't (the full session list every sixth, the questions and permissions every third); with no network at all the board poll stops until one comes back, the docket's own read unchanged. A peek card reads, for its one session, the newest assistant message and any question or permission waiting (three GETs, again every five seconds while the docket is open, never once it is closed or Opagent is off screen). A refused password stops the reads until Settings → OpenCode saves a pair OpenCode accepts. Any other scheme is refused before anything is saved, and nothing at all is sent until both are set. Release builds also send crash reports, errors and start-up time (event names, codes, stack traces; tagged with app version, phone model, Android version and a random install ID; never what you type or say, answers or keys) to the maintainer's diagnostics endpoint, set at build time from the CI variable `FOLIO_DIAGNOSTICS_URL`; Settings → Advanced → Diagnostics turns it off, and builds you make yourself send nothing. Settings → Updates is the only other destination: with **Automatic updates** on, once a calendar day it asks GitHub's releases API for Opagent's own latest release and, when that names a newer version with a `folio-<version>.apk`, downloads that APK (up to 60 MB) from GitHub, checks its SHA-256 against the release's and its signature against Opagent's, and hands it to Android to install by itself at the first screen-off six hours after that release was first seen — one automatic attempt per version, ever; with the switch off, the check, download and install buttons do each step by hand. While the switch is on, Automatic asks GitHub once more just before it installs, and a phone that already has the APK also re-asks once a day: a release marked prerelease or deleted is dropped at the next daily check or that last ask, whichever comes first, and nothing installs. What leaves the phone is the request itself: GitHub sees the phone's address and that Opagent asked; no account, no data, no other URL. Off stops automatic requests; the Settings check, download and install buttons still contact GitHub when you press them, and tapping **Update Opagent** on the safe-mode home asks once too. |
| Install updates | Optional, Settings → Updates. Two normal permissions: `REQUEST_INSTALL_PACKAGES` (Android asks once — the install button opens "Install unknown apps" for Opagent, and updates would otherwise need a prompt each time) and `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (Opagent updating itself may install without the per-release dialog). Nothing is installed unless the downloaded APK matches the release's SHA-256, Opagent's package name, a higher versionCode, the release's versionName and Opagent's own signing certificate. An update that installs with the screen off while Opagent's home was the screen starts Opagent again by itself (Android force-stops the app and leaves no Home task behind, so otherwise the phone's other launcher would be there on unlock); with the screen on, or with another app in front when the screen went off, nothing is started. |
| Network state | `ACCESS_NETWORK_STATE` is declared by Opagent itself. Opagent reads the default network's capabilities only, to stop polling your OpenCode server while the phone has no network and to back off while it fails to answer; nothing is logged. |
| Photo picker | Settings → Choose photo, or Your photos (up to 30; Google Photos shows there when it's the picker's cloud app). Opagent keeps its own print-sized copies, never access to your library. No broad storage. |
| Do Not Disturb | Optional. Asked once at onboarding. Silent still *looks* silent if you deny, until the ringer changes. |
| Usage access | Optional. Asked once at onboarding, or Settings → Better ranking. Recent opens (Android keeps about ten days), including before Opagent. |
| Notification access | Optional. Settings → Now playing. Needed for Spotify controls on the print. Opagent's switch greyed out? Android 13+ restricts it for APKs installed from a browser or file manager: Settings → Apps → Opagent → ⋮ → Allow restricted settings first. |

## Build

JDK 17, Android SDK 37 (compile) / 35 (target).

```bash
./gradlew :app:compileDebugKotlin :app:lintDebug assembleDebug assembleRelease
```

See `AGENTS.md` if you are a coding agent working in this tree.

## License

MIT. See `LICENSE`.
