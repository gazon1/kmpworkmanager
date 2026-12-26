// Copies the semantic-release version into every user-facing version reference.
//
// semantic-release is the only version calculator. This local prepare plugin
// takes `nextRelease.version` and writes it into:
//
//   * gradle.properties (`VERSION_NAME`), which every module uses for its
//     Gradle publication version and which the HTTP module uses for the
//     generated `LIBRARY_VERSION` constant;
//   * the JitPack dependency coordinates in the installation documentation.
//
// The coordinate rule is deliberately narrow: only the current JitPack
// coordinates (`com.github.gazon1.kmpworkmanager:<module>:vX.Y.Z`, the exact
// Git tag) in a dependency declaration are rewritten. Historical notes,
// migration guides and the deliberate Ktor 2 pin are never touched, and the
// operation is idempotent.
//
// The plugin is a file of this repository, named by a path in .releaserc.json,
// just like the notes limit plugin. It adds no dependency to the release
// toolchain.
const fs = require("node:fs");
const path = require("node:path");

const VERSIONED_DOCS = [
  "README.md",
  "kmpworker/README.md",
  "kmpworker-core/README.md",
  "kmpworker-jvm/README.md",
  "kmpworker-jvm-durable/README.md",
  "kmpworker-room-durable/README.md",
  "kmpworker-ksp/README.md",
  "kmpworker-testing/README.md",
  "docs/jvm-backend.md",
  "docs/jvm-durable-backend.md",
  "docs/backend-developer-guide.md",
  "docs/platform-setup.md",
  "docs/quickstart.md",
  "docs/TROUBLESHOOTING.md",
  "docs/BUILTIN_WORKERS_GUIDE.md",
];

// JitPack versions are the exact Git tag, including the leading `v` of `vX.Y.Z`.
const COORDINATE_PATTERN =
  /((?:implementation|api|testImplementation|ksp|kapt|compileOnly|runtimeOnly)\(\s*"com\.github\.gazon1\.kmpworkmanager:[A-Za-z0-9._-]+:)v?\d+\.\d+\.\d+(")/g;

// The README of the Android facade also shows a Gradle version-catalog snippet.
const CATALOG_PATTERN = /(kmpworkmanager\s*=\s*")v?\d+\.\d+\.\d+(")/g;

function syncGradleProperties(content, version) {
  if (!/^VERSION_NAME=.*$/m.test(content)) {
    throw new Error("gradle.properties has no VERSION_NAME line to update");
  }
  return content.replace(/^VERSION_NAME=.*$/m, `VERSION_NAME=${version}`);
}

function syncCoordinates(content, version) {
  const tag = `v${version}`;
  return content
    .replace(COORDINATE_PATTERN, (_match, prefix, suffix) => `${prefix}${tag}${suffix}`)
    .replace(CATALOG_PATTERN, (_match, prefix, suffix) => `${prefix}${tag}${suffix}`);
}

function prepare(pluginConfig, context) {
  // semantic-release calls every lifecycle hook as (pluginConfig, context). Accept a
  // directly-invoked single context argument too, so the plugin stays easy to unit test.
  const resolvedContext = context === undefined ? pluginConfig : context;
  const version = resolvedContext && resolvedContext.nextRelease && resolvedContext.nextRelease.version;
  if (!version) {
    throw new Error("semantic-release-version-sync needs nextRelease.version");
  }
  const cwd = (resolvedContext && resolvedContext.cwd) || process.cwd();
  const logger = resolvedContext && resolvedContext.logger;

  const changed = [];
  const propertiesPath = path.join(cwd, "gradle.properties");
  const properties = fs.readFileSync(propertiesPath, "utf8");
  const nextProperties = syncGradleProperties(properties, version);
  if (nextProperties !== properties) {
    fs.writeFileSync(propertiesPath, nextProperties);
    changed.push("gradle.properties");
  }

  for (const file of VERSIONED_DOCS) {
    const filePath = path.join(cwd, file);
    if (!fs.existsSync(filePath)) {
      continue;
    }
    const content = fs.readFileSync(filePath, "utf8");
    const next = syncCoordinates(content, version);
    if (next !== content) {
      fs.writeFileSync(filePath, next);
      changed.push(file);
    }
  }

  if (logger && typeof logger.log === "function") {
    logger.log(`Synced version ${version} in ${changed.length} file(s): ${changed.join(", ")}`);
  }
  return changed;
}

module.exports = { prepare, syncGradleProperties, syncCoordinates };
module.exports.VERSIONED_DOCS = VERSIONED_DOCS;
