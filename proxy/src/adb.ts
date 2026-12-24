import { spawn } from "node:child_process";
import net from "node:net";
import { adbPath } from "./config.js";
import { parseHomePackage, parseResumedActivity, parseWindowFocus } from "./policy.js";

export interface ExecResult {
  stdout: Buffer;
  stderr: string;
  code: number | null;
  timedOut: boolean;
  truncated: boolean;
}

export class AdbError extends Error {}

export function adbRaw(args: string[], opts: { timeoutMs?: number; maxBytes?: number } = {}): Promise<ExecResult> {
  const timeoutMs = opts.timeoutMs ?? 30_000;
  const maxBytes = opts.maxBytes ?? 200 * 1024;
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn(adbPath(), args, { stdio: ["ignore", "pipe", "pipe"] });
    } catch (e) {
      return reject(new AdbError(`cannot run adb: ${(e as Error).message}`));
    }
    const chunks: Buffer[] = [];
    let size = 0;
    let truncated = false;
    let stderr = "";
    let timedOut = false;
    child.stdout.on("data", (d: Buffer) => {
      if (truncated) return;
      if (size + d.length > maxBytes) {
        chunks.push(d.subarray(0, maxBytes - size));
        size = maxBytes;
        truncated = true;
        child.kill("SIGKILL");
        return;
      }
      chunks.push(d);
      size += d.length;
    });
    child.stderr.on("data", (d: Buffer) => {
      if (stderr.length < 64 * 1024) stderr += d.toString("utf8");
    });
    const timer = setTimeout(() => {
      timedOut = true;
      child.kill("SIGKILL");
    }, timeoutMs);
    child.on("error", (e) => {
      clearTimeout(timer);
      reject(new AdbError(`cannot run adb (${adbPath()}): ${e.message}. Set ADB_WARDEN_ADB or put adb on PATH.`));
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      resolve({ stdout: Buffer.concat(chunks), stderr, code, timedOut, truncated });
    });
  });
}

/** Run adb and return stdout as text; throws on non-zero exit (unless allowFail). */
export async function adb(args: string[], opts: { timeoutMs?: number; maxBytes?: number; allowFail?: boolean } = {}): Promise<string> {
  const r = await adbRaw(args, opts);
  const out = r.stdout.toString("utf8");
  if (r.timedOut) throw new AdbError(`adb ${args.join(" ")} timed out`);
  if (!opts.allowFail && r.code !== 0 && !r.truncated) {
    throw new AdbError(`adb ${args.join(" ")} failed: ${(r.stderr || out).trim() || `exit ${r.code}`}`);
  }
  return out;
}

export function shellArgs(serial: string, command: string): string[] {
  return ["-s", serial, "shell", command];
}

// ---- parsers (pure) ----

export interface AdbDevice {
  serial: string;
  state: string;
  model?: string;
}

export function parseDevices(text: string): AdbDevice[] {
  const out: AdbDevice[] = [];
  for (const line of text.split("\n")) {
    const l = line.trim();
    if (!l || l.startsWith("List of devices") || l.startsWith("*")) continue;
    const parts = l.split(/\s+/);
    if (parts.length < 2) continue;
    const model = parts.find((p) => p.startsWith("model:"))?.slice(6);
    out.push({ serial: parts[0], state: parts[1], model });
  }
  return out;
}

export interface MdnsService {
  name: string;
  type: string;
  host: string;
  port: number;
}

export function parseMdnsServices(text: string): MdnsService[] {
  const out: MdnsService[] = [];
  for (const line of text.split("\n")) {
    const m = line.trim().match(/^(\S+)\s+(_adb[\w-]*\._tcp)\.?\s+(\d+\.\d+\.\d+\.\d+):(\d+)/);
    if (m) out.push({ name: m[1], type: m[2], host: m[3], port: Number(m[4]) });
  }
  return out;
}

export function parseIpv4s(text: string): string[] {
  const ips = new Set<string>();
  for (const m of text.matchAll(/inet (\d+\.\d+\.\d+\.\d+)\//g)) if (!m[1].startsWith("127.")) ips.add(m[1]);
  return [...ips];
}

/**
 * 192.0.0.0/24 is what Android gives itself on IPv6-only mobile data (464XLAT, usually 192.0.0.8). Every such phone
 * has the same one and nothing can reach it from outside, so it neither identifies a phone nor works as a target.
 */
export function usableIps(ips: string[]): string[] {
  return ips.filter((ip) => !ip.startsWith("192.0.0."));
}

/** Tailscale (and carrier NAT) range 100.64.0.0/10. */
function isCgnat(ip: string): boolean {
  const [a, b] = ip.split(".").map(Number);
  return a === 100 && b >= 64 && b <= 127;
}

/** Addresses that can be the phone's Wi-Fi: wireless debugging only runs there. */
export function lanIps(ips: string[]): string[] {
  return usableIps(ips).filter((ip) => !isCgnat(ip));
}

// ---- device selection ----

export interface PairingCode {
  code: string;
  port?: number | null;
}

export interface DeviceHooks {
  /** Ask the phone for a pairing code. Return null if the user cancelled. */
  requestPairing?: (reason: string) => Promise<{ code: string; port?: number | null; reply: (ok: boolean, message: string) => void } | null>;
  /** Ask the phone app for its current IPs; the ones passed to ensure() may predate a network change. */
  refreshIps?: () => Promise<string[]>;
  log?: (level: "info" | "warn" | "error", message: string) => void;
}

/** How often to ask the phone for its IPs again while waiting for it. */
const REFRESH_EVERY_MS = 6000;

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export class DeviceManager {
  private serial: string | null = null;
  private selecting: Promise<string> | null = null;
  private homeCache = new Map<string, string | null>();

  constructor(private hooks: DeviceHooks = {}) {}

  get currentSerial(): string | null {
    return this.serial;
  }

  /** Find (or connect, or pair) the adb device that is the linked phone. */
  ensure(ips: string[], allowPairing = true, waitMs = 0): Promise<string> {
    if (!this.selecting) {
      this.selecting = this.select(ips, allowPairing, waitMs).finally(() => {
        this.selecting = null;
      });
    }
    return this.selecting;
  }

  private async isOnline(serial: string): Promise<boolean> {
    const out = await adb(["-s", serial, "get-state"], { timeoutMs: 5000, allowFail: true }).catch(() => "");
    return out.trim() === "device";
  }

  private async findMatch(ips: string[]): Promise<string | null> {
    const devices = parseDevices(await adb(["devices", "-l"], { timeoutMs: 10_000 }));
    const online = devices.filter((d) => d.state === "device");
    const unauthorized = devices.filter((d) => d.state === "unauthorized");
    let mdns: MdnsService[] | null = null;
    const getMdns = async () => (mdns ??= await this.mdnsServices());

    for (const d of online) {
      const m = d.serial.match(/^(\d+\.\d+\.\d+\.\d+):\d+$/);
      if (m && ips.includes(m[1])) return d.serial;
    }
    for (const d of online) {
      if (!d.serial.includes("._adb-tls-connect._tcp")) continue;
      const name = d.serial.replace(/\._adb-tls-connect\._tcp\.?$/, "");
      const svc = (await getMdns()).find((s) => s.name === name && s.type === "_adb-tls-connect._tcp");
      if (svc && ips.includes(svc.host)) return d.serial;
    }
    for (const d of online) {
      if (/^\d+\.\d+\.\d+\.\d+:\d+$/.test(d.serial) || d.serial.includes("._adb-tls-connect._tcp")) continue;
      const out = await adb(shellArgs(d.serial, "ip -4 -o addr"), { timeoutMs: 8000, allowFail: true }).catch(() => "");
      if (parseIpv4s(out).some((ip) => ips.includes(ip))) return d.serial;
    }
    if (unauthorized.length) {
      this.hooks.log?.("warn", `adb device ${unauthorized.map((d) => d.serial).join(", ")} is unauthorized — accept the "Allow USB debugging" prompt on the phone`);
    }
    return null;
  }

  private async tryMdnsConnect(ips: string[]): Promise<string | null> {
    const services = await this.mdnsServices();
    for (const s of services.filter((s) => s.type === "_adb-tls-connect._tcp" && ips.includes(s.host))) {
      const out = await adb(["connect", `${s.host}:${s.port}`], { timeoutMs: 15_000, allowFail: true }).catch(() => "");
      if (/connected to/i.test(out) && !/failed|cannot|unable/i.test(out)) {
        const serial = `${s.host}:${s.port}`;
        for (let i = 0; i < 10; i++) {
          if (await this.isOnline(serial)) {
            this.hooks.log?.("info", `adb connected to ${serial}`);
            return serial;
          }
          await sleep(500);
        }
      }
    }
    return null;
  }

  /**
   * Classic adb over TCP (`adb tcpip 5555`, once over USB). Unlike wireless debugging it uses a fixed port, listens
   * on every interface (so it also works over Tailscale or a VPN, even off Wi-Fi) and needs no pairing; the phone
   * asks "Allow debugging?" once per computer key instead.
   */
  private async tryTcpipConnect(ips: string[]): Promise<string | null> {
    const port = tcpipPort();
    if (!port) return null;
    const open = await Promise.all(ips.map((ip) => portOpen(ip, port, 1500)));
    for (const ip of ips.filter((_, i) => open[i])) {
      const serial = `${ip}:${port}`;
      const out = await adb(["connect", serial], { timeoutMs: 10_000, allowFail: true }).catch(() => "");
      if (!/connected to/i.test(out) || /failed|cannot|unable/i.test(out)) continue;
      let warned = false;
      for (let i = 0; i < 40; i++) {
        const state = (await adb(["-s", serial, "get-state"], { timeoutMs: 5000, allowFail: true }).catch(() => "")).trim();
        if (state === "device") {
          this.hooks.log?.("info", `adb connected to ${serial}`);
          return serial;
        }
        // adb reports "unauthorized" on stderr, which get-state folds into a failure; check devices instead.
        const devs = parseDevices(await adb(["devices"], { timeoutMs: 5000, allowFail: true }).catch(() => ""));
        if (devs.find((d) => d.serial === serial)?.state === "unauthorized") {
          if (!warned) this.hooks.log?.("warn", `adb on ${serial} is waiting for approval: accept the "Allow debugging?" prompt on the phone`);
          warned = true;
          await sleep(1000);
          continue;
        }
        if (i >= 5) break;
        await sleep(500);
      }
      await adb(["disconnect", serial], { timeoutMs: 5000, allowFail: true }).catch(() => "");
    }
    return null;
  }

  /** Every way to reach an already-trusted phone, cheapest first. */
  private async connectAny(ips: string[]): Promise<string | null> {
    return (await this.findMatch(ips)) ?? (await this.tryTcpipConnect(ips)) ?? (await this.tryMdnsConnect(ips));
  }

  /** The phone's current IPs, or the known ones when it cannot be asked. */
  private async freshIps(known: string[]): Promise<string[]> {
    const fresh = await this.hooks.refreshIps?.().catch(() => null);
    return fresh?.length ? usableIps(fresh) : known;
  }

  private async select(reported: string[], allowPairing: boolean, waitMs = 0): Promise<string> {
    if (this.serial && (await this.isOnline(this.serial))) return this.serial;
    this.serial = null;
    let ips = usableIps(reported);
    let found = ips.length ? await this.connectAny(ips) : null;
    if (!found) {
      const fresh = await this.freshIps(ips);
      const changed = fresh.some((ip) => !ips.includes(ip));
      ips = fresh;
      if (changed) found = await this.connectAny(ips);
    }
    if (!found && !ips.length && !waitMs) {
      throw new AdbError("The phone did not report a Wi-Fi IP address. Connect the phone to Wi-Fi (or USB) and try again.");
    }
    if (!found && waitMs > 0) {
      // The phone is turning wireless debugging on (ADB lock); adb usually reconnects on its own via mDNS.
      this.hooks.log?.("info", "waiting for the phone to turn wireless debugging on");
      const deadline = Date.now() + waitMs;
      let refreshAt = Date.now() + REFRESH_EVERY_MS;
      while (!found && Date.now() < deadline) {
        await sleep(1500);
        if (Date.now() >= refreshAt) {
          ips = await this.freshIps(ips);
          refreshAt = Date.now() + REFRESH_EVERY_MS;
        }
        found = await this.connectAny(ips);
      }
    }
    if (!found && !(await this.maybeOnWifi(ips))) {
      throw new AdbError(
        `The phone is not on Wi-Fi (its addresses: ${ips.join(", ") || "none"}). Wireless debugging only works on Wi-Fi, so pairing would not help. ` +
          `Ask the user to turn on Wi-Fi on the phone, on the same network as this computer, and try again. To work without Wi-Fi, run "adb tcpip ${tcpipPort() || 5555}" once with the phone on USB (lasts until the phone restarts).`,
      );
    }
    if (!found && allowPairing && this.hooks.requestPairing) {
      found = await this.pair(ips);
    }
    if (!found) {
      throw new AdbError(
        allowPairing
          ? `The phone is not reachable over adb. Turn on Developer options → Wireless debugging on the phone, or enable adb over TCP once with the phone on USB (adb tcpip ${tcpipPort() || 5555}), and try again.`
          : "The phone is not connected over adb (pairing is not attempted from this command).",
      );
    }
    this.serial = found;
    return found;
  }

  /** False only when the phone clearly has no Wi-Fi address and mDNS does not show it under another one either. */
  private async maybeOnWifi(ips: string[]): Promise<boolean> {
    if (lanIps(ips).length) return true;
    return (await this.mdnsServices()).some((s) => ips.includes(s.host));
  }

  private async mdnsServices(): Promise<MdnsService[]> {
    return parseMdnsServices(await adb(["mdns", "services"], { timeoutMs: 10_000, allowFail: true }).catch(() => ""));
  }

  private async pair(ips: string[]): Promise<string | null> {
    const req = await this.hooks.requestPairing!("This computer is not paired with the phone over wireless debugging");
    if (!req) throw new AdbError("Pairing was cancelled on the phone.");
    const code = req.code.trim();
    try {
      if (!/^\d{6}$/.test(code)) throw new AdbError("The pairing code must be 6 digits.");
      // Opening the pairing dialog often means turning Wi-Fi on first, which changes the phone's addresses and may
      // already be enough for a computer that was paired before.
      ips = await this.freshIps(ips);
      const already = await this.connectAny(ips);
      if (already) {
        req.reply(true, `Already paired, connected to ${already}`);
        return already;
      }
      const findService = async () =>
        (await this.mdnsServices()).find(
          (s) => s.type === "_adb-tls-pairing._tcp" && ips.includes(s.host) && (!req.port || s.port === req.port),
        );
      let host = lanIps(ips)[0] ?? ips[0];
      let port = req.port ?? null;
      if (port) {
        host = (await findService())?.host ?? host;
      } else {
        for (let i = 0; i < 20 && !port; i++) {
          if (i && i % 4 === 0) ips = await this.freshIps(ips);
          const svc = await findService();
          if (svc) {
            host = svc.host;
            port = svc.port;
          } else await sleep(1500);
        }
      }
      if (!port) {
        throw new AdbError(
          "Could not find the pairing port. Keep the \"Pair device with pairing code\" dialog open and the phone on the same Wi-Fi as this computer, or type the port shown there.",
        );
      }
      // adbRaw, not adb(): its timeout message would contain the pairing code.
      const r = await adbRaw(["pair", `${host}:${port}`, code], { timeoutMs: 30_000 });
      const out = r.stdout.toString("utf8");
      if (!/successfully paired/i.test(out)) throw new AdbError(pairFailure(`${host}:${port}`, out, r));
      this.hooks.log?.("info", `paired with ${host}`);
      let serial: string | null = null;
      for (let i = 0; i < 15 && !serial; i++) {
        serial = (await this.findMatch(ips)) ?? (await this.tryMdnsConnect(ips));
        if (!serial) await sleep(1500);
      }
      if (!serial) throw new AdbError("Paired, but could not connect. Check that Wireless debugging is still on.");
      req.reply(true, `Paired and connected to ${serial}`);
      return serial;
    } catch (e) {
      req.reply(false, (e as Error).message);
      throw e;
    }
  }

  async homePackage(serial: string): Promise<string | null> {
    if (this.homeCache.has(serial)) return this.homeCache.get(serial)!;
    const out = await adb(
      shellArgs(serial, "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"),
      { timeoutMs: 8000, allowFail: true },
    ).catch(() => "");
    const pkg = parseHomePackage(out);
    this.homeCache.set(serial, pkg);
    return pkg;
  }

  async foreground(serial: string): Promise<{ pkg: string; activity: string } | null> {
    const a = await adb(shellArgs(serial, "dumpsys activity activities | grep -E 'ResumedActivity'"), {
      timeoutMs: 8000,
      allowFail: true,
    }).catch(() => "");
    const r = parseResumedActivity(a);
    if (r) return r;
    const w = await adb(shellArgs(serial, "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"), { timeoutMs: 8000, allowFail: true }).catch(() => "");
    return parseWindowFocus(w);
  }

  forget(): void {
    this.serial = null;
  }
}

/** Why `adb pair` failed. adb writes the reason to stderr, and an unreachable port only shows as a protocol fault. */
export function pairFailure(target: string, out: string, r: Pick<ExecResult, "stderr" | "code" | "timedOut">): string {
  if (r.timedOut) return `adb pair ${target} failed: no answer within 30 s. Check that the phone is on the same Wi-Fi as this computer.`;
  const why = [out.trim(), r.stderr.trim()].filter(Boolean).join(" ") || `exit code ${r.code}`;
  const hint = /protocol fault|unable to start pairing/i.test(why)
    ? ` This usually means the computer could not reach ${target}: check that the phone is on the same Wi-Fi and the pairing dialog is still open.`
    : "";
  return `adb pair ${target} failed: ${why}.${hint}`;
}

/** Port for classic adb over TCP; ADB_WARDEN_TCPIP_PORT=0 turns the attempt off. */
export function tcpipPort(): number {
  const v = process.env.ADB_WARDEN_TCPIP_PORT;
  if (v === undefined || v === "") return 5555;
  const n = Number(v);
  return Number.isInteger(n) && n > 0 && n < 65536 ? n : 0;
}

/** Quick TCP probe so closed ports do not cost an `adb connect` timeout each. */
export function portOpen(host: string, port: number, timeoutMs: number): Promise<boolean> {
  return new Promise((resolve) => {
    const s = net.createConnection({ host, port });
    const done = (ok: boolean) => { clearTimeout(t); s.destroy(); resolve(ok); };
    const t = setTimeout(() => done(false), timeoutMs);
    s.once("connect", () => done(true));
    s.once("error", () => done(false));
  });
}
