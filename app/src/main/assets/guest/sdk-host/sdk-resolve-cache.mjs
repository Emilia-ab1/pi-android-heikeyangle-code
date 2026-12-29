/**
 * `DefaultPackageManager.prototype.resolve()` 的内存缓存与并发去重。
 *
 * 根因：`session.new`、`session.reload`、`resources.list`（global + project 两遍）、
 * `resources.toggle`（写入前后两遍）都会重复调用 `DefaultPackageManager.resolve()`，
 * 每次全量扫盘上千次 fs syscall。
 *
 * 正确性保障：
 * - 缓存键包含 cwd、agentDir、排序后的内置扩展、global/project 资源设置字段，以及
 *   settings.json 与顶层资源目录的实时 `statSync` 指纹（外部 bash/git 改动立即自动失效）；
 * - 仅缓存「无缺失包跳过且 installFailures 为空」的完整结果，绝不污染自动装包语义；
 * - 并发相同 key 共享同一在途 Promise（resources.list 的 global/project 也能自动合并）；
 * - 命中与写入均做深拷贝，调用方修改返回对象不会污染缓存。
 */
import { statSync } from "node:fs";
import { homedir } from "node:os";
import { isAbsolute, join, resolve as resolvePath } from "node:path";
import { clearFsAccelCache } from "./sdk-fs-accel.mjs";

const PATCHED = Symbol.for("pi.android.resolveCache.patched.v1");
const MAX_ENTRIES = 16;
const TTL_MS = 60_000;
const RESOURCE_KEYS = ["packages", "extensions", "skills", "prompts", "themes"];

/** @type {Map<string, { value: any, ts: number }>} */
const cache = new Map();
/** @type {Map<string, Promise<{ value: any, cacheable: boolean }>>} */
const inflight = new Map();

function statStamp(p) {
  try {
    const st = statSync(p);
    return `${Math.trunc(st.mtimeMs)}:${st.size}:${st.ino}`;
  } catch {
    return "0";
  }
}

function stableJson(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableJson).join(",")}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${stableJson(value[k])}`).join(",")}}`;
}

function pickResourceSettings(settings) {
  if (!settings || typeof settings !== "object") return {};
  const out = {};
  for (const k of RESOURCE_KEYS) {
    if (settings[k] !== undefined) out[k] = settings[k];
  }
  return out;
}

function collectLocalPackagePaths(packages, baseDir) {
  const dirs = [];
  if (!Array.isArray(packages)) return dirs;
  for (const entry of packages) {
    const raw = typeof entry === "string" ? entry : entry?.source;
    if (typeof raw !== "string") continue;
    const s = raw.trim();
    if (!s || /^(npm:|git:|github:|https?:|ssh:|builtin:)/.test(s)) continue;
    dirs.push(isAbsolute(s) ? s : resolvePath(baseDir, s));
  }
  return dirs;
}

function computeFsFingerprint(cwd, agentDir, globalPicked, projectPicked) {
  const projectBase = join(cwd, ".pi");
  const paths = [
    join(agentDir, "settings.json"),
    join(agentDir, "extensions"),
    join(agentDir, "skills"),
    join(agentDir, "prompts"),
    join(agentDir, "themes"),
    join(projectBase, "settings.json"),
    join(projectBase, "extensions"),
    join(projectBase, "skills"),
    join(projectBase, "prompts"),
    join(projectBase, "themes"),
    join(homedir(), ".agents", "skills"),
    join(cwd, ".agents", "skills"),
    ...collectLocalPackagePaths(globalPicked.packages, agentDir),
    ...collectLocalPackagePaths(projectPicked.packages, projectBase),
  ];
  return paths.map(statStamp).join("|");
}

function buildCacheKey(pm) {
  const cwd = pm?.cwd;
  const agentDir = pm?.agentDir;
  const sm = pm?.settingsManager;
  if (
    typeof cwd !== "string" ||
    typeof agentDir !== "string" ||
    typeof sm?.getGlobalSettings !== "function" ||
    typeof sm?.getProjectSettings !== "function"
  ) {
    return null;
  }
  const globalPicked = pickResourceSettings(sm.getGlobalSettings());
  const projectPicked = pickResourceSettings(sm.getProjectSettings());
  const builtins = Array.isArray(pm.builtinExtensions)
    ? [...pm.builtinExtensions].map(String).sort()
    : [];
  const trusted = typeof sm.isProjectTrusted === "function" ? sm.isProjectTrusted() === true : true;
  const fsFp = computeFsFingerprint(cwd, agentDir, globalPicked, projectPicked);
  return stableJson({
    cwd,
    agentDir,
    trusted,
    builtins,
    global: globalPicked,
    project: projectPicked,
    fs: fsFp,
  });
}

function cloneResolved(value) {
  try {
    return structuredClone(value);
  } catch {
    return JSON.parse(JSON.stringify(value));
  }
}

function readCache(key) {
  const entry = cache.get(key);
  if (!entry) return undefined;
  if (Date.now() - entry.ts >= TTL_MS) {
    cache.delete(key);
    return undefined;
  }
  // LRU bump
  cache.delete(key);
  cache.set(key, entry);
  return entry.value;
}

function writeCache(key, value) {
  if (cache.size >= MAX_ENTRIES) {
    const oldest = cache.keys().next().value;
    if (oldest !== undefined) cache.delete(oldest);
  }
  cache.set(key, { value: cloneResolved(value), ts: Date.now() });
}

export function installResolveCache(sdk) {
  const proto = sdk?.DefaultPackageManager?.prototype;
  if (!proto || typeof proto.resolve !== "function") return false;
  if (proto.resolve[PATCHED]) return true;

  const origResolve = proto.resolve;
  const wrappedResolve = async function cachedResolve(onMissing) {
    const key = buildCacheKey(this);
    if (!key) return origResolve.call(this, onMissing);

    const hit = readCache(key);
    if (hit !== undefined) return cloneResolved(hit);

    const pending = inflight.get(key);
    if (pending) {
      const shared = await pending;
      if (shared.cacheable) return cloneResolved(shared.value);
      return origResolve.call(this, onMissing);
    }

    let hadMissing = false;
    const trackedOnMissing =
      typeof onMissing === "function"
        ? async (source) => {
            hadMissing = true;
            return onMissing(source);
          }
        : undefined;

    const run = (async () => {
      const res = await origResolve.call(this, trackedOnMissing);
      const failures = res?.installFailures;
      const hasFailures = Array.isArray(failures) && failures.length > 0;
      const cacheable = !hadMissing && !hasFailures;
      if (cacheable) writeCache(key, res);
      return { value: res, cacheable };
    })();

    inflight.set(key, run);
    try {
      const settled = await run;
      return cloneResolved(settled.value);
    } finally {
      if (inflight.get(key) === run) inflight.delete(key);
    }
  };

  Object.defineProperty(wrappedResolve, PATCHED, { value: true, enumerable: false });
  proto.resolve = wrappedResolve;
  return true;
}

export function invalidateResolveCache() {
  cache.clear();
  inflight.clear();
}

export function invalidateResourceCaches() {
  invalidateResolveCache();
  clearFsAccelCache();
}
