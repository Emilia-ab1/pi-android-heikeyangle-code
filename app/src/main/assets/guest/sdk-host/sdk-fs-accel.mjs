/**
 * 针对官方 Pi SDK（pi-coding-agent）的 `realpathSync` 短时缓存。
 *
 * 根因：一次 `DefaultPackageManager.resolve()` / `ResourceLoader.reload()` / `ConfigSelectorComponent`
 * 会对同一批数百条资源路径反复调用 `realpathSync`，在 Android/proot 下每次都是昂贵的内核 syscall 链。
 *
 * 原则：
 * - 仅作用于 `piDir` 内部模块导入的 `node:fs` / `fs`，不污染用户代码或外部包；
 * - 未命中时始终调用内核原生 `realpathSync` 获取精确规范路径（不猜测祖先目录，软链父目录同样 100% 准确）；
 * - 仅缓存自身非软链、无 options、绝对 POSIX 路径的成功结果，短 TTL（5s）+ 有界容量（2048），
 *   任何文件/设置/包写入或重载都会主动清空。
 */
import Module from "node:module";
import { pathToFileURL } from "node:url";

const STATE_KEY = Symbol.for("pi.android.sdkFsAccel.state.v1");

function getSharedState() {
  let state = globalThis[STATE_KEY];
  if (!state) {
    state = { cache: new Map(), ttlMs: 5000, maxEntries: 2048 };
    globalThis[STATE_KEY] = state;
  }
  return state;
}

const SHIM_SOURCE = `
import * as nativeFs from "node:fs";
const STATE_KEY = Symbol.for("pi.android.sdkFsAccel.state.v1");
function getState() {
  let s = globalThis[STATE_KEY];
  if (!s) {
    s = { cache: new Map(), ttlMs: 5000, maxEntries: 2048 };
    globalThis[STATE_KEY] = s;
  }
  return s;
}
function cachedRealpath(nativeFn, p, options) {
  if (options !== undefined || typeof p !== "string" || !p.startsWith("/") || process.platform === "win32") {
    return nativeFn(p, options);
  }
  const state = getState();
  const now = Date.now();
  const hit = state.cache.get(p);
  if (hit !== undefined && now - hit.ts < state.ttlMs) {
    return hit.value;
  }
  const resolved = nativeFn(p);
  try {
    if (!nativeFs.lstatSync(p).isSymbolicLink()) {
      if (state.cache.size >= state.maxEntries) state.cache.clear();
      state.cache.set(p, { value: resolved, ts: now });
    }
  } catch {
    // 无法 lstat 时不缓存，直接返回真实结果
  }
  return resolved;
}
function realpathSync(p, options) {
  return cachedRealpath(nativeFs.realpathSync, p, options);
}
realpathSync.native = function realpathSyncNative(p, options) {
  return cachedRealpath(nativeFs.realpathSync.native ?? nativeFs.realpathSync, p, options);
};
export * from "node:fs";
export { realpathSync };
const patchedDefault = Object.assign(Object.create(Object.getPrototypeOf(nativeFs)), nativeFs, { realpathSync });
export default patchedDefault;
`;

const SHIM_URL = `data:text/javascript;base64,${Buffer.from(SHIM_SOURCE, "utf8").toString("base64")}`;

let installedFor = null;

export function installSdkFsAccel(piDir) {
  if (!piDir || typeof Module.registerHooks !== "function") return false;
  let prefix;
  try {
    prefix = pathToFileURL(piDir).href;
    if (!prefix.endsWith("/")) prefix += "/";
  } catch {
    return false;
  }
  if (installedFor === prefix) return true;
  installedFor = prefix;
  getSharedState();
  Module.registerHooks({
    resolve(specifier, context, nextResolve) {
      if (
        (specifier === "node:fs" || specifier === "fs") &&
        typeof context?.parentURL === "string" &&
        context.parentURL.startsWith(prefix)
      ) {
        return { url: SHIM_URL, shortCircuit: true };
      }
      return nextResolve(specifier, context);
    },
  });
  return true;
}

export function clearFsAccelCache() {
  globalThis[STATE_KEY]?.cache?.clear();
}
