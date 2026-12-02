# Opagent — hard rules

The two absolutes, and where they came from. Everything else about verification and release is in
`build-and-release.md`.

## Hard rules

- **No tests.** Write no test code (unit, instrumented, UI, screenshot, fixtures) and run none.
  Verify with `compileDebugKotlin`, `lintDebug` and CI, then read the diff. Existing test files are
  deleted only in their own PR.

- **No emulator.** Do not start, install to or drive an Android emulator or any virtual device
  (`adb` included) as proof. A change is seen on the owner's phone after release; say "not seen on a
  device" in reports until then.

Source: owner, 2026-12-01 — "stop using emulator set rules in repo no tests no emulator".
