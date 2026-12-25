// Resolves the safe release state for a publish run and verifies it again immediately
// before semantic-release runs.
//
// Two states are allowed:
//   1. normal   - origin/main is the verified CI commit (github.sha);
//   2. recovery - origin/main is exactly one commit whose only parent is the verified CI
//                  commit, whose message is "chore(release): X.Y.Z [skip ci]", whose
//                  gradle.properties VERSION_NAME matches X.Y.Z, and whose tag vX.Y.Z does
//                  not exist yet.
//
// Anything else is rejected. The same inspectReleaseState function is used by both the
// resolve and verify CLI modes (and by scripts/release/semantic-release-recovery-guard.cjs),
// so the state contract lives in one place.
const { spawnSync } = require("node:child_process");

const RELEASE_MESSAGE_PATTERN =
  /^chore\(release\): ((?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)) \[skip ci\]$/;

function runGit(cwd, args, { allowFailure = false } = {}) {
  const result = spawnSync("git", args, { cwd, encoding: "utf8" });
  if (result.error) {
    throw result.error;
  }
  if (result.status !== 0 && !allowFailure) {
    const detail = (result.stderr || result.stdout || "").trim();
    throw new Error(`git ${args.join(" ")} failed: ${detail}`);
  }
  return result;
}

function gitOutput(cwd, args) {
  return runGit(cwd, args).stdout.trim();
}

function fetchRemoteState(cwd) {
  runGit(cwd, [
    "fetch",
    "--prune",
    "--force",
    "origin",
    "+refs/heads/main:refs/remotes/origin/main",
  ]);
  runGit(cwd, ["fetch", "--force", "--tags", "origin"]);
}

function parseReleaseMessage(message) {
  const trimmed = String(message).trim();
  const match = RELEASE_MESSAGE_PATTERN.exec(trimmed);
  if (!match) {
    return null;
  }
  return { version: match[1], tag: `v${match[1]}`, message: trimmed };
}

function tagExists(cwd, tag) {
  const result = runGit(
    cwd,
    ["show-ref", "--verify", "--quiet", `refs/tags/${tag}`],
    { allowFailure: true }
  );
  return result.status === 0;
}

function versionNameAt(cwd, commit) {
  const result = runGit(cwd, ["show", `${commit}:gradle.properties`], {
    allowFailure: true,
  });
  if (result.status !== 0) {
    return null;
  }
  const match = /^VERSION_NAME=(.*)$/m.exec(result.stdout);
  return match ? match[1].trim() : null;
}

function inspectReleaseState({ cwd, targetSha, fetch = false, mainRef = "refs/remotes/origin/main" }) {
  if (!targetSha) {
    throw new Error("target SHA (github.sha) is required");
  }
  if (fetch) {
    fetchRemoteState(cwd);
  }
  const mainTip = gitOutput(cwd, ["rev-parse", "--verify", mainRef]);
  if (mainTip === targetSha) {
    return {
      mode: "normal",
      targetSha,
      mainTip,
      checkoutSha: mainTip,
      version: "",
      tag: "",
    };
  }

  // Recovery is only allowed for exactly one commit whose only parent is the verified SHA.
  const parentsLine = gitOutput(cwd, ["rev-list", "--parents", "-n", "1", mainTip]);
  const fields = parentsLine.split(/\s+/).filter(Boolean);
  if (fields.length !== 2 || fields[1] !== targetSha) {
    throw new Error(
      `origin/main ${mainTip} is neither the verified commit ${targetSha} nor a single ` +
        `release commit whose only parent is ${targetSha}`
    );
  }

  const rawMessage = runGit(cwd, ["log", "-1", "--format=%B", mainTip]).stdout;
  const parsed = parseReleaseMessage(rawMessage);
  if (!parsed) {
    throw new Error(
      `origin/main ${mainTip} is not a recognized release commit: expected message ` +
        `"chore(release): X.Y.Z [skip ci]", found ${JSON.stringify(rawMessage.trim())}`
    );
  }
  if (tagExists(cwd, parsed.tag)) {
    throw new Error(
      `release tag ${parsed.tag} already exists; refusing to treat a completed release ` +
        `or recovery commit ${mainTip} as unfinished recovery`
    );
  }
  const versionName = versionNameAt(cwd, mainTip);
  if (versionName !== parsed.version) {
    throw new Error(
      `release commit ${mainTip} names version ${parsed.version} but its ` +
        `gradle.properties VERSION_NAME is ${versionName === null ? "(missing)" : versionName}`
    );
  }

  return {
    mode: "recovery",
    targetSha,
    mainTip,
    checkoutSha: mainTip,
    version: parsed.version,
    tag: parsed.tag,
  };
}

function verifyReleaseState({
  cwd,
  targetSha,
  expectedMode,
  expectedMainTip,
  expectedCheckoutSha,
  expectedVersion,
  fetch = true,
}) {
  const state = inspectReleaseState({ cwd, targetSha, fetch });
  if (state.mode !== expectedMode) {
    throw new Error(
      `release state changed from ${expectedMode} to ${state.mode}; refusing to continue`
    );
  }
  if (state.mainTip !== expectedMainTip) {
    throw new Error(
      `origin/main moved from ${expectedMainTip} to ${state.mainTip}; refusing to continue the release`
    );
  }
  if (state.checkoutSha !== expectedCheckoutSha) {
    throw new Error(
      `resolved checkout commit ${state.checkoutSha} does not match expected ${expectedCheckoutSha}`
    );
  }
  if (state.version !== (expectedVersion || "")) {
    throw new Error(
      `release version changed from ${expectedVersion || "(none)"} to ` +
        `${state.version || "(none)"}; refusing to continue`
    );
  }
  const head = gitOutput(cwd, ["rev-parse", "HEAD"]);
  if (head !== expectedCheckoutSha) {
    throw new Error(
      `HEAD ${head} is not the resolved release commit ${expectedCheckoutSha}`
    );
  }
  return state;
}

function parseArgs(argv) {
  const args = {};
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index];
    if (!token.startsWith("--")) {
      throw new Error(`unexpected argument ${token}`);
    }
    const name = token.slice(2);
    const next = argv[index + 1];
    if (next === undefined) {
      throw new Error(`missing value for --${name}`);
    }
    args[name] = next;
    index += 1;
  }
  return args;
}

function printState(state) {
  process.stdout.write(
    [
      `mode=${state.mode}`,
      `main_tip=${state.mainTip}`,
      `checkout_sha=${state.checkoutSha}`,
      `version=${state.version}`,
      `tag=${state.tag}`,
    ].join("\n") + "\n"
  );
}

if (require.main === module) {
  try {
    const [mode, ...rest] = process.argv.slice(2);
    const args = parseArgs(rest);
    if (mode === "resolve") {
      const state = inspectReleaseState({
        cwd: process.cwd(),
        targetSha: args["target-sha"],
        fetch: true,
      });
      printState(state);
    } else if (mode === "verify") {
      const state = verifyReleaseState({
        cwd: process.cwd(),
        targetSha: args["target-sha"],
        expectedMode: args["expected-mode"],
        expectedMainTip: args["expected-main-tip"],
        expectedCheckoutSha: args["expected-checkout-sha"],
        expectedVersion: args["expected-version"],
        fetch: true,
      });
      printState(state);
    } else {
      throw new Error(
        "usage: semantic-release-release-state.cjs <resolve|verify> --target-sha <sha> ..."
      );
    }
  } catch (error) {
    process.stderr.write(`release-state: ${error.message}\n`);
    process.exit(1);
  }
}

module.exports = {
  RELEASE_MESSAGE_PATTERN,
  fetchRemoteState,
  gitOutput,
  inspectReleaseState,
  parseReleaseMessage,
  runGit,
  tagExists,
  verifyReleaseState,
  versionNameAt,
};
