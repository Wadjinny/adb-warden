# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

An MCP server (`proxy/`, TypeScript) that gives AI agents access to an Android phone over adb, and the phone app (`android/`, Kotlin and Compose) where the
owner approves sessions and sets the rules. `README.md` covers setup, `docs/PROTOCOL.md` the messages and rules between the two.

## Commands

```bash
cd proxy
npm ci
npm run build                                          # type check and compile to dist/
npm test                                               # compile to dist-test/ and run all tests
node --test dist-test/test/policy.test.js              # one file, after npm test compiled it
node --test --test-name-pattern "escapes input text" dist-test/test/ui.test.js

cd android
./gradlew assembleDebug                                # the app
./gradlew testDebugUnitTest                            # its unit tests
```

- There is no linter. Android unit tests cover pairing and when the TCP port requires ADB lock.
- Proxy tests use a fake phone app and a fake adb, never a real phone. They expect Linux or macOS: the fakes are shell scripts and one
  `installKind` test uses `/` paths, so `npm test` fails on Windows.
- README's `./gradlew --offline` only works once the dependencies are cached.
- Never run `adb`, install the app or start the server against a real phone unless the user asks.

## Releases

A push to `main` runs nothing; pull requests run the tests and build both parts. A `v*` tag builds the signed APK and the npm package and publishes them as a GitHub release,
which installed copies then offer as an update. The version comes from the tag, not from the files. Tag only when the user asks.

## Architecture

**Path of a tool call.** Apart from `start_session`, `end_session` and `status`, every tool in `proxy/src/tools.ts` goes through `guarded()`: get an approved session (`session.ts`), check the rules (`policy.ts`), find the
device (`adb.ts`), check the app being opened or on screen against the app filter where that applies, run, then record the result. `record()` writes the audit log and sends the action to the phone. A new tool must use it too.

**A new tool** also needs an entry in `TOOL_CATEGORY` in `policy.ts`. A tool missing there counts as "none" and skips the category check.

**Who decides.** The phone holds the rules and the approval; the proxy enforces them. With no connection the proxy uses `LOCKED_POLICY`, which denies everything, and
`normalizePolicy()` turns missing or unknown values into the strict choice. Keep both that way.

**The app protects itself.** Agents may never see, open or name the app's own package (`SELF_PACKAGE`), or they could approve themselves. The checks are in
`checkPackage()` and `mentionsSelf()`; the only exception is `press_key home`.

**Protocol changes** touch `docs/PROTOCOL.md`, `proxy/src/bridge.ts` or `policy.ts`, `Bridge.kt` or `Policy.kt` in the app, and `proxy/test/fake-app.ts`. The two parts update separately, so
an older copy of either must keep working; new fields are optional.

**Phone side.** `Core.kt` holds all state and the session, pairing and linking logic, changed under one lock. `Bridge.kt` is the TCP server and
only passes messages to it. `AdbLock.kt` turns wireless debugging on for a session and off after it.
`TcpPort.kt` keeps port 5555 set up through `LocalAdb.kt`, an adb client for the phone's own adbd. Keep that client limited to 127.0.0.1 and its fixed commands, and
keep the port tied to the ADB lock.

**Secure mode** (Linux). When its marker file exists, `serve` only pipes to a system daemon (`daemon.ts`, installed by `secure.ts`) and never falls back to adb. The daemon shares one phone
connection between clients, each with its own `SessionManager`. It cannot read `/home` or `/tmp`, hence the staging folder used by `install_app`.

In `serve` mode stdout is the MCP channel: log with `logErr`.
