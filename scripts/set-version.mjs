import fs from "node:fs";
import path from "node:path";

const args = process.argv.slice(2);
const disableMacosSigning = args.includes("--disable-macos-signing");
const versionArg = args.find((arg) => !arg.startsWith("--"));

if (!versionArg) {
  console.error("Usage: node scripts/set-version.mjs <version> [--disable-macos-signing]");
  process.exit(1);
}

const version = versionArg.trim().replace(/^[vV]/, "");
if (!version) {
  console.error("Version cannot be empty.");
  process.exit(1);
}

const packageJsonPath = new URL("../package.json", import.meta.url);
const tauriConfigPath = new URL("../src-tauri/tauri.conf.json", import.meta.url);

const packageJson = JSON.parse(fs.readFileSync(packageJsonPath, "utf8"));
packageJson.version = version;
fs.writeFileSync(packageJsonPath, `${JSON.stringify(packageJson, null, 2)}\n`);

// 默认只替换 version 字段，避免 JSON.stringify 重写整个文件带来无关格式 diff。
const tauriConfigText = fs.readFileSync(tauriConfigPath, "utf8");
if (!/"version"\s*:\s*"[^"]*"/.test(tauriConfigText)) {
  console.error("Failed to find version field in src-tauri/tauri.conf.json.");
  process.exit(1);
}
if (disableMacosSigning) {
  const tauriConfig = JSON.parse(tauriConfigText);
  tauriConfig.version = version;
  tauriConfig.bundle = tauriConfig.bundle ?? {};
  tauriConfig.bundle.macOS = tauriConfig.bundle.macOS ?? {};
  tauriConfig.bundle.macOS.signingIdentity = null;
  fs.writeFileSync(tauriConfigPath, `${JSON.stringify(tauriConfig, null, 2)}\n`);
} else {
  fs.writeFileSync(
    tauriConfigPath,
    tauriConfigText.replace(/("version"\s*:\s*")[^"]*(")/, `$1${version}$2`),
  );
}

const cargoTomlPaths = [
  new URL("../src-tauri/Cargo.toml", import.meta.url),
  new URL("../src-tauri/crates/suji-core/Cargo.toml", import.meta.url),
  new URL("../src-tauri/crates/suji-android/Cargo.toml", import.meta.url),
  new URL("../src-tauri/crates/suji-mcp/Cargo.toml", import.meta.url),
];

for (const tomlPath of cargoTomlPaths) {
  if (!fs.existsSync(tomlPath)) {
    continue;
  }
  const cargoToml = fs.readFileSync(tomlPath, "utf8");
  if (!/^version = "[^"]*"/m.test(cargoToml)) {
    console.error(`Failed to find version field in ${tomlPath.pathname}.`);
    process.exit(1);
  }
  // 允许对同一版本重复执行（幂等），不要用「替换前后内容相同」判断失败。
  const nextCargoToml = cargoToml.replace(/^version = "[^"]*"/m, `version = "${version}"`);
  fs.writeFileSync(tomlPath, nextCargoToml);
}

// Android 的 versionCode 必须递增，否则无法覆盖安装。
// 规则：major*1000000 + minor*1000 + patch（4.0.0 → 4000000）。
const [major = 0, minor = 0, patch = 0] = version
  .split(".")
  .map((part) => Number.parseInt(part, 10) || 0);
const versionCode = major * 1_000_000 + minor * 1_000 + patch;

// v4 纯原生 Android 工程（android-native/app/build.gradle.kts）
const nativeGradlePath = new URL("../android-native/app/build.gradle.kts", import.meta.url);
if (fs.existsSync(nativeGradlePath)) {
  const gradleOriginal = fs.readFileSync(nativeGradlePath, "utf8");
  if (
    !/^\s*versionCode\s*=\s*\d+/m.test(gradleOriginal) ||
    !/^\s*versionName\s*=\s*"[^"]*"/m.test(gradleOriginal)
  ) {
    console.error(
      "[version] android-native/app/build.gradle.kts 缺少 versionCode/versionName 字段。",
    );
    process.exit(1);
  }
  const gradleNext = gradleOriginal
    .replace(/^(\s*versionCode\s*=\s*)\d+/m, `$1${versionCode}`)
    .replace(/^(\s*versionName\s*=\s*)"[^"]*"/m, `$1"${version}"`);
  fs.writeFileSync(nativeGradlePath, gradleNext);
  console.log(
    `[version] 同步纯原生 Android Gradle: android-native/app/build.gradle.kts (versionName=${version}, versionCode=${versionCode})`,
  );
}

const androidPropsPaths = [
  new URL("../src-tauri/gen/android/app/tauri.properties", import.meta.url),
];
// 纯英文打包目录是机器相关的，通过环境变量指定，不写死进仓库。
if (process.env.FLORAL_ANDROID_BUILD_DIR) {
  androidPropsPaths.push(
    path.join(process.env.FLORAL_ANDROID_BUILD_DIR, "app", "tauri.properties"),
  );
}

for (const propsPath of androidPropsPaths) {
  if (!fs.existsSync(propsPath)) {
    continue;
  }
  const original = fs.readFileSync(propsPath, "utf8");
  const next = original
    .replace(/^tauri\.android\.versionName=.*$/m, `tauri.android.versionName=${version}`)
    .replace(/^tauri\.android\.versionCode=.*$/m, `tauri.android.versionCode=${versionCode}`);
  if (
    !/^tauri\.android\.versionName=/m.test(next) ||
    !/^tauri\.android\.versionCode=/m.test(next)
  ) {
    console.error(`[version] ${propsPath} 缺少 versionName/versionCode 字段。`);
    process.exit(1);
  }
  fs.writeFileSync(propsPath, next.endsWith("\n") ? next : `${next}\n`);
  console.log(`[version] 同步旧版 Android 配置: ${propsPath} (versionCode=${versionCode})`);
}

console.log(
  `Synced package.json, tauri.conf.json, Cargo workspace crates, and android-native Gradle to ${version} (versionCode ${versionCode}).`,
);
