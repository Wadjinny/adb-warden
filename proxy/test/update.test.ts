import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

process.env.XDG_STATE_HOME = fs.mkdtempSync(path.join(os.tmpdir(), "adbw-upd-"));
delete process.env.ADB_WARDEN_NO_UPDATE_CHECK;

const { compareVersions, isOutdated, releaseFromApi, getLatest, cachedLatest, serverNotice, appNotice, runUpdate, installKind } =
  await import("../src/update.js");

test("compareVersions orders releases and pre-releases", () => {
  assert.ok(compareVersions("0.1.0", "0.2.0") < 0);
  assert.ok(compareVersions("0.10.0", "0.9.9") > 0);
  assert.equal(compareVersions("v1.2.3", "1.2.3"), 0);
  assert.ok(compareVersions("1.2.0-dev.3", "1.2.0") < 0);
  assert.ok(compareVersions("1.2.0-dev.3", "1.2.0-dev.10") < 0);
  assert.ok(compareVersions("1.2", "1.2.1") < 0);
});

test("dev builds are never outdated", () => {
  const latest = { version: "0.3.0", tag: "v0.3.0", page: "", tgz: "", checkedAt: 0 };
  assert.equal(isOutdated("0.0.0-dev.42", latest), false);
  assert.equal(isOutdated("0.2.0", latest), true);
  assert.equal(isOutdated("0.3.0", latest), false);
  assert.equal(isOutdated("0.2.0", null), false);
});

test("releaseFromApi picks the versioned tgz", () => {
  const r = releaseFromApi({
    tag_name: "v0.3.0",
    html_url: "https://example/rel",
    assets: [
      { name: "adb-warden.tgz", browser_download_url: "https://example/latest.tgz" },
      { name: "adb-warden-0.3.0.tgz", browser_download_url: "https://example/adb-warden-0.3.0.tgz" },
    ],
  }, 5)!;
  assert.deepEqual(r, { version: "0.3.0", tag: "v0.3.0", page: "https://example/rel", tgz: "https://example/adb-warden-0.3.0.tgz", checkedAt: 5 });
  assert.equal(releaseFromApi({ tag_name: "nightly" }), null);
});

test("getLatest fetches, caches and feeds the notices", async () => {
  let hits = 0;
  const srv = http.createServer((_req, res) => {
    hits++;
    res.setHeader("content-type", "application/json");
    res.end(JSON.stringify({ tag_name: "v9.0.0", html_url: "https://example/rel", assets: [] }));
  });
  await new Promise<void>((r) => srv.listen(0, "127.0.0.1", r));
  process.env.ADB_WARDEN_UPDATE_URL = `http://127.0.0.1:${(srv.address() as any).port}/latest`;
  try {
    const a = await getLatest();
    assert.equal(a?.version, "9.0.0");
    await getLatest();
    assert.equal(hits, 1, "second call is served from the cache");
    await getLatest({ force: true });
    assert.equal(hits, 2);
    assert.equal(cachedLatest()?.version, "9.0.0");
    assert.match(serverNotice(cachedLatest(), "1.0.0")!, /9\.0\.0 is available.*adb-warden update/);
    assert.equal(serverNotice(cachedLatest(), "9.0.0"), null);
    assert.match(appNotice("1.0.0")!, /phone app 9\.0\.0/);
    assert.equal(appNotice(undefined), null);
  } finally {
    srv.close();
    delete process.env.ADB_WARDEN_UPDATE_URL;
  }
});

const rel = { version: "0.3.0", tag: "v0.3.0", page: "https://example/rel", tgz: "https://example/adb-warden-0.3.0.tgz", checkedAt: 0 };

function harness(over: Record<string, unknown> = {}) {
  const lines: string[] = [];
  const runs: string[] = [];
  const deps = {
    out: (l: string) => lines.push(l),
    err: (l: string) => lines.push(`ERR ${l}`),
    latest: async () => rel,
    run: (cmd: string, args: string[]) => { runs.push([cmd, ...args].join(" ")); return 0; },
    kind: () => "global" as const,
    secure: () => null,
    current: "0.2.0",
    ...over,
  };
  return { lines, runs, deps };
}

test("update installs the versioned package globally", async () => {
  const h = harness();
  assert.equal(await runUpdate([], h.deps), 0);
  assert.deepEqual(h.runs, ["npm install -g https://example/adb-warden-0.3.0.tgz"]);
});

test("update --check and up-to-date do not install", async () => {
  let h = harness();
  assert.equal(await runUpdate(["--check"], h.deps), 0);
  assert.deepEqual(h.runs, []);
  assert.match(h.lines.join("\n"), /Update available/);
  h = harness({ current: "0.3.0" });
  assert.equal(await runUpdate([], h.deps), 0);
  assert.deepEqual(h.runs, []);
  assert.match(h.lines.join("\n"), /up to date/);
});

test("update in secure mode also reinstalls the daemon, even when only the daemon is behind", async () => {
  let h = harness({ secure: () => ({ version: "0.2.0" }) });
  assert.equal(await runUpdate([], h.deps), 0);
  assert.deepEqual(h.runs, ["npm install -g https://example/adb-warden-0.3.0.tgz", "adb-warden secure install"]);
  h = harness({ current: "0.3.0", secure: () => ({ version: "0.2.0" }) });
  assert.equal(await runUpdate([], h.deps), 0);
  assert.deepEqual(h.runs, ["adb-warden secure install"]);
});

test("update explains npx and source installs instead of running npm", async () => {
  let h = harness({ kind: () => "npx" });
  assert.equal(await runUpdate([], h.deps), 0);
  assert.deepEqual(h.runs, []);
  assert.match(h.lines.join("\n"), /npx -y --package=https:\/\/example\/adb-warden-0\.3\.0\.tgz/);
  h = harness({ kind: () => "source" });
  assert.equal(await runUpdate([], h.deps), 1);
  assert.match(h.lines.join("\n"), /git pull/);
});

test("update reports a failed npm install", async () => {
  const h = harness({ run: () => 243 });
  assert.equal(await runUpdate([], h.deps), 1);
  assert.match(h.lines.join("\n"), /sudo npm install -g/);
});

test("installKind recognises a source checkout and npx cache", () => {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), "adbw-kind-"));
  fs.mkdirSync(path.join(d, "src"));
  fs.writeFileSync(path.join(d, "tsconfig.json"), "{}");
  assert.equal(installKind(d), "source");
  assert.equal(installKind("/home/u/.npm/_npx/abc/node_modules/adb-warden"), "npx");
  assert.equal(installKind("/usr/lib/node_modules/adb-warden"), "global");
});
