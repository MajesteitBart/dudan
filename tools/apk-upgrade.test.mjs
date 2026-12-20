import assert from "node:assert/strict";
import { test } from "node:test";
import { checkBaseline, checkUpgrade } from "./apk-upgrade.mjs";

const shipped = {
  package: "nl.bartvandermeeren.aight",
  versionName: "0.8.28",
  versionCode: 60,
  signerSHA256: "1".repeat(64),
  abi: ["arm64-v8a"],
  widgets: [
    "nl.bartvandermeeren.dudan.data.LatestMessagesWidget",
    "nl.bartvandermeeren.dudan.data.TodayWidget",
  ],
};
const next = { ...shipped, versionName: "0.9.0-live.2", versionCode: 61 };

test("the private Today release upgrades to Live with both widgets", () => {
  assert.deepEqual(checkUpgrade(shipped, next), { previous: shipped, candidate: next });
});

test("an older public build cannot stand in for the latest private delivery", () => {
  assert.throws(() => checkBaseline({ ...shipped, versionCode: 55 }, 56), /Stale shipped APK/);
  assert.throws(() => checkBaseline({ ...shipped, versionCode: 56 }, 61), /Stale shipped APK/);
});

test("a larger version name cannot override a downgrade, duplicate or invalid code", () => {
  for (const versionCode of [56, 60, 61.5, NaN]) {
    assert.throws(() => checkUpgrade(shipped, { ...next, versionCode }), /must exceed/);
  }
  assert.throws(() => checkUpgrade(next, next), /must exceed/);
});

test("both packages and the verified release signer must match", () => {
  assert.throws(() => checkUpgrade({ ...shipped, package: "other" }, next), /wrong package/);
  assert.throws(() => checkUpgrade(shipped, { ...next, package: "other" }), /Application ID/);
  assert.throws(() => checkUpgrade(shipped, { ...next, signerSHA256: "2".repeat(64) }), /signer/);
});

test("missing and emulator ABIs fail the arm64 check", () => {
  for (const abi of [[], ["x86_64"], ["arm64-v8a", "x86_64"]]) {
    assert.throws(() => checkUpgrade(shipped, { ...next, abi }), /arm64-v8a/);
  }
});

test("losing either widget or failing to read the old receivers blocks the release", () => {
  for (const widget of shipped.widgets)
    assert.throws(() => checkUpgrade(shipped, { ...next, widgets: [widget] }), /provider removed/);
  assert.throws(() => checkUpgrade({ ...shipped, widgets: [] }, { ...next, widgets: [] }), /missing an expected/);
});
