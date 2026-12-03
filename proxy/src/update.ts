import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { logErr, stateDir, VERSION } from "./config.js";

/**
 * Update checks against the GitHub releases of this project. The phone app and the MCP server are released
 * together under one tag (vX.Y.Z), so one "latest release" answers both "is the server outdated" and "is the app
 * outdated".
 */

export const REPO = process.env.ADB_WARDEN_UPDATE_REPO || "Wadjinny/adb-warden";
const API = () => process.env.ADB_WARDEN_UPDATE_URL || `https://api.github.com/repos/${REPO}/releases/latest`;
/** How long a check result is reused before asking GitHub again (the unauthenticated API allows 60 calls/hour). */
const MAX_AGE_MS = 6 * 3600_000;
const FETCH_TIMEOUT_MS = 5000;

export interface LatestRelease {
  version: string;
  tag: string;
  /** Release page. */
  page: string;
  /** Versioned npm package URL for `npm install -g`. */
  tgz: string;
  checkedAt: number;
}

export function updateChecksDisabled(): boolean {
  return /^(1|true|yes)$/i.test(process.env.ADB_WARDEN_NO_UPDATE_CHECK || "");
}

// ---- versions ----

/** "v1.2.3-dev.4" → { nums: [1,2,3], pre: "dev.4" }. Null when it does not look like a version. */
export function parseVersion(v: string): { nums: number[]; pre: string } | null {
  const m = /^v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$/.exec(v.trim());
  if (!m) return null;
  return { nums: [Number(m[1]), Number(m[2] ?? 0), Number(m[3] ?? 0)], pre: m[4] ?? "" };
}

/** Semver-style compare: <0 when a is older than b. A pre-release (1.2.0-dev.3) is older than the release (1.2.0). */
export function compareVersions(a: string, b: string): number {
  const pa = parseVersion(a);
  const pb = parseVersion(b);
  if (!pa || !pb) return 0;
  for (let i = 0; i < 3; i++) if (pa.nums[i] !== pb.nums[i]) return pa.nums[i] - pb.nums[i];
  if (pa.pre === pb.pre) return 0;
  if (!pa.pre) return 1;
  if (!pb.pre) return -1;
  const xa = pa.pre.split(".");
  const xb = pb.pre.split(".");
  for (let i = 0; i < Math.max(xa.length, xb.length); i++) {
    if (xa[i] === undefined) return -1;
    if (xb[i] === undefined) return 1;
    const na = /^\d+$/.test(xa[i]) ? Number(xa[i]) : NaN;
    const nb = /^\d+$/.test(xb[i]) ? Number(xb[i]) : NaN;
    if (!isNaN(na) && !isNaN(nb)) { if (na !== nb) return na - nb; continue; }
    if (xa[i] !== xb[i]) return xa[i] < xb[i] ? -1 : 1;
  }
  return 0;
}

/** CI dev builds (0.0.0-dev.N) and unknown versions are never told to update; they did not come from a release. */
export function isDevVersion(v: string): boolean {
  const p = parseVersion(v);
  return !p || p.nums.every((n) => n === 0);
}

export function isOutdated(current: string, latest: LatestRelease | null): boolean {
  return !!latest && !isDevVersion(current) && compareVersions(current, latest.version) < 0;
}

// ---- fetching and caching ----

function cacheFile(): string {
  return path.join(stateDir(), "latest-release.json");
}

let memo: LatestRelease | null = null;

function readCache(): LatestRelease | null {
  if (memo) return memo;
  try {
    const c = JSON.parse(fs.readFileSync(cacheFile(), "utf8"));
    if (typeof c.version === "string" && typeof c.checkedAt === "number") memo = c as LatestRelease;
  } catch { /* no cache yet */ }
  return memo;
}

function writeCache(r: LatestRelease): void {
  memo = r;
  try {
    fs.mkdirSync(stateDir(), { recursive: true, mode: 0o700 });
    fs.writeFileSync(cacheFile(), JSON.stringify(r) + "\n");
  } catch { /* read-only state dir: keep the in-memory copy */ }
}

export function releaseFromApi(body: unknown, now = Date.now()): LatestRelease | null {
  const b = body as { tag_name?: unknown; html_url?: unknown; assets?: Array<{ name?: unknown; browser_download_url?: unknown }> };
  const tag = typeof b?.tag_name === "string" ? b.tag_name : "";
  const version = tag.replace(/^v/, "");
  if (!parseVersion(version)) return null;
  const assets = Array.isArray(b.assets) ? b.assets : [];
  const asset = (name: string) => assets.find((a) => a?.name === name)?.browser_download_url;
  const tgz = String(asset(`adb-warden-${version}.tgz`) ?? `https://github.com/${REPO}/releases/download/${tag}/adb-warden-${version}.tgz`);
  const page = typeof b.html_url === "string" ? b.html_url : `https://github.com/${REPO}/releases/tag/${tag}`;
  return { version, tag, page, tgz, checkedAt: now };
}

/** The latest release, from the cache when it is fresh enough, else from GitHub. Null when unknown (offline, disabled). */
export async function getLatest(opts: { force?: boolean; maxAgeMs?: number } = {}): Promise<LatestRelease | null> {
  if (updateChecksDisabled() && !opts.force) return null;
  const cached = readCache();
  if (!opts.force && cached && Date.now() - cached.checkedAt < (opts.maxAgeMs ?? MAX_AGE_MS)) return cached;
  try {
    const res = await fetch(API(), {
      headers: { accept: "application/vnd.github+json", "user-agent": `adb-warden/${VERSION}` },
      signal: AbortSignal.timeout(FETCH_TIMEOUT_MS),
    });
    if (!res.ok) throw new Error(`GitHub answered ${res.status}`);
    const r = releaseFromApi(await res.json());
    if (!r) throw new Error("no usable release found");
    writeCache(r);
    return r;
  } catch (e) {
    if (opts.force) throw new Error(`Could not check for updates: ${(e as Error).message}`);
    return cached; // stale is better than nothing
  }
}

/** Last known result without touching the network (for tool replies, which must not wait on GitHub). */
export function cachedLatest(): LatestRelease | null {
  return updateChecksDisabled() ? null : readCache();
}

/** Refresh in the background now and every few hours, for long-running processes (serve, daemon). */
export function startUpdateChecks(): void {
  if (updateChecksDisabled()) return;
  const run = () =>
    void getLatest().then((r) => {
      if (isOutdated(VERSION, r)) logErr(`update available: adb-warden ${r!.version} (this is ${VERSION}). Run: adb-warden update`);
    });
  run();
  setInterval(run, MAX_AGE_MS).unref();
}

// ---- notices ----

/** One line for the server, or null when it is current (or the latest version is unknown). */
export function serverNotice(latest = cachedLatest(), current = VERSION): string | null {
  if (!isOutdated(current, latest)) return null;
  return `adb-warden ${latest!.version} is available (this server runs ${current}). Update on the computer with: adb-warden update`;
}

/** One line for the phone app, or null. `appVersion` comes from the app's hello (missing on apps before 0.3). */
export function appNotice(appVersion: string | undefined, latest = cachedLatest()): string | null {
  if (!latest) return null;
  if (!appVersion) return null;
  if (!isOutdated(appVersion, latest)) return null;
  return `The ADB Warden phone app ${latest.version} is available (the phone runs ${appVersion}). Update it from the app: Home → Update available.`;
}

// ---- self-update ----

export type InstallKind = "global" | "npx" | "source";

function packageRoot(): string {
  return path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
}

/** How this copy was installed, which decides how it can update itself. */
export function installKind(root = packageRoot()): InstallKind {
  if (fs.existsSync(path.join(root, "src")) && fs.existsSync(path.join(root, "tsconfig.json"))) return "source";
  if (root.split(path.sep).includes("_npx")) return "npx";
  return "global";
}

export interface UpdateDeps {
  out: (l: string) => void;
  err: (l: string) => void;
  latest: () => Promise<LatestRelease | null>;
  run: (cmd: string, args: string[]) => number;
  kind: () => InstallKind;
  secure: () => { version: string } | null;
  current: string;
}

const defaultDeps = (): UpdateDeps => ({
  out: (l) => console.log(l),
  err: (l) => console.error(l),
  latest: () => getLatest({ force: true }),
  run: (cmd, args) => spawnSync(cmd, args, { stdio: "inherit" }).status ?? 1,
  kind: () => installKind(),
  secure: () => null,
  current: VERSION,
});

/**
 * `adb-warden update [--check]`. Installs the latest release's npm package globally, then, in secure mode,
 * reinstalls the daemon from it (which asks for the password, like the first install).
 */
export async function runUpdate(args: string[], deps: Partial<UpdateDeps> = {}): Promise<number> {
  const d = { ...defaultDeps(), ...deps };
  const checkOnly = args.includes("--check");
  let latest: LatestRelease | null;
  try {
    latest = await d.latest();
  } catch (e) {
    d.err((e as Error).message);
    return 1;
  }
  if (!latest) {
    d.err("Could not find the latest release.");
    return 1;
  }
  const sec = d.secure();
  const daemonBehind = !!sec && !!sec.version && compareVersions(sec.version, latest.version) < 0;
  const cliBehind = compareVersions(d.current, latest.version) < 0;
  d.out(`Installed: ${d.current}${sec ? ` (secure-mode daemon: ${sec.version || "unknown"})` : ""}. Latest: ${latest.version}.`);
  if (!cliBehind && !daemonBehind) {
    d.out("adb-warden is up to date.");
    return 0;
  }
  if (checkOnly) {
    d.out(`Update available: ${latest.page}\nRun: adb-warden update`);
    return 0;
  }

  if (cliBehind) {
    const kind = d.kind();
    if (kind === "source") {
      d.out("This copy runs from a source checkout. Update it with:\n  git pull && cd proxy && npm install && npm run build");
      return 1;
    }
    if (kind === "npx") {
      d.out(
        "This copy runs through npx, which caches the package. Point your MCP client at the new version:\n" +
          `  claude mcp remove adb-warden\n  claude mcp add adb-warden -- npx -y --package=${latest.tgz} adb-warden serve\n` +
          `Or install it once for good: npm install -g ${latest.tgz}`,
      );
      return 0;
    }
    d.out(`Installing ${latest.tgz} …`);
    const code = d.run("npm", ["install", "-g", latest.tgz]);
    if (code !== 0) {
      d.err(
        `npm install failed (exit ${code}). If it was a permissions error, your global npm folder needs root; run:\n` +
          `  sudo npm install -g ${latest.tgz}`,
      );
      return 1;
    }
    d.out(`Installed adb-warden ${latest.version}.`);
  }

  if (sec) {
    d.out("Secure mode: reinstalling the daemon from the new version (asks for your password).");
    // The freshly installed CLI builds the daemon bundle from its own files.
    const code = d.run("adb-warden", ["secure", "install"]);
    if (code !== 0) {
      d.err("The daemon was not updated. Run it yourself when ready: adb-warden secure install");
      return 1;
    }
  }
  d.out("Done. Restart your MCP client (in Claude Code: /mcp → reconnect adb-warden) so it starts the new server.");
  return 0;
}
