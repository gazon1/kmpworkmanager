// Guard for an unfinished semantic-release publication.
//
// @semantic-release/git pushes the release commit during `prepare`, while semantic-release
// pushes the tag only after `prepare` finishes. If the job dies between the two, a rerun sees
// the old github.sha while origin/main already points at the release commit. This plugin runs
// inside semantic-release, after the version was calculated and before any files are written:
//
//   - verifies the recovery state again and the calculated version matches the release
//     commit message / tag absence;
//   - refuses a release commit whose version references or CHANGELOG section do not exactly
//     match, instead of silently creating a second release commit or duplicate changelog entry;
//   - for a valid recovery, removes the already-present generated notes block from
//     CHANGELOG.md immediately before @semantic-release/changelog runs. The changelog plugin
//     then writes the exact same block back, so the working tree stays clean and
//     @semantic-release/git does not create a second release commit.
//
// The state contract is shared with scripts/release/semantic-release-release-state.cjs.
const fs = require("node:fs");
const path = require("node:path");

const versionSync = require(path.join(__dirname, "semantic-release-version-sync.cjs"));
const releaseState = require(path.join(__dirname, "semantic-release-release-state.cjs"));

let activeRecovery = null;
let changelogBackup = null;
let changelogBackupPath = null;

function changelogOptions(cwd) {
  const defaults = { changelogFile: "CHANGELOG.md", changelogTitle: "" };
  try {
    const config = JSON.parse(
      fs.readFileSync(path.join(cwd, ".releaserc.json"), "utf8")
    );
    const entry = (config.plugins || []).find((plugin) =>
      Array.isArray(plugin)
        ? plugin[0] === "@semantic-release/changelog"
        : plugin === "@semantic-release/changelog"
    );
    const options = Array.isArray(entry) && entry[1] ? entry[1] : {};
    return {
      changelogFile: options.changelogFile || defaults.changelogFile,
      changelogTitle: options.changelogTitle || defaults.changelogTitle,
    };
  } catch {
    return defaults;
  }
}

function detectRecovery(context) {
  const cwd = context.cwd;
  const env = context.env || process.env;
  const envMode = env.RELEASE_MODE;

  if (envMode === "recovery" || envMode === "normal") {
    const targetSha = env.RELEASE_TARGET_SHA;
    if (!targetSha) {
      throw new Error(`RELEASE_MODE=${envMode} requires RELEASE_TARGET_SHA`);
    }
    const state = releaseState.inspectReleaseState({
      cwd,
      targetSha,
      fetch: true,
    });
    if (state.mode !== envMode) {
      throw new Error(
        `release state changed from ${envMode} to ${state.mode}; refusing to continue`
      );
    }
    if (env.RELEASE_MAIN_TIP && state.mainTip !== env.RELEASE_MAIN_TIP) {
      throw new Error(
        `origin/main moved from ${env.RELEASE_MAIN_TIP} to ${state.mainTip}; refusing to continue`
      );
    }
    if (env.RELEASE_CHECKOUT_SHA && state.checkoutSha !== env.RELEASE_CHECKOUT_SHA) {
      throw new Error(
        `resolved release commit changed from ${env.RELEASE_CHECKOUT_SHA} to ${state.checkoutSha}; refusing to continue`
      );
    }
    if (
      envMode === "recovery" &&
      env.RELEASE_VERSION &&
      state.version !== env.RELEASE_VERSION
    ) {
      throw new Error(
        `release version changed from ${env.RELEASE_VERSION} to ${state.version}; refusing to continue`
      );
    }
    const head = releaseState.gitOutput(cwd, ["rev-parse", "HEAD"]);
    if (head !== state.checkoutSha) {
      throw new Error(`HEAD ${head} is not the resolved release commit ${state.checkoutSha}`);
    }
    if (envMode === "normal") {
      return null;
    }
    return {
      version: state.version,
      targetSha,
      mainTip: state.mainTip,
      checkoutSha: state.checkoutSha,
    };
  }
  if (envMode !== undefined && envMode !== "") {
    throw new Error(`unknown RELEASE_MODE: ${envMode}`);
  }

  // Direct/local semantic-release invocation without the workflow environment: recognise an
  // unfinished release commit only when the tag is still missing. A completed release
  // (tag exists) stays a normal semantic-release no-op instead of a recovery failure.
  const head = releaseState.gitOutput(cwd, ["rev-parse", "HEAD"]);
  const rawMessage = releaseState.runGit(cwd, ["log", "-1", "--format=%B", head]).stdout;
  const parsed = releaseState.parseReleaseMessage(rawMessage);
  if (!parsed || releaseState.tagExists(cwd, parsed.tag)) {
    return null;
  }
  const fields = releaseState
    .gitOutput(cwd, ["rev-list", "--parents", "-n", "1", head])
    .split(/\s+/)
    .filter(Boolean);
  if (fields.length !== 2) {
    throw new Error(
      `release commit ${head} must have exactly one parent to be recovered`
    );
  }
  const versionName = releaseState.versionNameAt(cwd, head);
  if (versionName !== parsed.version) {
    throw new Error(
      `release commit ${head} names version ${parsed.version} but its gradle.properties ` +
        `VERSION_NAME is ${versionName === null ? "(missing)" : versionName}`
    );
  }
  return {
    version: parsed.version,
    targetSha: fields[1],
    mainTip: head,
    checkoutSha: head,
  };
}

function assertVersionReferencesSynchronized(cwd, version) {
  const propertiesPath = path.join(cwd, "gradle.properties");
  const properties = fs.readFileSync(propertiesPath, "utf8");
  if (versionSync.syncGradleProperties(properties, version) !== properties) {
    throw new Error(
      `release commit's gradle.properties is not synchronized with version ${version}; refusing recovery`
    );
  }
  for (const file of versionSync.VERSIONED_DOCS) {
    const filePath = path.join(cwd, file);
    if (!fs.existsSync(filePath)) {
      continue;
    }
    const content = fs.readFileSync(filePath, "utf8");
    if (versionSync.syncCoordinates(content, version) !== content) {
      throw new Error(
        `release commit's ${file} is not synchronized with version ${version}; refusing recovery`
      );
    }
  }
}

function stripExistingChangelogSection(cwd, version, notes) {
  const options = changelogOptions(cwd);
  const changelogPath = path.join(cwd, options.changelogFile);
  const content = fs.readFileSync(changelogPath, "utf8");
  const notesTrimmed = (notes || "").trim();
  if (!notesTrimmed) {
    throw new Error(`semantic-release generated no notes for version ${version}`);
  }
  const titlePrefix = options.changelogTitle
    ? `${options.changelogTitle}\n\n`
    : "";
  if (options.changelogTitle && !content.startsWith(titlePrefix)) {
    throw new Error(
      `release commit's ${options.changelogFile} does not start with the configured changelogTitle; refusing recovery`
    );
  }
  const body = content.slice(titlePrefix.length);
  if (!body.startsWith(notesTrimmed)) {
    throw new Error(
      `release commit's ${options.changelogFile} does not start with the generated release notes for ${version}; refusing recovery instead of duplicating the changelog`
    );
  }
  const afterNotes = body.slice(notesTrimmed.length);
  if (!afterNotes.startsWith("\n")) {
    throw new Error(
      `release commit's ${options.changelogFile} has an unexpected format after the ${version} notes; refusing recovery`
    );
  }
  const previous = afterNotes.replace(/^\n+/, "").trim();
  const heading = notesTrimmed.split("\n")[0];
  if (previous.includes(notesTrimmed) || (heading && previous.includes(heading))) {
    throw new Error(
      `release commit's ${options.changelogFile} already contains duplicate notes for ${version}; refusing recovery`
    );
  }
  const stripped = `${titlePrefix}${previous ? `${previous}\n` : ""}`;
  changelogBackup = content;
  changelogBackupPath = changelogPath;
  fs.writeFileSync(changelogPath, stripped);
}

function verifyRelease(pluginConfig, context) {
  activeRecovery = detectRecovery(context);
  if (!activeRecovery) {
    return;
  }
  const calculated = context.nextRelease && context.nextRelease.version;
  if (activeRecovery.version !== calculated) {
    throw new Error(
      `release commit message names version ${activeRecovery.version}, but semantic-release ` +
        `calculated ${calculated}; refusing recovery`
    );
  }
}

function prepare(pluginConfig, context) {
  if (!activeRecovery) {
    return;
  }
  const version = context.nextRelease && context.nextRelease.version;
  if (activeRecovery.version !== version) {
    throw new Error(
      `release commit message names version ${activeRecovery.version}, but semantic-release ` +
        `calculated ${version}; refusing recovery`
    );
  }
  const cwd = context.cwd;
  assertVersionReferencesSynchronized(cwd, version);
  stripExistingChangelogSection(cwd, version, context.nextRelease.notes);
  if (context.logger && typeof context.logger.log === "function") {
    context.logger.log(
      `Recovery for ${activeRecovery.checkoutSha} (v${version}): reusing the existing release commit and changelog entry.`
    );
  }
}

function fail() {
  if (changelogBackupPath && changelogBackup !== null) {
    fs.writeFileSync(changelogBackupPath, changelogBackup);
  }
  changelogBackup = null;
  changelogBackupPath = null;
}

function success() {
  changelogBackup = null;
  changelogBackupPath = null;
}

module.exports = {
  verifyRelease,
  prepare,
  fail,
  success,
};
