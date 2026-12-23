// Read the signed archives, including builds delivered outside the public release channel.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("..", import.meta.url));
const packageId = "nl.bartvandermeeren.aight";
// A local worktree can lag the last private delivery. Update this floor after shipping a new build.
const shippedFloor = 69;
const shippedWidgets = [
  "nl.bartvandermeeren.dudan.data.LatestMessagesWidget",
  "nl.bartvandermeeren.dudan.data.TodayWidget",
];

function buildTools() {
  const local = join(root, "local.properties");
  const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT ||
    (existsSync(local) && readFileSync(local, "utf8").match(/^sdk\.dir=(.*)$/m)?.[1].replace(/\\([:\\])/g, "$1"));
  if (!sdk) throw Error("Set ANDROID_HOME or sdk.dir to verify the APK.");
  const dir = join(sdk, "build-tools");
  const newest = readdirSync(dir).filter(v => /^\d+\.\d+\.\d+$/.test(v))
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true })).at(-1);
  if (!newest) throw Error("Install Android SDK build tools.");
  return join(dir, newest);
}

export function inspectApk(file, { candidate = false } = {}) {
  const apk = resolve(file);
  const tools = buildTools();
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", "java") : "java";
  const run = (bin, ...args) => execFileSync(bin, args, { encoding: "utf8", windowsHide: true, maxBuffer: 8 << 20 });
  const signatures = run(java, "-jar", join(tools, "lib", "apksigner.jar"), "verify", "--print-certs", apk);
  // Build tools 36 uses "Signer #1". Version 37 prints the signature scheme instead.
  const signers = [...new Set([...signatures.matchAll(/^(?:Signer #\d+|V\d+(?:\.\d+)? Signer:) certificate SHA-256 digest: ([0-9a-f]{64})\s*$/gmi)]
    .map(match => match[1].toLowerCase()))];
  if (signers.length !== 1 || /CN=Android Debug/i.test(signatures)) throw Error("Expected one verified release signer.");
  const aapt = join(tools, process.platform === "win32" ? "aapt2.exe" : "aapt2");
  const info = run(aapt, "dump", "badging", apk);
  const metadata = info.match(/^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'/m);
  if (!metadata || /^application-debuggable\b/m.test(info)) throw Error("Expected a release APK with package metadata.");
  const abi = [...(info.match(/^native-code:(.*)$/m)?.[1] ?? "").matchAll(/'([^']+)'/g)].map(m => m[1]);
  const manifest = run(aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", apk);
  const widgets = manifest.split(/\r?\n\s*E: receiver\b/).slice(1).map(block => {
    const receiver = block.split(/\r?\n\s*E: (?:receiver|provider|service|activity|activity-alias)\b/)[0];
    if (!receiver.includes('"android.appwidget.provider"') || !receiver.includes('"android.appwidget.action.APPWIDGET_UPDATE"')) return null;
    return receiver.match(/android:name\([^)]+\)="([^"]+)"/)?.[1];
  }).filter(Boolean).sort();
  // JNI_OnLoad resolves this by name. A missing class aborts the process before Kotlin can catch it.
  // Inspect only the candidate so an affected release can still serve as the upgrade baseline.
  if (candidate) {
    const cli = resolve(tools, "..", "..", "cmdline-tools", "latest");
    const analyzer = join(cli, "lib", "apkanalyzer-classpath.jar");
    if (!existsSync(analyzer)) throw Error("Install Android SDK Command-line Tools (latest) to inspect Live bindings.");
    const code = run(java, "-Dcom.android.sdklib.toolsdir=" + cli, "-cp", analyzer,
      "com.android.tools.apk.analyzer.ApkAnalyzerCli", "dex", "code", "--class", "org.jni_zero.JniZero", apk);
    checkLiveBinding(code);
  }
  return {
    package: metadata[1], versionCode: Number(metadata[2]), versionName: metadata[3], abi, widgets,
    signerSHA256: signers[0], sha256: createHash("sha256").update(readFileSync(apk)).digest("hex"),
  };
}

export function checkLiveBinding(code) {
  if (!/^\.method [^\r\n]*\bstatic\b[^\r\n]* init\(\)\[Ljava\/lang\/Object;\s*$/m.test(code))
    throw Error("Missing WebRTC JNI entry point org.jni_zero.JniZero.init in the release APK.");
}

export function checkBaseline(previous, code) {
  if (previous.package !== packageId) throw Error("The shipped APK has the wrong package.");
  if (!Number.isSafeInteger(previous.versionCode) || previous.versionCode < shippedFloor)
    throw Error(`Stale shipped APK. Use the latest delivered Android package, at least code ${shippedFloor}.`);
  if (!Number.isSafeInteger(code) || code <= previous.versionCode)
    throw Error(`Upgrade refused. Code ${code} must exceed the shipped code ${previous.versionCode}.`);
}

export function checkUpgrade(previous, candidate) {
  checkBaseline(previous, candidate.versionCode);
  if (candidate.package !== previous.package) throw Error("Application ID changed.");
  if (!previous.signerSHA256 || previous.signerSHA256 !== candidate.signerSHA256) throw Error("Release signer changed.");
  for (const info of [previous, candidate]) {
    if (info.abi.length !== 1 || info.abi[0] !== "arm64-v8a") throw Error("Expected an arm64-v8a release.");
  }
  for (const name of shippedWidgets) {
    if (!previous.widgets.includes(name)) throw Error("The shipped APK is missing an expected widget provider.");
  }
  for (const name of previous.widgets) {
    if (!candidate.widgets.includes(name)) throw Error(`Widget provider removed: ${name}`);
  }
  return { previous, candidate };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (process.argv.length !== 4) throw Error("Usage: node tools/apk-upgrade.mjs <latest-shipped.apk> <candidate.apk>");
  const [shipped, candidate] = process.argv.slice(2);
  console.log(JSON.stringify(checkUpgrade(inspectApk(shipped), inspectApk(candidate, { candidate: true })), null, 2));
}
