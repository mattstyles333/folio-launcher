# Folio

An Android home screen. Idle is a photograph — or, with your own OpenCode server connected, the pass of its sessions (Settings → Home switches back). Apps are four icons, a Search pill, and a pull-up grid. The ringer is the theme: **Sound** is full colour, **Vibrate** is half the saturation, **Silent** is black and white.

No ads, no feed, no account. Sideload only.

**Primary device:** Galaxy S23 on Android 14+ (6.1", 1080×2340, 19.5:9, 120 Hz, centre punch-hole).

Requires Android 12 (API 31)+; built and tested for Android 14+ on the S23.

## Install

Sideload from [GitHub Releases](https://github.com/mattstyles333/folio-launcher/releases). The APK is `folio-X.Y.Z.apk`, signed with the Folio release key.

Certificate SHA-256:

```
C3:BD:A2:A1:0C:A2:66:0B:D2:36:42:06:39:94:3A:A7:7F:02:16:C4:71:84:EE:E7:A5:67:44:13:95:31:74:B4
```

[Obtainium](https://github.com/ImranR98/Obtainium) can watch that same repo and apply later updates; have it filter APKs by the regular expression `^folio-.*\.apk$`. Builds **v1.2.7 and earlier** used the debug key — uninstall those before installing 1.2.8+, then press Home and pick **Folio**.

From source:

```bash
export JAVA_HOME="${JAVA_HOME:-$(mise where java 2>/dev/null)}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
./gradlew :app:assembleRelease
```

`assembleRelease` needs `keystore.properties` (copy `keystore.properties.example`). Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Use

| Gesture | What |
|---|---|
| Tap Search | Spotlight: apps by name, a word's start or initials, and a typo forgiven ("spitify" finds Spotify; when only a typo matches, Enter searches the web). With an OpenRouter key (Settings → Jev), Jev reads what you type and offers one route: the app you meant ("trains" → Trainline), the web, a one-line answer, your Ask app, or Spotify. Enter follows it. Something you searched earlier this session comes back at once. |
| Triple-tap the print, or long-press Search | Ask: Grok, ChatGPT, Gemini, Claude or OpenCode. Settings → Ask picks which. With OpenCode chosen and your server connected (Settings → OpenCode), the overlay also shows up to four projects — the last path segment of the folder of each recent session (or "<parent>/<last>" when two match; worktrees and temp folders are left out), newest first, the first picked when the overlay opens — and **Send** starts a **new session there** with what you typed as its first message: "Started in `<project>`." holds for a moment, then the overlay closes and the rail shows the session by its usual rules once it is working. The server's own default agent and model run it. What it says when it doesn't: "Couldn't reach OpenCode." (nothing was created), "OpenCode refused that (`<status>`).", "Couldn't tell if it started. Check the rail." (the create's reply was lost and one read by its id couldn't confirm it), "Started an empty session in `<project>`; OpenCode refused the message (`<status>`).", "Started an empty session in `<project>`; the message didn't go.", "Started in `<project>`, but couldn't tell if the message arrived. Check the rail.", and "OpenCode refused the password. Fix it in Settings." A pick that drops off the list asks to be picked again; a server changed since the overlay opened says "OpenCode's address changed. Open Ask again." No projects yet: "Open OpenCode to start a session." Typing nothing and swiping left, or the Open OpenCode chip, still opens the app. |
| Swipe left on the print | Open the chosen AI app |
| Swipe right on the print | Google Search |
| Drag the four icons up | App sheet — follows your finger. A short swipe peeks the most-used apps in thumb reach; pull further to scroll. Most used first. Other launchers stay out of the grid; search still finds them. Swipe an icon right to hide it. Long-press an icon in the sheet or search for its shortcuts (say, a new incognito tab or a recent chat; while Folio is your Home app) and App info. |
| Long-press one of the four icons | Pick an app to pin in that slot. Long-press and drag to reorder. Settings → Reset pins: the four fill from use again. |
| Swipe down on the print | Notification shade |
| Double-tap the print | Next Bing photograph + next quote; on your own photos (Settings → Your photos), the next of them |
| Tap a session | In Print style, with an OpenCode server set up (Settings → OpenCode), the quote's place shows your sessions while there are any: one line for the first (`title · working · 4m`), a capsule for each (up to eight). A tap peeks at that session — what it last said, and what it is asking when it needs you — without leaving home; when it asks a question, answer it on the card (choose the options or type the text). Several questions are numbered ("2 of 3"), each gets a tick once it has an answer and says "optional" where the server lets it be skipped, and Send says what it is waiting for — "Answer 1 more", "Fix answer 2" for a value a field can't take, or "Pick an answer" on a single question — so a tap on it shows the question holding it up instead of sending; a fade at the card's foot and a scroll on to the next question say there is more below. When it asks for permission, press Deny or hold **Hold to approve once** (a tap does nothing, and Folio never sends "always" — if the request is too long to show in full, it can only be denied here). A press answers exactly what was on screen: if the request changed on the server in between, nothing is sent and the card says so. The peek's **Open in OpenCode** button opens it in the OpenCode app. The line peeks at the first. Tap outside the peek, drag it down or press Back to close it. |
| Settings → Home | **Print** (the photograph) or **Sessions** (the pass): under the clock, waiting tickets, then running rows, then finished ones, in that order — home never scrolls, and a "+N more" row opens the board that does. Tap the row to switch; it says "Print · connect OpenCode for Sessions" and does nothing until an OpenCode address and password are saved. Left alone, Sessions comes on by itself once OpenCode is connected. |
| Long-press the print, the quote or the session rail | Cycle Sound → Vibrate → Silent (sets the real ringer; media stays on). Next grade develops from your finger. |
| Long-press the clock | Settings — pick your own photo here too, or up to 30 that take turns, one a day (Your photos). With Show clock off, long-press where it sat. |
| Plug in | Hairline oval around the clock fills with charge. Green on Sound. Closed at 100%. Same oval when the battery is at 15% or below, even unplugged. |
| Music | Previous / play / next above the four icons, always there. Tap play to pause, or to start Spotify if nothing is playing; long-press play opens the player (Spotify if there is none). |
| Settings → Hidden apps | Unhide. |
| Settings → Car | **Send a test message in 10 s**: the one Android Auto surface a sideloaded app gets — a messaging notification the car shows, reads aloud and takes a spoken reply for. It needs **Android Auto → Developer settings → Unknown sources**, *and* message notifications on in Android Auto's own settings. Ten seconds after the tap the phone posts; the row says "Sent 14:02. It is in the phone's notifications; the car should show and read it." — a post on the phone, told apart from reception in the car — and then what the car heard, or that it was marked read. A post that never happened says why ("Notifications are off for Folio", "The Car notification channel is off for Folio", "Couldn't post: …"), a late one says how late, and a wait a restart cut short says "The test didn't run: tap again". Nothing is posted, and no timer runs, unless you tap it. |
| Settings → Car → **Car board** | The phone's own picture, made for a car screen that takes no touch — mirror the phone onto the box (or a USB-C to HDMI lead into its HDMI-in) and this is what the car shows. Landscape, large type, dark. On the left, the counts line ("2 NEED YOU · 3 RUNNING · 4 DONE · 1 FAILED", zero groups left out) and the queue: waiting (orange, with its wait), running (with its run and "+4 agents"), finished-unread ("12m ago"), failed; the page's own row is marked, and a queue too long to fit is windowed around it with "+N more". On the right, one session at a time: its title (two lines at most), "project · state · timer", the question it is asking — the header and the options as a numbered list, a permission's action, "more in OpenCode" when there is more — and **LAST SAID**: what it last said, fenced code blocks dropped for one "[code]" line, clipped with an ellipsis, never scrolled ("reading…" while the read is in flight, "couldn't read this one" when it failed), with a "3 / 7" page number. The board turns its own pages every 12 s (a waiting page stays 20 s); a tap on the phone's right half goes to the next page, the left half to the previous, and either restarts the timer; a session that newly needs you becomes the next page, and a page whose session leaves the queue moves on. Nothing running: the clock, large, and "Nothing on the pass". **Open in OpenCode** opens that session — the way to OpenCode's own voice call — and **Close** goes home; Back and Home leave it too. A read older than 15 s dims the board and the counts line becomes "last seen 34s ago". A refused password says so and leaves only Close. It needs OpenCode set up (Settings → OpenCode): without it the row says "Connect OpenCode first" and does not open. Nothing is read beyond the pass's 5 s read and a page's own peek read, both only while it is open. |

A session that starts needing you while Folio is showing buzzes once; it won't buzz again for the same session until the session stops needing you and asks again later.

Quotes sit above the clock — one short line a day, from an on-device bank. A new Bing print turns the page; with an OpenRouter key, Jev picks the line that suits the photograph (only its Bing title and caption are sent). In Print style, with an OpenCode server set up and something running, your sessions take that line's place instead; when nothing is running, or the server hasn't answered for a minute, the quote comes back. The Sessions style never falls back to it: its pass stays, dimmed, with "last seen" while the server is out. The print itself refreshes on the first unlock after midnight (a new Bing, or the next of your photos, offline); Settings → Previous print goes back one.

## Safe mode

If Folio dies twice in a row while starting, the next start opens a bare safe-mode home instead of the normal one. It has a search over your installed apps, **Update Folio**, **App info**, **System settings**, and **Try normal mode** — which counts one failure, so a start that dies again comes straight back here. **Update Folio** checks GitHub, downloads, verifies and installs a newer release whatever the Updates mode is (it opens "Install unknown apps" for Folio first if that allow is missing), with the same plain status line as Settings. Safe mode ends when a start stays up, or when you install an update. Nothing else of Folio starts while it is on (the ringer's restore of your Do Not Disturb policy still does, so a crash loop can't leave the phone silenced; the updater still checks and downloads in the background, so a fixed release can be ready). A bad release can't lock you out of your phone: mark it prerelease on GitHub (or delete it) and it leaves the latest release, and any phone that already downloaded it drops it at its next daily check or just before an automatic install, whichever comes first.

When Folio crashes, Android also clears it as the phone's Home app, so the next Home press may ask which Home app to use: pick Folio again to continue, and after two failed starts it opens in safe mode.

## Permissions

First launch: **Set as Home**. Today's Bing print loads itself. Then one **Allow** walks Do Not Disturb, usage access, and notification access for Spotify (find Folio, switch on, Back). Skip any; they stay in Settings.

| Access | When |
|---|---|
| Internet | Bing prints (Bing's crop at the print's size, about 0.6–0.8 MB each; the 3.6 MB UHD original only if that fails). With an OpenRouter key: what you type in search goes to Jev with your app list (labels and package names, most-used first), and a one-line answer is written by DeepSeek V4.1 Flash from what you typed. Opening search sends OpenRouter one small request carrying only the key (at most once a minute), so the connection is open before you type. No key, no calls. With your OpenCode server's https address and password entered in Settings → OpenCode (Connect checks both before saving them), Folio reads your sessions from that address — the session list, what's running, and any question or permission waiting — with the password in the Basic auth header. The only things it sends are answers you press: Send on a question (that form's answers, as it asked them), Deny, or a full hold on **Hold to approve once** (a permission decision of once or reject, never "always"). Each is one request, sent only after checking the form or request is still waiting and still shows what you saw; a tap alone sends nothing. Ask's **Send** with OpenCode chosen sends two: it creates a session in the project you picked, then sends what you typed as its first message. Each carries an id Folio makes, so a lost create reply is settled by one read of its id, never a second send; the folder's path is the only other thing sent. It reads only while Folio is on screen (home or its Settings), never in the background: at once, then about every five seconds (the full session list every sixth, the questions and permissions every third). A peek card reads, for its one session, the newest assistant message and any question or permission waiting (three GETs, again every five seconds while the card is open, never once it is closed or Folio is off screen). A refused password stops the reads until Settings → OpenCode saves a pair OpenCode accepts. Any other scheme is refused before anything is saved, and nothing at all is sent until both are set. Release builds also send crash reports, errors and start-up time (event names, codes, stack traces; tagged with app version, phone model, Android version and a random install ID; never what you type or say, answers or keys) to the maintainer's diagnostics endpoint, set at build time from the CI variable `FOLIO_DIAGNOSTICS_URL`; Settings → Diagnostics turns it off, and builds you make yourself send nothing. Settings → Updates (Off, Ask or Automatic) is the only other destination: once a calendar day it asks GitHub's releases API for Folio's own latest release and, when that names a newer version with a `folio-<version>.apk`, downloads that APK (up to 60 MB) from GitHub, checks its SHA-256 against the release's and its signature against Folio's, and hands it to Android to install when you hold the row (Ask) or, on Automatic, by itself at the first screen-off six hours after that release was first seen — one automatic attempt per version, ever. Automatic asks GitHub once more just before it installs, and a phone that already has the APK also re-asks once a day: a release marked prerelease or deleted is dropped at the next daily check or that last ask, whichever comes first, and nothing installs. What leaves the phone is the request itself: GitHub sees the phone's address and that Folio asked; no account, no data, no other URL. Off sends nothing, except that tapping **Update Folio** on the safe-mode home asks GitHub once, whatever the mode is. |
| Install updates | Optional, Settings → Updates. Two normal permissions: `REQUEST_INSTALL_PACKAGES` (Android asks once — the row's tap opens "Install unknown apps" for Folio, and updates would otherwise need a prompt each time) and `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (Folio updating itself may install without the per-release dialog). Nothing is installed unless the downloaded APK matches the release's SHA-256, Folio's package name, a higher versionCode, the release's versionName and Folio's own signing certificate. An update that installs with the screen off while Folio's home was the screen starts Folio again by itself (Android force-stops the app and leaves no Home task behind, so otherwise the phone's other launcher would be there on unlock); with the screen on, or with another app in front when the screen went off, nothing is started. |
| Photo picker | Settings → Choose photo, or Your photos (up to 30; Google Photos shows there when it's the picker's cloud app). Folio keeps its own print-sized copies, never access to your library. No broad storage. |
| Do Not Disturb | Optional. Asked once at onboarding. Silent still *looks* silent if you deny, until the ringer changes. |
| Usage access | Optional. Asked once at onboarding, or Settings → Better ranking. Recent opens (Android keeps about ten days), including before Folio. |
| Notification access | Optional. Settings → Now playing. Needed for Spotify controls on the print. Folio's switch greyed out? Android 13+ restricts it for APKs installed from a browser or file manager: Settings → Apps → Folio → ⋮ → Allow restricted settings first. |
| Notifications | Optional, and only Settings → Car's test message posts anything. Android 13+ asks once, at that row's first tap; a refusal leaves the row saying "Notifications are off for Folio" (as a second line, under the last result) and nothing is scheduled. If you switch the **Car** channel itself off in system settings, the row says so instead of claiming a post. The reply you speak is the words Folio shows you back — kept in Folio's own settings for that row, never logged, never sent anywhere. There is no background work and no notification for anyone who never taps the row. |

## Build

JDK 17, Android SDK 37 (compile) / 35 (target).

```bash
./gradlew :app:compileDebugKotlin :app:lintDebug assembleDebug assembleRelease
```

See `AGENTS.md` if you are a coding agent working in this tree.

## License

MIT. See `LICENSE`.
