"use strict";

const assert = require("node:assert/strict");
const crypto = require("crypto");
const { promisify } = require("util");
const { spawnSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

process.env.CREDENTIALS_KEY = process.env.CREDENTIALS_KEY || "unit-test-key";
const scryptAsync = promisify(crypto.scrypt);
const security = require("../security");
const eventParser = require("../eventParser");
const autoFavorites = require("../auto-favorites");

test("runtime is Node 26", () => {
  assert.equal(process.versions.node.split(".")[0], "26");
});

test("every source file parses", () => {
  const files = fs.readdirSync(path.join(__dirname, "..")).filter((name) => name.endsWith(".js"));
  for (const name of files) {
    const result = spawnSync(process.execPath, ["--check", name], {
      cwd: path.join(__dirname, ".."),
      encoding: "utf8"
    });
    assert.equal(result.status, 0, `${name}\n${result.stderr}`);
  }
});

test("password hashes match scryptSync and verify", async () => {
  const password = "correct horse";
  const stored = await security.hashPassword(password);
  assert.match(stored, /^scrypt\$[0-9a-f]+\$[0-9a-f]+$/);
  const [, salt, hex] = stored.split("$");
  const sync = crypto.scryptSync(password, salt, 64);
  const asyncDerived = await scryptAsync(password, salt, 64);
  assert.deepEqual(asyncDerived, sync);
  assert.equal(sync.toString("hex"), hex);
  assert.equal(await security.verifyPassword(password, stored), true);
  assert.equal(await security.verifyPassword("wrong-password", stored), false);
  assert.equal(await security.verifyPassword(password, "not-a-hash"), false);
});

test("provider secrets round-trip with AES-256-GCM", () => {
  process.env.CREDENTIALS_KEY = process.env.CREDENTIALS_KEY || "unit-test-key";
  const cipher = security.encryptSecret("portal-secret");
  assert.match(cipher, /^enc:v1:/);
  assert.equal(security.decryptSecret(cipher), "portal-secret");
  assert.equal(security.decryptSecret("plain"), "plain");
  const login = security.decryptLogin(security.encryptLogin({ mode: "xtream", password: "pw", username: "u" }));
  assert.equal(login.password, "pw");
  assert.equal(login.username, "u");
});

test("private provider URLs are rejected and public IPs are allowed", async () => {
  await assert.rejects(() => security.assertSafeProviderUrl("http://127.0.0.1/player_api.php"), /private|reserved|not allowed/i);
  await assert.rejects(() => security.assertSafeProviderUrl("http://192.168.1.20/live"), /private|reserved|not allowed/i);
  await assert.rejects(() => security.assertSafeProviderUrl("ftp://example.com/list"), /http/);
  const saved = await security.assertSafeProviderUrl("https://1.1.1.1/player_api.php");
  assert.equal(saved, "https://1.1.1.1/player_api.php");
});

test("event parser flags placeholders and non-event channels", () => {
  assert.equal(eventParser.isPlaceholderEvent("TBD"), true);
  assert.equal(eventParser.isPlaceholderEvent(""), true);
  assert.equal(eventParser.isPlaceholderEvent("ESPN News"), false);
  const plain = eventParser.inspectEvent("ESPN News");
  assert.equal(plain.isEventSlot, false);
  assert.equal(eventParser.isLiveNow(plain), true);
});

test("auto favorites returns a list for an empty catalog", () => {
  const local = autoFavorites.localPicks([], 40.7, -74.0);
  assert.ok(Array.isArray(local.picks));
  assert.ok(Array.isArray(autoFavorites.sportsPicks([])));
  assert.ok(Array.isArray(autoFavorites.nationalPicks([])));
  const packaged = autoFavorites.packagePicks("hulu", [], null, null);
  assert.ok(Array.isArray(packaged.picks));
});
