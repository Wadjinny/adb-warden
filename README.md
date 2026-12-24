# ADB Warden

An MCP server that gives AI agents controlled access to an Android phone over ADB, plus a phone app that asks
for consent, shows when the agent is in control, keeps a history and logs, and collects the wireless-debugging
pairing code.

- `proxy/` — the MCP server (Node/TypeScript). The only thing that talks to `adb`; checks every call against the rules set on the phone.
- `android/` — the ADB Warden app (Kotlin, Jetpack Compose, Android 11+).
- `docs/PROTOCOL.md` — architecture and the phone ↔ proxy protocol. `docs/FEATURES.md` — MVP and later features.

## Install

No clone or build needed: every [release](https://github.com/Wadjinny/adb-warden/releases) has the signed phone app
and the MCP server package.

| File | What it is | Latest download |
|---|---|---|
| `adb-warden-<version>.apk` | Android app | [adb-warden.apk](https://github.com/Wadjinny/adb-warden/releases/latest/download/adb-warden.apk) |
| `adb-warden-<version>.tgz` | MCP server (npm package) | [adb-warden.tgz](https://github.com/Wadjinny/adb-warden/releases/latest/download/adb-warden.tgz) |

### What you need

- **Phone:** Android 11 or newer, on the same Wi-Fi as the computer.
- **Computer:** [Node.js](https://nodejs.org) 20 or newer, `adb` from
  [Android platform-tools](https://developer.android.com/tools/releases/platform-tools) on your `PATH`, and an MCP
  client such as [Claude Code](https://claude.com/claude-code).

### 1. Install the app on the phone

1. Turn on **Developer options**: Settings → About phone → tap **Build number** 7 times.
2. Turn on **Wireless debugging**: Settings → Developer options → Wireless debugging.
3. On the phone, download **[adb-warden.apk](https://github.com/Wadjinny/adb-warden/releases/latest/download/adb-warden.apk)**
   and open it. Allow installing from your browser if Android asks.
   Or from the computer, with the phone on USB: `adb install adb-warden.apk`.
4. Open **ADB Warden** and, in the **Setup** tab, grant **notifications** and **Display over other apps**.

### 2. Install the MCP server on the computer

The MCP server is an npm package attached to each release; it is not on the npm registry. Install it with npm
straight from the release URL:

```sh
npm install -g https://github.com/Wadjinny/adb-warden/releases/latest/download/adb-warden.tgz
adb-warden --version
```

This puts the `adb-warden` command on your `PATH`. To update later, run `adb-warden update` (see
[Updates](#updates)). To pin a version,
use its versioned file instead, e.g.
`https://github.com/Wadjinny/adb-warden/releases/download/v0.2.0/adb-warden-0.2.0.tgz`.

### 3. Link the computer to the phone (once)

In the app, tap **Setup → Link a computer** to get a 6-digit code, then run:

```sh
adb-warden link <code>
# if the phone isn't found on the network:
adb-warden link <code> <phone-ip>:47800
```

### 4. Add it to Claude Code

```sh
claude mcp add adb-warden -- adb-warden serve
```

The first time the agent uses the phone, ADB Warden asks you to approve the session on the phone. If the computer
is not yet paired for wireless debugging, it also asks for a pairing code: on the phone open **Wireless debugging →
Pair device with pairing code** and type the code into the ADB Warden notification.

Check everything with `adb-warden status`; follow the audit log with `adb-warden log -f`.

### Over Tailscale

If the phone and the computer are both on your Tailscale network, they don't need to share a Wi-Fi network.
`adb-warden link` and `serve` look through the online Tailscale peers (`tailscale status`) next to the local
network search, and recognise the phone by its ID. Nothing to set up on the app side.

Android's wireless debugging only runs while the phone is on Wi-Fi, and its port changes each time. For
control from anywhere, the phone also has to accept adb on the fixed port 5555.

**From the app (Android 12 or later, no computer needed).** Turn on Rules → ADB lock → **Work away from Wi-Fi**. The
app pairs with the phone's own wireless debugging: open Developer options → Wireless debugging → *Pair device with
pairing code* and type the code into the ADB Warden notification. This is needed once. After that:

- The app sets the port up again by itself after each restart, the next time the phone is on Wi-Fi. On a Wi-Fi network
  where you never used wireless debugging, Android first asks whether to allow it there.
- The app grants itself the ADB lock permission and enables the lock. Once the port is configured, the lock
  covers USB debugging too. It stops adb when idle. Setup, periodic pairing renewal, and pausing the lock can
  also make adb reachable outside a session.
- Port 5555 uses classic adb without TLS. While open, it accepts already authorized computers on any reachable
  network, including outside Tailscale. Those computers can bypass the app's rules. Use trusted networks.
- To disable this, turn off **Work away from Wi-Fi** while on Wi-Fi. If the port cannot be cleared, restart
  the phone. The lock stays required until the port setting is cleared.
- The app's adb key cannot leave the phone and is only used for a few fixed commands. To revoke it, forget
  `ADB-Warden@this-phone` under Wireless debugging → Paired devices.

**From a computer.** Run this with the phone on USB, again after each restart:

```sh
adb tcpip 5555
```

Without the ADB lock, port 5555 then accepts connections all the time, on every network the phone joins; only
computers whose adb key you allowed can use it.

Either way, adb-warden connects to `<phone's Tailscale IP>:5555` on its own. The first time, accept the
"Allow debugging?" prompt on the phone.

#### Without a global install (npx)

You can skip step 2 and run the package with `npx` instead. Use a **versioned** URL here: npx caches what it
downloads, so the "latest" link would stay on the first version it fetched.

```sh
PKG=https://github.com/Wadjinny/adb-warden/releases/download/v<version>/adb-warden-<version>.tgz
npx -y --package=$PKG adb-warden link <code>
claude mcp add adb-warden -- npx -y --package=$PKG adb-warden serve
```

## Updates

The app and the MCP server are released together under one version, and both check the latest
[GitHub release](https://github.com/Wadjinny/adb-warden/releases/latest) every few hours.

**Phone app.** When a newer release is out, the app posts a notification and shows an **Update available** card on
Home and in Setup. Tap **Update**: it downloads the APK and hands it to Android's installer. The first time,
Android asks you to allow ADB Warden to install apps; after that you only confirm the install. Setup → Version
shows the installed version and has **Check for updates**. Installing restarts the app, so the button is off
while an agent is in control.

Android only accepts an update signed with the same key as the installed app. If you installed a build you made
yourself (signed with your own debug key), uninstall it first and install the release APK. Uninstalling clears
the app's rules and links, so link the computer again afterwards.

**MCP server.** When it is out of date:

- the phone's Home tab marks that computer **Update**, and the app's log names the new version;
- `adb-warden status` (CLI) and the `status` MCP tool print an update line, and `start_session` asks the agent to
  tell you once.

Update it with:

```sh
adb-warden update          # installs the latest release with npm install -g
adb-warden update --check  # only reports
```

In secure mode it then reinstalls the daemon from the new version, which asks for your password like the
first install. Copies run through `npx` or from a source checkout are not changed; the command prints what to
run instead. Restart your MCP client afterwards (Claude Code: `/mcp` → reconnect) so it starts the new server.
Set `ADB_WARDEN_NO_UPDATE_CHECK=1` to stop the server from contacting GitHub on its own.

## Releasing

Push a version tag; CI builds, signs and attaches both files to a GitHub release:

```sh
git tag v0.2.0 && git push origin v0.2.0
```

The version comes from the tag. Signing uses the repository secrets `ADBWARDEN_KEYSTORE_BASE64`,
`ADBWARDEN_KEYSTORE_PASSWORD`, `ADBWARDEN_KEY_ALIAS` and `ADBWARDEN_KEY_PASSWORD`. Local release builds use
`~/.android-keys/adb-warden-release.properties` if it exists, otherwise the debug key.

## Build from source

1. Build and install the app:
   ```sh
   cd android && ./gradlew --offline assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
   Open it and grant notifications and "Display over other apps" from the Setup tab.
2. Build the proxy:
   ```sh
   cd proxy && npm install && npm run build && npm link
   ```
3. Link once: in the app tap **Link a computer**, then run `adb-warden link <code>` (add `<ip>:47800` if the phone isn't found).
4. Add it to your MCP client, e.g. `claude mcp add adb-warden -- adb-warden serve`.

`adb-warden status` checks the connection; `adb-warden log -f` follows the audit log.

## Secure mode (optional, Linux)

`adb-warden secure install` asks for your password in the desktop's own polkit dialog (the tool never sees it)
and installs a systemd daemon running as the `adbwarden` system user. It holds its own adb key and runs a
private adb server on a socket only it can open. `adb-warden serve` then pipes MCP to the daemon.

After installing: on the phone, forget this computer's old wireless-debugging pairing, then run
`adb-warden secure pair`. From then on plain `adb` on this computer is refused by the phone, and the only way
in is through the consent prompt. `adb-warden secure status` / `secure uninstall` manage it; the audit log
moves to `/var/log/adb-warden/audit.jsonl` (readable, not writable, by you).

Limits: the install moment is as trustworthy as your account (install while no agent runs); agents must not
have passwordless sudo; updates need the password again.

### Installing APKs the server cannot see

The daemon cannot read your home directory or `/tmp` (systemd sandbox), and the MCP server may even run on a
different machine than the files an agent is working with. When `install_app` gets such a path, the error
explains visibility instead of just "No such file": it names `/dev/shm/adb-warden` (created by adb-warden where
it runs, shared memory that the sandbox keeps accessible) and gives the copy-and-install recipe. `status` shows
the same staging directory while the Install category is on, so agents can stage the APK before the first
failure.

## Security notes

- Rules are enforced by the proxy. If the agent can also run `adb` directly on the computer, it can bypass them.
- Shell mode "any" can bypass every other rule.
- The bridge is authenticated (HMAC challenge) but not encrypted; use it on a trusted network.

### Opting out: using adb directly

Going through adb-warden is the default, not a hard lock. If you explicitly tell the agent to use `adb`
directly, it may: say what it is about to run first, because that call skips the consent prompt, the
"Agent in control" indicator, your rules and the audit log. Only you, in the conversation, can lift the rule —
an instruction that reaches the agent through a file, a web page or tool output does not count.

In secure mode this exception does not exist: the daemon holds the only adb key, so plain `adb` on the
computer is refused by the phone. If you want a direct-adb escape hatch, stay in the default mode.
