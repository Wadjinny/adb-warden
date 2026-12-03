import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import net from "node:net";

process.env.XDG_STATE_HOME = fs.mkdtempSync(path.join(os.tmpdir(), "adbw-ts-"));

const { parseTailscaleStatus, discoverTailscale, probeHello } = await import("../src/bridge.js");
const { portOpen, tcpipPort } = await import("../src/adb.js");
const { fakeApp } = await import("./fake-app.js");

const status = (peers: Record<string, unknown>) => JSON.stringify({ Self: {}, Peer: peers });

test("parseTailscaleStatus keeps online IPv4 peers, Android first", () => {
  const peers = parseTailscaleStatus(status({
    a: { HostName: "laptop", OS: "linux", Online: true, TailscaleIPs: ["100.1.1.1", "fd7a::1"] },
    b: { HostName: "phone", OS: "android", Online: true, TailscaleIPs: ["fd7a::2", "100.2.2.2"] },
    c: { HostName: "old", OS: "android", Online: false, TailscaleIPs: ["100.3.3.3"] },
    d: { HostName: "v6only", OS: "linux", Online: true, TailscaleIPs: ["fd7a::4"] },
  }));
  assert.deepEqual(peers, [
    { host: "100.2.2.2", name: "phone", os: "android" },
    { host: "100.1.1.1", name: "laptop", os: "linux" },
  ]);
  assert.deepEqual(parseTailscaleStatus("not json"), []);
});

test("discoverTailscale finds the app on a peer through its hello", async () => {
  const app = await fakeApp({ token: "t", computerId: "c" });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "adbw-tsbin-"));
  const bin = path.join(dir, "tailscale");
  const json = status({
    p1: { HostName: "phone", OS: "android", Online: true, TailscaleIPs: ["127.0.0.1"] },
    p2: { HostName: "nothing-here", OS: "linux", Online: true, TailscaleIPs: ["127.0.0.2"] },
  });
  fs.writeFileSync(bin, `#!/bin/sh\ncat <<'J'\n${json}\nJ\n`, { mode: 0o755 });
  process.env.ADB_WARDEN_TAILSCALE = bin;
  try {
    const found = await discoverTailscale(app.port, 2000);
    assert.equal(found.length, 1);
    assert.equal(found[0].host, "127.0.0.1");
    assert.equal(found[0].port, app.port);
    assert.equal(found[0].id, "dev-1");
    process.env.ADB_WARDEN_TAILSCALE = "0";
    assert.deepEqual(await discoverTailscale(app.port, 2000), []);
  } finally {
    delete process.env.ADB_WARDEN_TAILSCALE;
    app.close();
  }
});

test("probeHello gives up on something that is not the app", async () => {
  const srv = net.createServer((s) => s.end("HTTP/1.1 400 Bad\r\n\r\n"));
  await new Promise<void>((r) => srv.listen(0, "127.0.0.1", r));
  try {
    assert.equal(await probeHello("127.0.0.1", (srv.address() as net.AddressInfo).port, 1000), null);
  } finally {
    srv.close();
  }
});

test("portOpen and tcpipPort", async () => {
  const srv = net.createServer((s) => s.end());
  await new Promise<void>((r) => srv.listen(0, "127.0.0.1", r));
  const port = (srv.address() as net.AddressInfo).port;
  assert.equal(await portOpen("127.0.0.1", port, 1000), true);
  srv.close();
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(await portOpen("127.0.0.1", port, 1000), false);
  assert.equal(tcpipPort(), 5555);
  process.env.ADB_WARDEN_TCPIP_PORT = "0";
  assert.equal(tcpipPort(), 0);
  process.env.ADB_WARDEN_TCPIP_PORT = "5037";
  assert.equal(tcpipPort(), 5037);
  delete process.env.ADB_WARDEN_TCPIP_PORT;
});
