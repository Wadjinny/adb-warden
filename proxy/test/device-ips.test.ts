import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "adbw-ips-"));
process.env.XDG_STATE_HOME = tmp;
process.env.ADB_WARDEN_TCPIP_PORT = "0";
process.env.ADB_WARDEN_ADB = path.join(tmp, "adb");
// Fake adb: prints the "devices" and "mdns" files; `pair` prints "pair.out", or fails with "pair.err" on stderr.
fs.writeFileSync(
  process.env.ADB_WARDEN_ADB,
  `#!/bin/sh
cd "${tmp}"
echo "$*" >> log
case "$*" in
  "devices"*) cat devices ;;
  "mdns services") cat mdns ;;
  *get-state) echo device ;;
  *"ip -4 -o addr") cat addr ;;
  "pair "*) if [ -s pair.err ]; then cat pair.err >&2; exit 1; fi; cat pair.out ;;
  *) echo "unexpected: $*" >&2; exit 1 ;;
esac
`,
  { mode: 0o755 },
);

const { DeviceManager, lanIps, pairFailure, usableIps } = await import("../src/adb.js");
const { BridgeManager } = await import("../src/bridge.js");
const { fakeApp } = await import("./fake-app.js");

const LAN = "192.168.0.23";
const OFF_WIFI = ["192.0.0.8", "100.72.81.9"];
const ON_WIFI = [LAN, ...OFF_WIFI];
const TLS = "adb-X-y._adb-tls-connect._tcp";
const TLS_DEVICE = `${TLS} device model:S`;
const TLS_MDNS = `adb-X-y\t_adb-tls-connect._tcp\t${LAN}:42581`;

function fake(files: { devices?: string; mdns?: string; addr?: string; pairOut?: string; pairErr?: string }) {
  const put = (name: string, s = "") => fs.writeFileSync(path.join(tmp, name), s + "\n");
  put("devices", "List of devices attached\n" + (files.devices ?? ""));
  put("mdns", "List of discovered mdns services\n" + (files.mdns ?? ""));
  put("addr", files.addr);
  put("pair.out", files.pairOut);
  fs.writeFileSync(path.join(tmp, "pair.err"), files.pairErr ?? "");
  fs.writeFileSync(path.join(tmp, "log"), "");
}
const adbLog = () => fs.readFileSync(path.join(tmp, "log"), "utf8");

/** A phone whose user answers the pairing request, recording what was asked and replied. */
function pairing(port: number | null, onAsk: () => void = () => {}) {
  const seen = { asked: 0, replies: [] as Array<[boolean, string]> };
  const requestPairing = async () => {
    seen.asked++;
    onAsk();
    return { code: "123456", port, reply: (ok: boolean, m: string) => void seen.replies.push([ok, m]) };
  };
  return { seen, requestPairing };
}

test("usableIps and lanIps", () => {
  assert.deepEqual(usableIps(ON_WIFI), [LAN, "100.72.81.9"]);
  assert.deepEqual(lanIps(ON_WIFI), [LAN]);
  assert.deepEqual(lanIps(["100.63.0.1", "100.64.0.1", "100.127.0.1", "100.128.0.1"]), ["100.63.0.1", "100.128.0.1"]);
});

test("a phone that joined Wi-Fi after the app connected is found without pairing", async () => {
  fake({ devices: TLS_DEVICE, mdns: TLS_MDNS });
  const { seen, requestPairing } = pairing(null);
  const d = new DeviceManager({ requestPairing, refreshIps: async () => ON_WIFI });
  assert.equal(await d.ensure(OFF_WIFI), TLS);
  assert.equal(seen.asked, 0);
});

test("off Wi-Fi: says so and does not ask for a pairing code", async () => {
  fake({});
  const { seen, requestPairing } = pairing(null);
  const d = new DeviceManager({ requestPairing, refreshIps: async () => OFF_WIFI });
  await assert.rejects(d.ensure(OFF_WIFI), /not on Wi-Fi.*100\.72\.81\.9.*turn on Wi-Fi/);
  assert.equal(seen.asked, 0);
});

test("a phone on Wi-Fi that is not paired is still asked for a code", async () => {
  fake({});
  const d = new DeviceManager({ requestPairing: async () => null, refreshIps: async () => ON_WIFI });
  await assert.rejects(d.ensure(ON_WIFI), /Pairing was cancelled/);
});

test("Wi-Fi in the Tailscale address range is recognised through mDNS", async () => {
  fake({ mdns: "adb-X-y\t_adb-tls-connect._tcp\t100.72.81.9:42581" });
  const d = new DeviceManager({ requestPairing: async () => null });
  await assert.rejects(d.ensure(["100.72.81.9"]), /Pairing was cancelled/);
});

test("no pairing when the phone became reachable while the user got the code", async () => {
  fake({});
  const { seen, requestPairing } = pairing(null, () => fake({ devices: TLS_DEVICE, mdns: TLS_MDNS }));
  const d = new DeviceManager({ requestPairing, refreshIps: async () => ON_WIFI });
  assert.equal(await d.ensure(ON_WIFI), TLS);
  assert.deepEqual(seen.replies, [[true, `Already paired, connected to ${TLS}`]]);
  assert.doesNotMatch(adbLog(), /^pair /m);
});

test("a typed port is tried on the Wi-Fi address, and adb's error is shown without the code", async () => {
  fake({ pairErr: "error: protocol fault (couldn't read status message): No error" });
  const { seen, requestPairing } = pairing(40129);
  const d = new DeviceManager({ requestPairing, refreshIps: async () => ["192.0.0.8", "100.72.81.9", LAN] });
  await assert.rejects(d.ensure(OFF_WIFI), (e: Error) => {
    assert.match(e.message, /adb pair 192\.168\.0\.23:40129 failed: .*protocol fault.*could not reach/);
    assert.doesNotMatch(e.message, /123456/);
    return true;
  });
  assert.match(adbLog(), /^pair 192\.168\.0\.23:40129 123456$/m);
  assert.equal(seen.replies[0][0], false);
});

test("pairFailure names a timeout and an empty answer", () => {
  assert.match(pairFailure("h:1", "", { stderr: "", code: null, timedOut: true }), /no answer within 30 s/);
  assert.match(pairFailure("h:1", "", { stderr: "", code: 1, timedOut: false }), /exit code 1/);
});

test("another phone with the same mobile-data address is not taken for the linked one", async () => {
  fake({ devices: "USB123 device model:Other", addr: "7: rmnet0    inet 192.0.0.8/27 scope global rmnet0" });
  const d = new DeviceManager({ refreshIps: async () => ON_WIFI });
  await assert.rejects(d.ensure(ON_WIFI, false), /not connected over adb/);
});

test("BridgeManager.refreshIps reads new IPs and keeps the main connection", async () => {
  const device = { ips: OFF_WIFI };
  const app = await fakeApp({ token: "tok", computerId: "c1", device });
  const cfg = { computerId: "c1", token: "tok", deviceId: "dev-1", deviceName: "Fake Phone", host: "127.0.0.1", port: app.port };
  const bridge = new BridgeManager(() => cfg);
  let dropped = 0;
  bridge.on("disconnected", () => dropped++);
  try {
    const conn = await bridge.ensure();
    assert.deepEqual(conn.device?.ips, OFF_WIFI);
    device.ips = ON_WIFI;
    assert.deepEqual(await bridge.refreshIps(), ON_WIFI);
    assert.deepEqual(conn.device?.ips, ON_WIFI);
    assert.equal(bridge.current, conn);
    assert.equal(dropped, 0);
    cfg.token = "wrong";
    assert.deepEqual(await bridge.refreshIps(), ON_WIFI);
    assert.equal(bridge.current, conn);
  } finally {
    bridge.close();
    app.close();
  }
});
