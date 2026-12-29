import test from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, realpathSync, rmSync, symlinkSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

import { clearFsAccelCache, installSdkFsAccel } from "../../app/src/main/assets/guest/sdk-host/sdk-fs-accel.mjs";
import {
  installResolveCache,
  invalidateResolveCache,
  invalidateResourceCaches,
} from "../../app/src/main/assets/guest/sdk-host/sdk-resolve-cache.mjs";

function makeTempDir(prefix) {
  return mkdtempSync(join(tmpdir(), prefix));
}

test("sdk-resolve-cache: caches complete resolve, clones outputs, and coalesces concurrent calls", async () => {
  const dir = makeTempDir("pi-res-cache-");
  const cwd = join(dir, "work");
  const agentDir = join(dir, "agent");
  mkdirSync(cwd, { recursive: true });
  mkdirSync(agentDir, { recursive: true });
  writeFileSync(join(agentDir, "settings.json"), "{}");

  try {
    invalidateResourceCaches();
    let calls = 0;
    class FakePackageManager {
      constructor({ cwd, agentDir, settingsManager, builtinExtensions }) {
        this.cwd = cwd;
        this.agentDir = agentDir;
        this.settingsManager = settingsManager;
        this.builtinExtensions = builtinExtensions ?? [];
      }
      async resolve(_onMissing) {
        calls++;
        await new Promise((r) => setTimeout(r, 15));
        return {
          extensions: [{ path: "/a/ext.ts", enabled: true }],
          skills: [],
          prompts: [],
          themes: [],
          installFailures: [],
        };
      }
    }

    const sdk = { DefaultPackageManager: FakePackageManager };
    assert.equal(installResolveCache(sdk), true);

    const sm = {
      getGlobalSettings: () => ({ packages: [] }),
      getProjectSettings: () => ({}),
      isProjectTrusted: () => true,
    };

    const pm1 = new sdk.DefaultPackageManager({ cwd, agentDir, settingsManager: sm, builtinExtensions: ["mcp"] });
    const pm2 = new sdk.DefaultPackageManager({ cwd, agentDir, settingsManager: sm, builtinExtensions: ["mcp"] });

    // Concurrent identical resolves coalesce into 1 call
    const [r1, r2] = await Promise.all([pm1.resolve(), pm2.resolve()]);
    assert.equal(calls, 1);
    assert.deepEqual(r1, r2);

    // Caller mutation must NOT pollute cached value
    r1.extensions.push({ path: "/mutated.ts", enabled: false });
    const r3 = await pm1.resolve();
    assert.equal(calls, 1);
    assert.equal(r3.extensions.length, 1);

    // Explicit invalidation forces re-resolve
    invalidateResolveCache();
    await pm1.resolve();
    assert.equal(calls, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("sdk-resolve-cache: never caches skipped missing packages or installFailures", async () => {
  const dir = makeTempDir("pi-res-missing-");
  const cwd = join(dir, "work");
  const agentDir = join(dir, "agent");
  mkdirSync(cwd, { recursive: true });
  mkdirSync(agentDir, { recursive: true });

  try {
    invalidateResourceCaches();
    let calls = 0;
    let mode = "missing";

    class FakePackageManager {
      constructor({ cwd, agentDir, settingsManager }) {
        this.cwd = cwd;
        this.agentDir = agentDir;
        this.settingsManager = settingsManager;
        this.builtinExtensions = [];
      }
      async resolve(onMissing) {
        calls++;
        if (mode === "missing" && onMissing) {
          await onMissing("npm:missing-pkg");
          return { extensions: [], skills: [], prompts: [], themes: [], installFailures: [] };
        }
        if (mode === "fail") {
          return { extensions: [], skills: [], prompts: [], themes: [], installFailures: [{ source: "npm:bad" }] };
        }
        return { extensions: [{ path: "/ok.ts" }], skills: [], prompts: [], themes: [], installFailures: [] };
      }
    }

    const sdk = { DefaultPackageManager: FakePackageManager };
    installResolveCache(sdk);
    const sm = { getGlobalSettings: () => ({}), getProjectSettings: () => ({}), isProjectTrusted: () => false };
    const pm = new sdk.DefaultPackageManager({ cwd, agentDir, settingsManager: sm });

    // Skip-missing call must NOT be cached
    await pm.resolve(async () => "skip");
    assert.equal(calls, 1);
    mode = "ok";
    const res = await pm.resolve();
    assert.equal(calls, 2);
    assert.equal(res.extensions.length, 1);

    // installFailures must NOT be cached
    invalidateResolveCache();
    mode = "fail";
    await pm.resolve();
    assert.equal(calls, 3);
    mode = "ok";
    const res2 = await pm.resolve();
    assert.equal(calls, 4);
    assert.equal(res2.extensions.length, 1);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("sdk-resolve-cache: auto-invalidates when filesystem resource dir or project trust changes", async () => {
  const dir = makeTempDir("pi-res-fs-");
  const cwd = join(dir, "work");
  const agentDir = join(dir, "agent");
  const skillsDir = join(agentDir, "skills");
  mkdirSync(cwd, { recursive: true });
  mkdirSync(skillsDir, { recursive: true });

  try {
    invalidateResourceCaches();
    let calls = 0;
    let trusted = false;

    class FakePackageManager {
      constructor({ cwd, agentDir, settingsManager }) {
        this.cwd = cwd;
        this.agentDir = agentDir;
        this.settingsManager = settingsManager;
        this.builtinExtensions = [];
      }
      async resolve() {
        calls++;
        return { extensions: [], skills: [], prompts: [], themes: [], installFailures: [] };
      }
    }

    const sdk = { DefaultPackageManager: FakePackageManager };
    installResolveCache(sdk);
    const sm = {
      getGlobalSettings: () => ({}),
      getProjectSettings: () => ({}),
      isProjectTrusted: () => trusted,
    };
    const pm = new sdk.DefaultPackageManager({ cwd, agentDir, settingsManager: sm });

    await pm.resolve();
    assert.equal(calls, 1);

    // Trust toggle changes cache key immediately
    trusted = true;
    await pm.resolve();
    assert.equal(calls, 2);

    // External fs change in skills dir (e.g. from bash tool) changes mtime fingerprint
    await new Promise((r) => setTimeout(r, 20));
    mkdirSync(join(skillsDir, "new-skill"));
    await pm.resolve();
    assert.equal(calls, 3);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("sdk-fs-accel: caches non-symlink realpathSync inside piDir and never caches symlinks", async () => {
  const dir = makeTempDir("pi-fs-accel-");
  const fakePiDir = join(dir, "fake-pi");
  const targetA = join(dir, "a.txt");
  const targetB = join(dir, "b.txt");
  const linkPath = join(dir, "link.txt");
  mkdirSync(fakePiDir, { recursive: true });
  writeFileSync(targetA, "a");
  writeFileSync(targetB, "b");
  symlinkSync(targetA, linkPath);

  const probeMod = join(fakePiDir, "probe.mjs");
  writeFileSync(
    probeMod,
    `import { realpathSync } from "node:fs";
export const runRealpath = (p) => realpathSync(p);
`,
  );

  try {
    const installed = installSdkFsAccel(fakePiDir);
    if (!installed) {
      // Node version without Module.registerHooks (e.g., < 22.15) cleanly no-ops
      return;
    }
    const { runRealpath } = await import(pathToFileURL(probeMod).href);

    // Non-symlink resolves accurately and populates cache
    const expectedA = realpathSync(targetA);
    assert.equal(runRealpath(targetA), expectedA);
    assert.equal(runRealpath(targetA), expectedA);

    // Symlink must NOT be cached — re-pointing immediately reflects targetB
    assert.equal(runRealpath(linkPath), expectedA);
    unlinkSync(linkPath);
    symlinkSync(targetB, linkPath);
    assert.equal(runRealpath(linkPath), realpathSync(targetB));

    clearFsAccelCache();
    assert.equal(runRealpath(targetA), expectedA);
  } finally {
    clearFsAccelCache();
    rmSync(dir, { recursive: true, force: true });
  }
});
