# Opagent — build and release

Toolchain, signing, the release build's constraints, and the tag flow that ships to the phone.

## Build

```bash
[ -n "${JAVA_HOME:-}" ] || { jdk=$(mise where java 2>/dev/null) || jdk=; [ -z "$jdk" ] && [ -x "$HOME/.local/opt/jdk-17/bin/java" ] && jdk="$HOME/.local/opt/jdk-17"; export JAVA_HOME="$jdk"; }
[ -n "${ANDROID_HOME:-}" ] || ANDROID_HOME="${ANDROID_SDK_ROOT:-$([ -d "$HOME/Android/Sdk" ] && echo "$HOME/Android/Sdk" || echo "$HOME/.android-sdk")}"
export ANDROID_HOME
./gradlew :app:compileDebugKotlin :app:lintDebug assembleDebug assembleRelease
```

JDK 17, AGP 9 (built-in Kotlin, no `kotlin-android` plugin), Gradle 9. minSdk 31 (Android 12+),
compileSdk 37 (latest AndroidX needs it), targetSdk 35. Release is signed with the Opagent release key
(`keystore.properties` locally, GitHub Actions secrets in CI). Output:
`app/build/outputs/apk/release/app-release.apk`. Release runs R8 (minify + resource shrink). Every
JSON decode uses the compile-time serializer (`decodeFromString<T>()`, or `T.serializer()`); keep it
that way — a reflective `serializer(KType)` lookup needs new keep rules. `profileinstaller` +
`src/main/baseline-prof.txt` precompile Opagent's code for sideloaded installs. Never commit
`keystore.properties` or the `.keystore`.

## Ship

The S23 is installed from **GitHub Releases**, not from a local `adb` on this machine. Do not `gh
release create` by hand. Settings › Updates can also take a release once on the phone: with
"Automatic updates" on, Opagent checks GitHub once a day, downloads and verifies the release APK,
and installs it by itself at the first screen-off after the release has been known 6 hours; with the
switch off, the check, download and install buttons do each step by hand (the bare home's Update
Opagent button covers a crash loop). A phone that stored Ask before this release reads it as off.
`releases/latest` never lists a prerelease, so a bad release is pulled by marking it prerelease on
GitHub (or deleting it); it leaves `/latest`, and a phone that already downloaded it drops it at its
next daily check or at the automatic trigger's ask just before installing, whichever comes first. It
still installs from GitHub Releases first. After any change meant to be felt on the phone, bump
`versionCode` / `versionName` in `app/build.gradle.kts`, then:

```bash
git add -A && git commit && git push origin main
git tag vX.Y.Z
git push origin vX.Y.Z
```

The tag must match `versionName` (`v1.2.8` ↔ `1.2.8`). Actions builds (CI runs no tests; see Hard
rules), signs `folio-X.Y.Z.apk` with the release key, and publishes the GitHub Release plus a
SHA-256 and R8's map, `folio-X.Y.Z-mapping.txt`; retrace a diagnostics stack trace with that
release's map (`retrace <map> <trace>`, cmdline-tools). Local `assembleRelease` needs
`keystore.properties` (see `keystore.properties.example`).

v1.2.7 and earlier were debug-signed. The first release-keyed APK will not overlay those installs —
uninstall Opagent on the phone, then install from the new Release and set Home again.
