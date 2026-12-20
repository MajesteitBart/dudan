// Builds the signed release APK and prepares a GitHub release in artifacts/android-v<version>/:
// dudan-release-arm64-v8a-v<version>-<commit>.apk, SHA256SUMS and notes.md, the same layout as
// Ownkey Keyboard's releases. It prints the gh command that publishes them.
// Usage: node tools/release-apk.mjs --previous path/to/latest-shipped.apk
// Needs a clean checkout, the Android SDK, signing.properties and the keystore it names.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { checkBaseline, checkUpgrade, inspectApk } from "./apk-upgrade.mjs";

const root = fileURLToPath(new URL("..", import.meta.url));
const windows = process.platform === "win32";

function fail(message) {
  console.error(message);
  process.exit(1);
}

// Windows can only start .bat files through the shell, which doesn't quote arguments itself.
function run(command, args, options = {}) {
  const shell = windows && command.endsWith(".bat");
  const quote = (a) => (shell && /[\s"]/.test(a) ? `"${a}"` : a);
  return execFileSync(quote(command), args.map(quote), { cwd: root, encoding: "utf8", shell, ...options });
}

if (process.argv.length !== 4 || process.argv[2] !== "--previous" || !process.argv[3])
  fail("Usage: node tools/release-apk.mjs --previous path/to/latest-shipped.apk");

const gradle = readFileSync(join(root, "app/build.gradle.kts"), "utf8");
const field = (name, pattern) => gradle.match(pattern)?.[1] ?? fail(`Couldn't read ${name} from app/build.gradle.kts.`);
const version = field("versionName", /versionName = "([^"]+)"/);
const versionCode = field("versionCode", /versionCode = (\d+)/);
const packageName = field("applicationId", /applicationId = "([^"]+)"/);
const minSdk = Number(field("minSdk", /minSdk = (\d+)/));
const previous = inspectApk(process.argv[3]);
checkBaseline(previous, Number(versionCode));
if (!existsSync(join(root, "signing.properties"))) fail("signing.properties is missing, so the APK would be signed with the debug key.");
if (run("git", ["status", "--porcelain"]).trim()) fail("Commit your changes first. The file name records the commit.");
const commit = run("git", ["rev-parse", "HEAD"]).trim();

run(join(root, windows ? "gradlew.bat" : "gradlew"), ["--console=plain", "clean", "testDebugUnitTest", "assembleRelease"], { stdio: "inherit" });

const built = join(root, "app/build/outputs/apk/release/app-release.apk");
const candidate = inspectApk(built, { candidate: true });
checkUpgrade(previous, candidate);
if (candidate.package !== packageName || candidate.versionCode !== Number(versionCode) || candidate.versionName !== version)
  fail("The signed APK does not match app/build.gradle.kts.");
const cert = candidate.signerSHA256;

const tag = `android-v${version}`;
const outDir = join(root, "artifacts", tag);
mkdirSync(outDir, { recursive: true });
const apkName = `dudan-release-arm64-v8a-v${version}-${commit.slice(0, 7)}.apk`;
const apk = join(outDir, apkName);
copyFileSync(built, apk);
if (createHash("sha256").update(readFileSync(apk)).digest("hex") !== candidate.sha256)
  fail("The staged APK differs from the verified release.");
writeFileSync(join(outDir, "SHA256SUMS"), `${candidate.sha256}  ${apkName}\n`);

const androidVersion = { 31: "12", 32: "12L", 33: "13", 34: "14", 35: "15", 36: "16" }[minSdk] ?? `API ${minSdk}`;
writeFileSync(join(outDir, "notes.md"), `Production-signed Android APK for dudan ${version}.

- Package: \`${packageName}\`
- Version code: \`${versionCode}\`
- Build: release variant with R8/resource shrinking
- Commit: \`${commit}\`
- Signing certificate SHA-256: \`${cert}\`
- APK SHA-256: see \`SHA256SUMS\`

The APK is for 64-bit ARM phones (\`arm64-v8a\`) with Android ${androidVersion} (API ${minSdk}) or newer. On first use the app downloads its speech models on Wi-Fi; see [Model credits](https://github.com/MajesteitBart/dudan/blob/main/docs/reference.md#model-credits) for their licenses.

## What's new

-
`);

console.log(`
Prepared ${outDir}
  ${apkName}
  SHA256SUMS
  notes.md (fill in "What's new")

Publish with:
  gh release create ${tag} "artifacts/${tag}/${apkName}" "artifacts/${tag}/SHA256SUMS" --title "dudan v${version}" --notes-file "artifacts/${tag}/notes.md" --target ${commit}
`);
