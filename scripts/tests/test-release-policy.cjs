// Release policy tests for semantic-release and the local plugins.
//
// Runs offline: the semantic-release integration scenarios use a temporary git repository
// and a local bare remote (file://), with the GitHub and npm publishing plugins removed from
// the copied config. Everything else (commit analyzer, release-notes generator, changelog,
// version sync, git commit/push, notes limit, tag) is the real release toolchain.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

const ROOT = path.resolve(__dirname, "..", "..");
const read = (relative) => fs.readFileSync(path.join(ROOT, relative), "utf8");
const readJson = (relative) => JSON.parse(read(relative));
const readme = (relative) => {
    try {
        return JSON.parse(fs.readFileSync(path.join(ROOT, relative), "utf8"));
    } catch (error) {
        throw new Error(`invalid JSON in ${relative}: ${error.message}`);
    }
};

const versionSync = require(path.join(ROOT, "scripts/release/semantic-release-version-sync.cjs"));
const notesLimit = require(path.join(ROOT, "scripts/release/semantic-release-notes-limit.cjs"));

const PUBLISHED_JITPACK_COORDINATES = [
    "kmpworkmanager-core",
    "kmpworkmanager",
    "kmpworkmanager-jvm",
    "kmpworkmanager-jvm-durable",
    "kmpworkmanager-room-durable",
    "kmpworkmanager-http",
    "kmpworker-annotations",
    "kmpworker-ksp",
    "kmpworkmanager-testing",
    "kmpworker-testing",
];

// The version of the frozen baseline the release fixtures start from.
//
// The fixtures simulate a repository that sits on the baseline tag and releases the
// next version from it. The baseline is a fixed point of the release policy: the
// migration baseline tag `v4.0.0` and `scripts/release/verify-baseline-tag.sh` name
// it explicitly. The fixtures must not read the version of the working repository:
// a release of the repository itself would otherwise move the fixtures into the
// state where semantic-release computes the very version that is already written
// in the files - and the release commit would be empty.
const BASELINE_VERSION = "4.0.0";

/**
 * The changelog of the baseline: the hand-written part without the section that the
 * release tool itself generated.
 *
 * The release tool writes its own section as `# [x.y.z](compare-link) (date)`, while
 * the hand-written part of the changelog uses the Keep a Changelog heading
 * `## [x.y.z] - date`. Only the generated section is dropped, so that the fixture
 * starts from the baseline and not from the release history of the repository.
 */
function baselineChangelog(content) {
    const start = content.search(/^# \[\d+\.\d+\.\d+\]\(/m);
    if (start === -1) return content;
    const rest = content.slice(start);
    const end = rest.search(/^## \[/m);
    return end === -1 ? content.slice(0, start) : content.slice(0, start) + rest.slice(end);
}

/**
 * Puts the release fixtures on the baseline version.
 *
 * Every file the release commits is written back to the baseline version, so that the
 * simulated release has something to change - whatever version the repository itself
 * is at when the fixtures run.
 */
function seedBaselineReleaseState(work) {
    const propertiesPath = path.join(work, "gradle.properties");
    const properties = fs.readFileSync(propertiesPath, "utf8");
    fs.writeFileSync(
        propertiesPath,
        versionSync.syncGradleProperties(properties, BASELINE_VERSION)
    );
    for (const file of versionSync.VERSIONED_DOCS) {
        const filePath = path.join(work, file);
        if (!fs.existsSync(filePath)) continue;
        const content = fs.readFileSync(filePath, "utf8");
        fs.writeFileSync(filePath, versionSync.syncCoordinates(content, BASELINE_VERSION));
    }
    const changelogPath = path.join(work, "CHANGELOG.md");
    if (fs.existsSync(changelogPath)) {
        fs.writeFileSync(
            changelogPath,
            baselineChangelog(fs.readFileSync(changelogPath, "utf8"))
        );
    }
}

let passed = 0;
function pass(name) {
    console.log(`ok   - ${name}`);
    passed += 1;
}

async function test(name, fn) {
    try {
        await fn();
        pass(name);
    } catch (error) {
        console.error(`FAIL - ${name}`);
        console.error(error && error.stack ? error.stack : error);
        process.exitCode = 1;
    }
}

function loadReleaserc() {
    return readJson(".releaserc.json");
}

function pluginEntry(config, pluginName) {
    return (config.plugins || []).find((entry) =>
        Array.isArray(entry) ? entry[0] === pluginName : entry === pluginName
    );
}

function pluginConfig(config, pluginName) {
    const entry = pluginEntry(config, pluginName);
    assert.ok(entry, `missing plugin ${pluginName}`);
    return Array.isArray(entry) ? entry[1] || {} : {};
}

// The release fixture starts from the immutable v4.0.0 baseline tag. The checked-in
// version and JitPack coordinates have moved on with real releases, so the fixture resets
// them to the baseline before the test commits new features.
function normalizeReleaseFixtureBaseline(work) {
    const propertiesPath = path.join(work, "gradle.properties");
    fs.writeFileSync(
        propertiesPath,
        versionSync.syncGradleProperties(fs.readFileSync(propertiesPath, "utf8"), "4.0.0")
    );
    for (const file of versionSync.VERSIONED_DOCS) {
        const target = path.join(work, file);
        if (!fs.existsSync(target)) continue;
        const content = fs.readFileSync(target, "utf8");
        const baseline = versionSync.syncCoordinates(content, "4.0.0");
        if (baseline !== content) {
            fs.writeFileSync(target, baseline);
        }
    }
}

function runProcess(command, args, options = {}) {
    const result = spawnSync(command, args, {
        encoding: "utf8",
        ...options,
    });
    if (result.error) {
        throw result.error;
    }
    return result;
}

function workflowJob(workflow, jobId) {
    const marker = `\n  ${jobId}:\n`;
    const start = workflow.indexOf(marker);
    assert.ok(start >= 0, `missing workflow job ${jobId}`);
    const rest = workflow.slice(start + marker.length);
    const next = rest.search(/\n  [A-Za-z0-9_-]+:\n/);
    return next === -1 ? rest : rest.slice(0, next);
}

function commitlintEnvironment() {
    const env = { ...process.env, NODE_ENV: "development", NO_COLOR: "1" };
    for (const variable of ["CI", "GITHUB_ACTIONS", "GITHUB_TOKEN", "GH_TOKEN"]) {
        delete env[variable];
    }
    return env;
}

function createCommitlintRepo() {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "kmpwm-commitlint-"));
    fs.symlinkSync(path.join(ROOT, "node_modules"), path.join(dir, "node_modules"), "dir");
    fs.copyFileSync(path.join(ROOT, "package.json"), path.join(dir, "package.json"));
    const env = commitlintEnvironment();
    const git = (args, allowFailure = false) => {
        const result = runProcess("git", args, { cwd: dir, env });
        if (result.status !== 0 && !allowFailure) {
            throw new Error(`git ${args.join(" ")} failed:\n${result.stdout}\n${result.stderr}`);
        }
        return result.stdout.trim();
    };
    git(["init", "-q", "-b", "main"]);
    git(["config", "user.email", "commitlint-test@example.invalid"]);
    git(["config", "user.name", "commitlint test"]);
    fs.writeFileSync(path.join(dir, "baseline.txt"), "baseline\n");
    git(["add", "baseline.txt"]);
    git(["commit", "-q", "-m", "chore: baseline"]);
    git(["update-ref", "refs/remotes/origin/main", git(["rev-parse", "HEAD"])]);

    let fileIndex = 0;
    const commit = (message) => {
        fileIndex += 1;
        fs.writeFileSync(path.join(dir, `change-${fileIndex}.txt`), `${fileIndex}\n`);
        git(["add", `change-${fileIndex}.txt`]);
        git(["commit", "-q", "-m", message]);
    };
    const lintRange = () =>
        runProcess("npm", ["run", "lint:commits"], { cwd: dir, env, timeout: 120000 });
    const lintTitle = (title) =>
        runProcess(path.join(ROOT, "node_modules/.bin/commitlint"), [], {
            cwd: dir,
            env,
            input: `${title}\n`,
            timeout: 120000,
        });
    const cleanup = () => fs.rmSync(dir, { recursive: true, force: true });
    return { dir, env, git, commit, lintRange, lintTitle, cleanup };
}

function createReleaseFixture() {
    const temp = fs.mkdtempSync(path.join(os.tmpdir(), "kmpwm-recovery-"));
    const work = path.join(temp, "work");
    const origin = path.join(temp, "origin.git");
    fs.mkdirSync(work, { recursive: true });
    const env = { ...process.env, NODE_ENV: "development" };
    for (const variable of ["CI", "GITHUB_ACTIONS", "GITHUB_TOKEN", "GH_TOKEN", "GITHUB_REF", "GITHUB_EVENT_NAME"]) {
        delete env[variable];
    }
    const git = (args, allowFailure = false) => {
        const result = runProcess("git", args, { cwd: work, env });
        if (result.status !== 0 && !allowFailure) {
            throw new Error(`git ${args.join(" ")} failed:\n${result.stdout}\n${result.stderr}`);
        }
        return result.stdout.trim();
    };
    const gitOrigin = (args) => {
        const result = runProcess("git", args, { cwd: origin, env });
        assert.equal(result.status, 0, result.stderr);
        return result.stdout.trim();
    };
    const config = loadReleaserc();
    config.plugins = config.plugins.filter((entry) => {
        const name = Array.isArray(entry) ? entry[0] : entry;
        return name !== "@semantic-release/github";
    });
    fs.writeFileSync(path.join(work, ".releaserc.json"), JSON.stringify(config, null, 2));
    const gitPlugin = pluginConfig(config, "@semantic-release/git");
    for (const file of gitPlugin.assets) {
        const target = path.join(work, file);
        fs.mkdirSync(path.dirname(target), { recursive: true });
        fs.copyFileSync(path.join(ROOT, file), target);
    }
    normalizeReleaseFixtureBaseline(work);
    fs.mkdirSync(path.join(work, "scripts"), { recursive: true });
    fs.cpSync(path.join(ROOT, "scripts/release"), path.join(work, "scripts/release"), { recursive: true });
    // The fixture starts at the frozen baseline, not at the version of this repository.
    seedBaselineReleaseState(work);
    git(["init", "-q", "-b", "main"]);
    git(["config", "user.email", "release-test@example.invalid"]);
    git(["config", "user.name", "release test"]);
    git(["add", "-A"]);
    git(["commit", "-q", "-m", "chore: baseline"]);
    git(["tag", "v4.0.0"]);
    const bareInit = runProcess("git", ["init", "-q", "--bare", "--initial-branch=main", origin], { env });
    assert.equal(bareInit.status, 0, bareInit.stderr);
    git(["remote", "add", "origin", `file://${origin}`]);
    git(["push", "-q", "origin", "main", "--tags"]);

    let fileIndex = 0;
    const commit = (message, files = {}) => {
        const entries = Object.entries(files);
        if (entries.length === 0) {
            fileIndex += 1;
            fs.writeFileSync(path.join(work, `change-${fileIndex}.txt`), `${fileIndex}\n`);
        } else {
            for (const [relative, content] of entries) {
                fs.writeFileSync(path.join(work, relative), content);
            }
        }
        git(["add", "-A"]);
        git(["commit", "-q", "-m", message]);
    };
    const release = (extraEnv = {}) =>
        runProcess(
            path.join(ROOT, "node_modules/.bin/semantic-release"),
            ["--no-ci", "-r", `file://${origin}`],
            { cwd: work, env: { ...env, ...extraEnv }, timeout: 120000 }
        );
    const runState = (mode, args = []) =>
        runProcess(
            process.execPath,
            [path.join(ROOT, "scripts/release/semantic-release-release-state.cjs"), mode, ...args],
            { cwd: work, env, timeout: 120000 }
        );
    const cleanup = () => fs.rmSync(temp, { recursive: true, force: true });
    return { work, origin, env, git, gitOrigin, commit, release, runState, cleanup };
}

function parseKeyValueOutput(stdout) {
    return Object.fromEntries(
        stdout
            .trim()
            .split(/\n+/)
            .filter(Boolean)
            .map((line) => {
                const index = line.indexOf("=");
                return [line.slice(0, index), line.slice(index + 1)];
            })
    );
}

async function main() {
    await test("pinned release toolchain and lockfile are consistent", () => {
        const pkg = readJson("package.json");
        const lock = readJson("package-lock.json");
        assert.equal(pkg.private, true);
        assert.equal(pkg.repository.url, "https://github.com/gazon1/kmpworkmanager.git");
        assert.equal(pkg.engines.node, ">=26.13.0");
        assert.deepEqual(pkg.scripts, {
            release: "semantic-release",
            "release:dry-run": "semantic-release --dry-run --no-ci",
            "lint:commits": "commitlint --from origin/main --to HEAD",
        });
        assert.deepEqual(pkg.commitlint.extends, ["@commitlint/config-conventional"]);
        assert.deepEqual(pkg.devDependencies, {
            "@commitlint/cli": "21.3.0",
            "@commitlint/config-conventional": "21.3.0",
            "@semantic-release/changelog": "8.0.0",
            "@semantic-release/commit-analyzer": "14.0.0",
            "@semantic-release/git": "12.0.0",
            "@semantic-release/github": "13.0.0",
            "@semantic-release/release-notes-generator": "15.0.1",
            "semantic-release": "26.0.2",
        });
        assert.equal(lock.lockfileVersion, 3);
        assert.deepEqual(lock.packages[""].devDependencies, pkg.devDependencies);
        assert.equal(lock.packages[""].engines.node, pkg.engines.node);
        for (const [name, version] of Object.entries(pkg.devDependencies)) {
            const entry = lock.packages[`node_modules/${name}`];
            assert.ok(entry, `lockfile is missing ${name}`);
            assert.equal(entry.version, version, `lockfile pins ${name} to ${entry.version}`);
        }
        assert.match(read("mise.toml"), /^\s*node\s*=\s*"26\.15\.0"\s*$/m);
        assert.match(read("CONTRIBUTING.md"), /Conventional Commits/);
    });

    await test("the competing manual release mechanisms are gone", () => {
        for (const removed of [
            ".github/workflows/release.yml",
            ".github/workflows/publish.yml",
            "cliff.toml",
            "scripts/release-version.sh",
            "scripts/test-release-version.sh",
        ]) {
            assert.equal(fs.existsSync(path.join(ROOT, removed)), false, `${removed} must not exist`);
        }
        const build = read(".github/workflows/build.yml");
        assert.doesNotMatch(build, /test-release-version\.sh/);
        assert.doesNotMatch(build, /release-version\.sh/);
        assert.match(build, /release-policy:/);
        assert.match(build, /scripts\/test-release-policy\.sh/);
        assert.match(build, /release:\n\s+name: Semantic release\n\s+needs: \[ pr-gate \]\n\s+if: github\.event_name == 'push' && github\.ref == 'refs\/heads\/main'/);
        assert.match(build, /RELEASE_JOB_NAME: Semantic release/);
    });

    await test(".releaserc.json encodes the copied policy and our additions", () => {
        const config = loadReleaserc();
        assert.deepEqual(config.branches, ["main"]);
        assert.equal(config.tagFormat, "v${version}");
        const analyzer = pluginConfig(config, "@semantic-release/commit-analyzer");
        assert.equal(analyzer.preset, "angular");
        assert.deepEqual(analyzer.releaseRules, [
            { type: "feat", release: "minor" },
            { type: "fix", release: "patch" },
            { type: "perf", release: "patch" },
            { breaking: true, release: "major" },
            { revert: true, release: false },
        ]);
        assert.ok(pluginEntry(config, "@semantic-release/release-notes-generator"));
        const parserOpts = {
            headerPattern: "^(\\w*)(?:\\(([\\w$@.\\-*/ ]*)\\))?: (.*)$",
            headerCorrespondence: ["type", "scope", "subject"],
            breakingHeaderPattern: "^(\\w*)(?:\\(([\\w$@.\\-*/ ]*)\\))?!: (.*)$",
        };
        assert.deepEqual(analyzer.parserOpts, parserOpts);
        assert.deepEqual(pluginConfig(config, "@semantic-release/release-notes-generator").parserOpts, parserOpts);

        const changelog = pluginConfig(config, "@semantic-release/changelog");
        assert.equal(changelog.changelogFile, "CHANGELOG.md");
        // The title of the changelog is its preamble: everything before the first release
        // heading. The heading itself is written by the release tool as `# [x.y.z](link)`
        // and by hand as `## [x.y.z] - date`, so both are recognised - and the check does
        // not depend on the release history of the repository.
        const changelogText = read("CHANGELOG.md");
        const firstRelease = changelogText.search(/^#{1,2} \[/m);
        assert.ok(firstRelease > 0, "the changelog must have a release heading");
        assert.equal(changelog.changelogTitle, changelogText.slice(0, firstRelease).trim());

        assert.ok(pluginEntry(config, "./scripts/release/semantic-release-version-sync.cjs"));
        const git = pluginConfig(config, "@semantic-release/git");
        for (const required of [
            "gradle.properties",
            "README.md",
            "CHANGELOG.md",
            ...versionSync.VERSIONED_DOCS.filter((file) => file !== "README.md"),
        ]) {
            assert.ok(git.assets.includes(required), `git assets must include ${required}`);
        }
        assert.match(git.message, /chore\(release\):/);
        assert.match(git.message, /\[skip ci\]/);

        assert.ok(pluginEntry(config, "./scripts/release/semantic-release-notes-limit.cjs"));
        const github = pluginConfig(config, "@semantic-release/github");
        assert.equal(github.draftRelease, false);
        assert.equal(github.successComment, false);
        assert.equal(github.failComment, false);
        assert.deepEqual(github.assets, []);
        const pluginIndex = (name) => config.plugins.findIndex((entry) =>
            Array.isArray(entry) ? entry[0] === name : entry === name
        );
        // The changelog is written from the full notes; the git commit updates gitHead and
        // regenerates notes; the limit plugin runs last so the GitHub release body is bounded.
        assert.ok(pluginIndex("@semantic-release/changelog") < pluginIndex("@semantic-release/git"));
        assert.ok(
            pluginIndex("./scripts/release/semantic-release-recovery-guard.cjs") <
                pluginIndex("@semantic-release/changelog"),
            "recovery guard must run before the changelog prepare hook"
        );
        assert.ok(pluginIndex("@semantic-release/git") < pluginIndex("./scripts/release/semantic-release-notes-limit.cjs"));
        assert.ok(pluginIndex("./scripts/release/semantic-release-notes-limit.cjs") < pluginIndex("@semantic-release/github"));
    });

    await test("semantic-release workflow separates dry run from publication", () => {
        const workflow = read(".github/workflows/semantic-release.yml");
        assert.match(workflow, /workflow_call:/);
        assert.match(workflow, /publish:/);
        assert.match(workflow, /workflow_dispatch:/);
        assert.match(workflow, /Only a push to main may publish/);
        assert.match(workflow, /npx semantic-release --dry-run --no-ci/);
        assert.match(workflow, /npx semantic-release/);
        assert.match(workflow, /contents: read/);
        assert.match(workflow, /contents: write/);
        assert.match(workflow, /fetch-depth: 0/);
        assert.match(workflow, /cancel-in-progress: false/);
        assert.match(workflow, /Require the migration baseline tag/);
        assert.equal((workflow.match(/bash scripts\/release\/verify-baseline-tag\.sh 6b26176b9d59cdea4d89e0ca1beb54563b7ad314/g) || []).length, 2,
            "both dry-run and publication must verify the exact immutable migration baseline");
        assert.doesNotMatch(workflow, /The commit must be the tip of main/);
        assert.doesNotMatch(workflow, /main must still be at this commit/);
        assert.match(workflow, /Resolve release state/);
        assert.match(workflow, /semantic-release-release-state\.cjs resolve/);
        assert.match(workflow, /Check out the verified or recovery commit/);
        assert.match(workflow, /git checkout --detach/);
        assert.match(workflow, /Verify release state immediately before release/);
        assert.match(workflow, /semantic-release-release-state\.cjs verify/);
        assert.match(workflow, /RELEASE_MODE:/);
        assert.match(workflow, /RELEASE_TARGET_SHA:/);
        assert.match(workflow, /RELEASE_MAIN_TIP:/);
        assert.match(workflow, /RELEASE_CHECKOUT_SHA:/);
        assert.match(workflow, /RELEASE_VERSION:/);
        const resolveIndex = workflow.indexOf("semantic-release-release-state.cjs resolve");
        const checkoutIndex = workflow.indexOf("git checkout --detach");
        const verifyIndex = workflow.indexOf("semantic-release-release-state.cjs verify");
        const createIndex = workflow.indexOf("name: Create the release");
        assert.ok(resolveIndex >= 0, "workflow must resolve the release state before publishing");
        assert.ok(resolveIndex < checkoutIndex, "workflow must check out the resolved commit after resolving state");
        assert.ok(checkoutIndex < verifyIndex, "workflow must verify state after checking out the release commit");
        assert.ok(verifyIndex < createIndex, "workflow must verify state immediately before semantic-release");
        const dispatchSection = workflow.slice(
            workflow.indexOf("  workflow_dispatch:"),
            workflow.indexOf("# Serialised")
        );
        assert.doesNotMatch(dispatchSection, /inputs:/, "manual dispatch must remain a dry run without publish inputs");
        assert.match(workflow, /Verify the tagged release from a clean JitPack consumer/);
        assert.match(workflow, /JITPACK_VERSION="\$TAG" scripts\/test-jitpack-consumer\.sh/);
        assert.match(workflow, /git describe --tags --exact-match HEAD/);
        assert.match(workflow, /socketTimeout=300000/);
        assert.doesNotMatch(workflow, /RELEASE_APP|create-github-app-token|Maven Central|SIGNING_/);
        assert.match(read("docs/releasing.md"), /https:\/\/jitpack\.io\/com\/github\/gazon1\/kmpworkmanager\/<tag>\/build\.log/);
        assert.match(read("docs/releasing.md"), /com\.github\.gazon1\.kmpworkmanager:kmpworkmanager-jvm/);
    });

    await test("baseline verifier rejects missing or misplaced tags and accepts lightweight/annotated tags", () => {
        const verifier = read("scripts/release/verify-baseline-tag.sh");
        assert.ok(verifier.includes("refs/tags/v4.0.0^{commit}"));
        assert.match(verifier, /expected_sha/);
        const invalidSha = runProcess("bash", [path.join(ROOT, "scripts/release/verify-baseline-tag.sh"), "not-a-sha"], {
            cwd: ROOT,
            env: process.env,
        });
        assert.equal(invalidSha.status, 2);
        assert.match(invalidSha.stderr, /full 40-character SHA/);

        const verify = (repo, expected) => runProcess(
            "bash",
            [path.join(ROOT, "scripts/release/verify-baseline-tag.sh"), expected],
            { cwd: repo.work, env: repo.env }
        );

        const valid = createReleaseFixture();
        try {
            const expected = valid.git(["rev-parse", "HEAD"]);
            const result = verify(valid, expected);
            assert.equal(result.status, 0, result.stderr);
            assert.match(result.stdout, /Verified v4\.0\.0 baseline/);

            valid.git(["tag", "-d", "v4.0.0"]);
            valid.git(["tag", "-a", "v4.0.0", "-m", "annotated migration baseline", expected]);
            const annotated = verify(valid, expected);
            assert.equal(annotated.status, 0, annotated.stderr);
        } finally {
            valid.cleanup();
        }

        const missing = createReleaseFixture();
        try {
            const expected = missing.git(["rev-parse", "HEAD"]);
            missing.git(["tag", "-d", "v4.0.0"]);
            const result = verify(missing, expected);
            assert.notEqual(result.status, 0);
            assert.match(result.stderr, /v4\.0\.0.*missing/i);
        } finally {
            missing.cleanup();
        }

        const misplaced = createReleaseFixture();
        try {
            const expected = misplaced.git(["rev-parse", "HEAD"]);
            misplaced.commit("chore: unrelated commit");
            const wrong = misplaced.git(["rev-parse", "HEAD"]);
            misplaced.git(["tag", "-f", "v4.0.0", wrong]);
            const result = verify(misplaced, expected);
            assert.notEqual(result.status, 0);
            assert.match(result.stderr, /expected the migration baseline/i);
            assert.match(result.stderr, new RegExp(wrong));
        } finally {
            misplaced.cleanup();
        }
    });

    await test("version-sync rewrites VERSION_NAME and current JitPack coordinates only", () => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), "kmpwm-version-sync-"));
        try {
            const write = (relative, content) => {
                const target = path.join(dir, relative);
                fs.mkdirSync(path.dirname(target), { recursive: true });
                fs.writeFileSync(target, content);
            };
            write("gradle.properties", "VERSION_NAME=4.0.0\nother=value\n");
            write(
                "README.md",
                [
                    '    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.0.0")',
                    '    api("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v4.0.0")',
                    '    ksp("com.github.gazon1.kmpworkmanager:kmpworker-ksp:v4.0.0")',
                    "    // historical Ktor 2 pin: dev.brewkits:kmpworkmanager:2.5.1",
                    "import dev.brewkits.kmpworkmanager.utils.Logger",
                ].join("\n") + "\n"
            );
            write("kmpworker/README.md", 'kmpworkmanager = "v4.0.0"\n');
            write(
                "docs/jvm-backend.md",
                'implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.0.0")\n'
            );
            const changed = versionSync.prepare(
                {},
                { cwd: dir, nextRelease: { version: "9.8.7" }, logger: null }
            );
            assert.deepEqual(changed.sort(), ["README.md", "docs/jvm-backend.md", "gradle.properties", "kmpworker/README.md"].sort());
            assert.equal(fs.readFileSync(path.join(dir, "gradle.properties"), "utf8"), "VERSION_NAME=9.8.7\nother=value\n");
            const updatedReadme = fs.readFileSync(path.join(dir, "README.md"), "utf8");
            assert.match(updatedReadme, /kmpworkmanager-jvm:v9\.8\.7/);
            assert.match(updatedReadme, /kmpworkmanager-core:v9\.8\.7/);
            assert.match(updatedReadme, /kmpworker-ksp:v9\.8\.7/);
            assert.match(updatedReadme, /dev\.brewkits:kmpworkmanager:2\.5\.1/);
            assert.match(updatedReadme, /import dev\.brewkits\.kmpworkmanager\.utils\.Logger/);
            assert.match(fs.readFileSync(path.join(dir, "kmpworker/README.md"), "utf8"), /kmpworkmanager = "v9\.8\.7"/);
            assert.match(fs.readFileSync(path.join(dir, "docs/jvm-backend.md"), "utf8"), /:v9\.8\.7/);
            assert.deepEqual(
                versionSync.prepare({}, { cwd: dir, nextRelease: { version: "9.8.7" }, logger: null }),
                []
            );
        } finally {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });

    await test("every current documentation coordinate is covered by version-sync", () => {
        for (const file of versionSync.VERSIONED_DOCS) {
            const content = read(file);
            const synced = versionSync.syncCoordinates(content, "9.9.9");
            assert.doesNotMatch(
                synced,
                /com\.github\.gazon1\.kmpworkmanager:[A-Za-z0-9._-]+:v?4\.0\.0\b/,
                `${file} still has a 4.0.0 JitPack coordinate after version-sync`
            );
        }
        assert.match(read("README.md"), /Ktor 2-compatible release \(`2\.5\.1`\)/);
    });

    await test("notes-limit applies in the standard plugin hook signature", () => {
        assert.equal(notesLimit.BODY_LIMIT, 125000);
        assert.equal(notesLimit.SAFE_LIMIT, 120000);
        const shortContext = { nextRelease: { gitTag: "v1.0.0", notes: "short notes" } };
        notesLimit.prepare({}, shortContext);
        assert.equal(shortContext.nextRelease.notes, "short notes");

        const longNotes = `${"line of notes\n".repeat(20000)}tail`;
        const longContext = {
            nextRelease: { gitTag: "v1.0.0", notes: longNotes },
            logger: { warnings: [], warn(message) { this.warnings.push(message); } },
        };
        notesLimit.prepare({}, longContext);
        assert.ok(longContext.nextRelease.notes.length <= notesLimit.SAFE_LIMIT + 300);
        assert.match(longContext.nextRelease.notes, /longer than the body GitHub accepts/);
        assert.equal(longContext.logger.warnings.length, 1);
        assert.notEqual(longContext.nextRelease.notes, longNotes);
        assert.ok(!longContext.nextRelease.notes.endsWith("line of no"));
    });

    await test("semantic-release publishes, tags, syncs and is rerunnable end to end", () => {
        const temp = fs.mkdtempSync(path.join(os.tmpdir(), "kmpwm-release-"));
        const work = path.join(temp, "work");
        const origin = path.join(temp, "origin.git");
        fs.mkdirSync(work, { recursive: true });
        const env = { ...process.env, NODE_ENV: "development" };
        for (const variable of ["CI", "GITHUB_ACTIONS", "GITHUB_TOKEN", "GH_TOKEN", "GITHUB_REF", "GITHUB_EVENT_NAME"]) {
            delete env[variable];
        }
        const git = (args, allowFailure = false) => {
            const result = runProcess("git", args, { cwd: work, env });
            if (result.status !== 0 && !allowFailure) {
                throw new Error(`git ${args.join(" ")} failed:\n${result.stdout}\n${result.stderr}`);
            }
            return result.stdout.trim();
        };
        const gitOrigin = (args) => {
            const result = runProcess("git", args, { cwd: origin, env });
            assert.equal(result.status, 0, result.stderr);
            return result.stdout.trim();
        };
        const commit = (file, content, message) => {
            fs.writeFileSync(path.join(work, file), content);
            git(["add", file]);
            git(["commit", "-q", "-m", message]);
        };
        const tags = () => (git(["tag", "--sort=-v:refname"]).split("\n").filter(Boolean));
        let step = 0;
        const release = () => {
            step += 1;
            const result = runProcess(
                path.join(ROOT, "node_modules/.bin/semantic-release"),
                ["--no-ci", "-r", `file://${origin}`],
                { cwd: work, env, timeout: 120000 }
            );
            if (result.status !== 0) {
                throw new Error(`semantic-release run ${step} failed:\n${result.stdout}\n${result.stderr}`);
            }
            return result;
        };
        try {
            const config = loadReleaserc();
            config.plugins = config.plugins.filter((entry) => {
                const name = Array.isArray(entry) ? entry[0] : entry;
                return name !== "@semantic-release/github";
            });
            fs.writeFileSync(path.join(work, ".releaserc.json"), JSON.stringify(config, null, 2));

            const gitPlugin = pluginConfig(config, "@semantic-release/git");
            for (const file of gitPlugin.assets) {
                const target = path.join(work, file);
                fs.mkdirSync(path.dirname(target), { recursive: true });
                fs.copyFileSync(path.join(ROOT, file), target);
            }
            normalizeReleaseFixtureBaseline(work);
            fs.mkdirSync(path.join(work, "scripts"), { recursive: true });
            fs.cpSync(path.join(ROOT, "scripts/release"), path.join(work, "scripts/release"), { recursive: true });
            // The simulation starts at the frozen baseline, not at the version of this
            // repository: a release of the repository itself must not make the simulated
            // release compute the version that is already written in the files.
            seedBaselineReleaseState(work);

            git(["init", "-q", "-b", "main"]);
            git(["config", "user.email", "release-test@example.invalid"]);
            git(["config", "user.name", "release test"]);
            git(["add", "-A"]);
            git(["commit", "-q", "-m", "chore: baseline"]);
            git(["tag", "v4.0.0"]);
            const bareInit = runProcess("git", ["init", "-q", "--bare", "--initial-branch=main", origin], { env });
            assert.equal(bareInit.status, 0, bareInit.stderr);
            git(["remote", "add", "origin", `file://${origin}`]);
            git(["push", "-q", "origin", "main", "--tags"]);

            commit("feature.txt", "first\n", "feat: add first feature");
            const featureCommit = git(["rev-parse", "HEAD"]);
            commit("bug.txt", "fix\n", "fix: resolve the bug");
            release();
            let head = git(["rev-parse", "HEAD"]);
            assert.deepEqual(tags(), ["v4.1.0", "v4.0.0"]);
            assert.equal(git(["rev-parse", "v4.1.0"]), head);
            assert.equal(git(["show", "-s", "--format=%s", "HEAD"]), "chore(release): 4.1.0 [skip ci]");
            assert.equal(readFile(work, "gradle.properties").split("\n")[0], "VERSION_NAME=4.1.0");
            assert.match(readFile(work, "README.md"), /com\.github\.gazon1\.kmpworkmanager:kmpworkmanager-jvm:v4\.1\.0/);
            const changelog = readFile(work, "CHANGELOG.md");
            assert.ok(changelog.startsWith("# Changelog\n\nAll notable changes to KMP WorkManager"));
            assert.match(changelog, /\[4\.1\.0\]/);
            assert.ok(changelog.indexOf("[4.1.0]") < changelog.indexOf("[4.0.0]"));
            assert.match(changelog, /## \[4\.0\.0\] - 2026-12-23/);
            assert.match(changelog, /add first feature/);
            assert.match(changelog, /resolve the bug/);
            const committedFiles = git(["show", "--name-only", "--format=", "HEAD"]).split("\n");
            for (const file of ["gradle.properties", "README.md", "CHANGELOG.md"]) {
                assert.ok(committedFiles.includes(file), `release commit must include ${file}`);
            }
            assert.equal(git(["status", "--porcelain"]), "");
            assert.equal(gitOrigin(["rev-parse", "refs/heads/main"]), head);
            assert.equal(gitOrigin(["rev-parse", "refs/tags/v4.1.0^{commit}"]), head);

            // Rerun the same commit: no new version, tag, commit or push.
            release();
            assert.equal(git(["rev-parse", "HEAD"]), head);
            assert.deepEqual(tags(), ["v4.1.0", "v4.0.0"]);

            // fix -> patch, feat -> minor, perf -> patch, breaking ! -> major,
            // breaking footer -> major, revert -> no release, docs -> no release.
            commit("bug2.txt", "fix\n", "fix: second bug");
            release();
            assert.equal(tags()[0], "v4.1.1");

            commit("feature2.txt", "feat\n", "feat: second feature");
            release();
            assert.equal(tags()[0], "v4.2.0");

            commit("perf.txt", "perf\n", "perf: make the scheduler faster");
            release();
            assert.equal(tags()[0], "v4.2.1");

            commit("breaking.txt", "breaking\n", "feat!: drop the old contract");
            release();
            assert.equal(tags()[0], "v5.0.0");

            commit(
                "breaking-footer.txt",
                "breaking footer\n",
                "feat: add the new contract\n\nBREAKING CHANGE: the old contract is gone"
            );
            release();
            assert.equal(tags()[0], "v6.0.0");

            const tagList = tags();
            commit("revert.txt", "revert\n", `Revert "feat: add first feature"\n\nThis reverts commit ${featureCommit}.`);
            const revertHead = git(["rev-parse", "HEAD"]);
            release();
            assert.equal(git(["rev-parse", "HEAD"]), revertHead, "a revert commit must not create a release");
            assert.deepEqual(tags(), tagList);

            commit("docs.txt", "docs\n", "docs: update the guide");
            const docsHead = git(["rev-parse", "HEAD"]);
            release();
            assert.equal(git(["rev-parse", "HEAD"]), docsHead, "a docs commit must not create a release");
            assert.deepEqual(tags(), tagList);
            assert.equal(git(["status", "--porcelain"]), "");
        } finally {
            fs.rmSync(temp, { recursive: true, force: true });
        }
    });

    await test("JitPack consumer covers all ten published coordinates and real test/KSP paths", () => {
        const docs = read("docs/releasing.md");
        const documented = new Set(
            [...docs.matchAll(/com\.github\.gazon1\.kmpworkmanager:([A-Za-z0-9._-]+):<tag>/g)].map((match) => match[1])
        );
        assert.deepEqual([...documented].sort(), [...PUBLISHED_JITPACK_COORDINATES].sort());

        const settings = read("samples/jitpack-consumer/settings.gradle.kts");
        const jvmBuild = read("samples/jitpack-consumer/consumer-jvm/build.gradle.kts");
        const androidBuild = read("samples/jitpack-consumer/consumer-android/build.gradle.kts");
        const kspJvmBuild = read("samples/ksp-consumer/consumer-jvm/build.gradle.kts");
        const kspAndroidBuild = read("samples/ksp-consumer/consumer-android/build.gradle.kts");
        const kspSettings = read("samples/ksp-consumer/settings.gradle.kts");
        const script = read("scripts/test-jitpack-consumer.sh");

        assert.match(settings, /https:\/\/jitpack\.io/);
        assert.match(settings, /includeGroup\("com\.github\.gazon1\.kmpworkmanager"\)/);
        for (const file of [settings, jvmBuild, androidBuild]) {
            assert.doesNotMatch(file, /mavenLocal\(\)|maven-central-staging|maven-central|project\("/);
        }

        const jitpackArtifacts = new Set();
        for (const build of [jvmBuild, androidBuild]) {
            for (const match of build.matchAll(
                /com\.github\.gazon1\.kmpworkmanager:([A-Za-z0-9._-]+):(?:\$\{jitpackVersion\}|\$jitpackVersion)/g
            )) {
                jitpackArtifacts.add(match[1]);
            }
            assert.doesNotMatch(
                build,
                /com\.github\.gazon1\.kmpworkmanager:[A-Za-z0-9._-]+:\d/,
                "JitPack coordinates must use the single jitpackVersion property"
            );
        }
        const kspArtifacts = new Set();
        for (const build of [kspJvmBuild, kspAndroidBuild]) {
            assert.match(build, /\$\{backendGroup\}/, "KSP consumer must parameterize its group");
            for (const match of build.matchAll(/\$\{backendGroup\}:([A-Za-z0-9._-]+):/g)) {
                kspArtifacts.add(match[1]);
            }
        }
        assert.match(kspSettings, /providers\.gradleProperty\("backendGroup"\)/);
        assert.deepEqual(
            [...new Set([...jitpackArtifacts, ...kspArtifacts])].sort(),
            [...PUBLISHED_JITPACK_COORDINATES].sort()
        );

        // The JVM consumer has real main/test sources, resolves main and test classpaths,
        // and asserts the selected KMP JVM variants and transitive dependencies.
        for (const task of [
            ":consumer-jvm:compileKotlin",
            ":consumer-jvm:compileTestKotlin",
            ":consumer-jvm:test",
            ":consumer-jvm:verifyJitpackClasspaths",
            ":consumer-android:compileDebugKotlin",
            ":consumer-android:compileDebugUnitTestKotlin",
            ":consumer-android:testDebugUnitTest",
            ":consumer-android:verifyJitpackClasspaths",
        ]) {
            assert.ok(script.includes(task), `test-jitpack-consumer.sh must run ${task}`);
        }
        assert.match(script, /samples\/ksp-consumer/);
        assert.match(script, /:consumer-jvm:test/);
        assert.match(script, /:consumer-android:testDebugUnitTest/);
        assert.match(script, /-PbackendGroup=com\.github\.gazon1\.kmpworkmanager/);
        assert.match(script, /-PbackendRepository=https:\/\/jitpack\.io/);
        assert.match(script, /-PbackendVersion="\$version"/);
        assert.match(script, /-PjitpackVersion="\$version"/);

        assert.match(jvmBuild, /testCompileClasspath/);
        assert.match(jvmBuild, /testRuntimeClasspath/);
        assert.match(androidBuild, /debugUnitTestCompileClasspath/);
        assert.match(androidBuild, /debugUnitTestRuntimeClasspath/);
        assert.match(androidBuild, /componentFilter/);
        assert.match(script, /compileDebugUnitTestKotlin/);

        for (const expected of [
            "kmpworkmanager-core-jvm",
            "kmpworkmanager-jvm-jvm",
            "kmpworkmanager-jvm-durable",
            "kmpworkmanager-room-durable-jvm",
            "kmpworkmanager-http-jvm",
            "kmpworker-annotations-jvm",
            "kmpworkmanager-testing",
            "kmpworker-testing-jvm",
        ]) {
            assert.ok(jvmBuild.includes(expected), `JVM consumer must verify ${expected}`);
        }
        for (const expected of [
            "kmpworkmanager-android",
            "kmpworkmanager-http-android",
            "kmpworkmanager-core-jvm",
            "kmpworker-annotations-android",
            "kmpworker-testing-android",
            "kmpworkmanager-testing",
        ]) {
            assert.ok(androidBuild.includes(expected), `Android consumer must verify ${expected}`);
        }

        const jvmTestProbe = read("samples/jitpack-consumer/consumer-jvm/src/test/kotlin/JvmTestProbe.kt");
        const jvmTestDoubleProbe = read("samples/jitpack-consumer/consumer-jvm/src/test/kotlin/JvmTestDoubleCompileProbe.kt");
        const androidTestProbe = read("samples/jitpack-consumer/consumer-android/src/test/kotlin/AndroidTestProbe.kt");
        assert.match(jvmTestProbe, /BackendConformanceTest/);
        assert.match(jvmTestDoubleProbe, /FakeBackgroundTaskScheduler/);
        assert.match(androidTestProbe, /FakeBackgroundTaskScheduler/);
        assert.match(androidTestProbe, /BackendConformanceTest/);
    });

    await test("release-policy job gates commit messages and PR titles with commitlint", () => {
        const build = read(".github/workflows/build.yml");
        const policy = workflowJob(build, "release-policy");
        assert.match(policy, /uses: actions\/checkout@v7\s*\n\s+with:\s*\n\s+fetch-depth: 0/);
        assert.match(policy, /npm ci/);
        assert.match(policy, /scripts\/test-release-policy\.sh/);
        assert.match(policy, /npm run lint:commits/);
        assert.match(policy, /git fetch[^\n]*origin main:refs\/remotes\/origin\/main/);
        assert.equal((policy.match(/jdx\/mise-action/g) || []).length, 1, "one Node toolchain install");

        const steps = policy.split(/\n      - /).slice(1);
        const commitStep = steps.find((step) => step.includes("npm run lint:commits"));
        assert.ok(commitStep, "release-policy must lint commit messages");
        assert.doesNotMatch(commitStep, /^.*if: github\.event_name == 'push'/m);

        const titleStep = steps.find((step) => step.includes("PR_TITLE"));
        assert.ok(titleStep, "release-policy must lint the PR title");
        assert.match(titleStep, /if: github\.event_name == 'pull_request'/);
        assert.match(titleStep, /PR_TITLE:\s*\$\{\{\s*github\.event\.pull_request\.title\s*\}\}/);
        const titleRun = titleStep.slice(titleStep.indexOf("run:"));
        assert.match(titleRun, /"\$PR_TITLE"/);
        assert.match(titleRun, /commitlint/);
        assert.doesNotMatch(titleRun, /\$\{\{\s*github\.event\.pull_request\.title\s*\}\}/);
    });

    await test("commitlint accepts valid PR titles and rejects invalid ones", () => {
        const repo = createCommitlintRepo();
        try {
            for (const title of [
                "ci(release): adopt semantic-release and verify JitPack releases",
                "fix: repair the release workflow",
                "feat(core)!: change the portable contract",
            ]) {
                const result = repo.lintTitle(title);
                assert.equal(result.status, 0, `valid title rejected: ${title}\n${result.stdout}\n${result.stderr}`);
            }
            for (const title of [
                "Adopt semantic-release",
                "fix missing colon",
                "feat(core):",
            ]) {
                const result = repo.lintTitle(title);
                assert.notEqual(result.status, 0, `invalid title accepted: ${title}`);
            }
        } finally {
            repo.cleanup();
        }
    });

    await test("commitlint accepts valid multi-commit PRs and rejects invalid commits", () => {
        const repo = createCommitlintRepo();
        try {
            repo.commit("feat: add the first feature");
            const featureCommit = repo.git(["rev-parse", "HEAD"]);
            repo.commit("fix: resolve the bug");
            repo.commit("perf: speed up the scheduler");
            repo.commit("feat!: change the contract");
            repo.commit("feat: add another feature\n\nBREAKING CHANGE: old contract removed");
            repo.commit(`Revert "feat: add the first feature"\n\nThis reverts commit ${featureCommit}.`);

            const valid = repo.lintRange();
            assert.equal(valid.status, 0, `valid commits rejected:\n${valid.stdout}\n${valid.stderr}`);

            repo.commit("this is not a conventional commit");
            const invalid = repo.lintRange();
            assert.notEqual(invalid.status, 0, "an invalid commit message in a multi-commit PR must fail");
            assert.match(`${invalid.stdout}\n${invalid.stderr}`, /not a conventional commit/);
        } finally {
            repo.cleanup();
        }
    });

    await test("commitlint ignores a merge commit in the PR range", () => {
        const repo = createCommitlintRepo();
        try {
            repo.git(["checkout", "-q", "-b", "feature"]);
            repo.commit("feat: add the feature");
            repo.commit("fix: polish the feature");
            repo.git(["checkout", "-q", "main"]);
            repo.git(["merge", "--no-ff", "-q", "-m", "Merge branch 'feature' into main", "feature"]);
            const result = repo.lintRange();
            assert.equal(result.status, 0, `merge commit in range broke commitlint:\n${result.stdout}\n${result.stderr}`);
        } finally {
            repo.cleanup();
        }
    });

    await test("release state accepts a normal tip and a single valid recovery release commit", () => {
        const normal = createReleaseFixture();
        try {
            const target = normal.git(["rev-parse", "HEAD"]);
            const resolved = normal.runState("resolve", ["--target-sha", target]);
            assert.equal(resolved.status, 0, resolved.stderr);
            const state = parseKeyValueOutput(resolved.stdout);
            assert.equal(state.mode, "normal");
            assert.equal(state.main_tip, target);
            assert.equal(state.checkout_sha, target);
            assert.equal(state.version, "");
            assert.equal(state.tag, "");
            const verified = normal.runState("verify", [
                "--target-sha", target,
                "--expected-mode", "normal",
                "--expected-main-tip", target,
                "--expected-checkout-sha", target,
                "--expected-version", "",
            ]);
            assert.equal(verified.status, 0, `${verified.stdout}\n${verified.stderr}`);
        } finally {
            normal.cleanup();
        }

        const recovery = createReleaseFixture();
        try {
            const target = recovery.git(["rev-parse", "HEAD"]);
            recovery.commit("chore(release): 4.1.0 [skip ci]", {
                "gradle.properties": readFile(recovery.work, "gradle.properties").replace(
                    /^VERSION_NAME=.*$/m,
                    "VERSION_NAME=4.1.0"
                ),
            });
            const releaseCommit = recovery.git(["rev-parse", "HEAD"]);
            recovery.git(["push", "-q", "origin", "main"]);
            const resolved = recovery.runState("resolve", ["--target-sha", target]);
            assert.equal(resolved.status, 0, `${resolved.stdout}\n${resolved.stderr}`);
            const state = parseKeyValueOutput(resolved.stdout);
            assert.equal(state.mode, "recovery");
            assert.equal(state.main_tip, releaseCommit);
            assert.equal(state.checkout_sha, releaseCommit);
            assert.equal(state.version, "4.1.0");
            assert.equal(state.tag, "v4.1.0");
            const verified = recovery.runState("verify", [
                "--target-sha", target,
                "--expected-mode", "recovery",
                "--expected-main-tip", releaseCommit,
                "--expected-checkout-sha", releaseCommit,
                "--expected-version", "4.1.0",
            ]);
            assert.equal(verified.status, 0, `${verified.stdout}\n${verified.stderr}`);
        } finally {
            recovery.cleanup();
        }
    });

    await test("release state rejects every invalid recovery shape", () => {
        const updateVersion = (repo, version) =>
            readFile(repo.work, "gradle.properties").replace(
                /^VERSION_NAME=.*$/m,
                `VERSION_NAME=${version}`
            );
        const scenarios = [
            {
                name: "an arbitrary commit on top of the verified SHA",
                expected: /not a recognized release commit|neither the verified commit/i,
                prepare: (repo, _target) => {
                    repo.commit("feat: unrelated change");
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "several commits on top of the verified SHA",
                expected: /neither the verified commit|single release commit/i,
                prepare: (repo, _target) => {
                    repo.commit("chore(release): 4.1.0 [skip ci]", {
                        "gradle.properties": updateVersion(repo, "4.1.0"),
                    });
                    repo.commit("fix: unrelated follow-up");
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "a release commit whose parent is not the verified SHA",
                expected: /neither the verified commit|single release commit/i,
                prepare: (repo, _target) => {
                    repo.commit("feat: intermediate commit");
                    repo.commit("chore(release): 4.1.0 [skip ci]", {
                        "gradle.properties": updateVersion(repo, "4.1.0"),
                    });
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "a release commit with an unknown message format",
                expected: /not a recognized release commit/i,
                prepare: (repo, _target) => {
                    repo.commit("chore(release): 4.1.0", {
                        "gradle.properties": updateVersion(repo, "4.1.0"),
                    });
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "a release commit with an extra body",
                expected: /not a recognized release commit/i,
                prepare: (repo, _target) => {
                    repo.commit("chore(release): 4.1.0 [skip ci]\n\nunexpected body", {
                        "gradle.properties": updateVersion(repo, "4.1.0"),
                    });
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "a release commit whose version does not match VERSION_NAME",
                expected: /VERSION_NAME/i,
                prepare: (repo, _target) => {
                    repo.commit("chore(release): 4.1.0 [skip ci]");
                    repo.git(["push", "-q", "origin", "main"]);
                },
            },
            {
                name: "a release commit whose tag already exists",
                expected: /tag v4\.1\.0 already exists/i,
                prepare: (repo, _target) => {
                    repo.commit("chore(release): 4.1.0 [skip ci]", {
                        "gradle.properties": updateVersion(repo, "4.1.0"),
                    });
                    repo.git(["tag", "v4.1.0"]);
                    repo.git(["push", "-q", "origin", "main", "--tags"]);
                },
            },
        ];
        for (const scenario of scenarios) {
            const repo = createReleaseFixture();
            try {
                const target = repo.git(["rev-parse", "HEAD"]);
                scenario.prepare(repo, target);
                const result = repo.runState("resolve", ["--target-sha", target]);
                assert.notEqual(result.status, 0, `state resolver accepted: ${scenario.name}`);
                const output = `${result.stdout}\n${result.stderr}`;
                assert.match(output, scenario.expected, `wrong rejection reason for ${scenario.name}`);
            } finally {
                repo.cleanup();
            }
        }
    });

    await test("release state verify rejects a main change between checks", () => {
        for (const mode of ["normal", "recovery"]) {
            const repo = createReleaseFixture();
            try {
                const target = repo.git(["rev-parse", "HEAD"]);
                if (mode === "recovery") {
                    repo.commit("chore(release): 4.1.0 [skip ci]", {
                        "gradle.properties": readFile(repo.work, "gradle.properties").replace(
                            /^VERSION_NAME=.*$/m,
                            "VERSION_NAME=4.1.0"
                        ),
                    });
                    repo.git(["push", "-q", "origin", "main"]);
                }
                const resolved = repo.runState("resolve", ["--target-sha", target]);
                assert.equal(resolved.status, 0, resolved.stderr);
                const state = parseKeyValueOutput(resolved.stdout);
                assert.equal(state.mode, mode);

                repo.commit("feat: main moved while checks were in flight");
                repo.git(["push", "-q", "origin", "main"]);
                const verified = repo.runState("verify", [
                    "--target-sha", target,
                    "--expected-mode", state.mode,
                    "--expected-main-tip", state.main_tip,
                    "--expected-checkout-sha", state.checkout_sha,
                    "--expected-version", state.version,
                ]);
                assert.notEqual(verified.status, 0, `verify accepted moved main in ${mode} mode`);
                assert.match(`${verified.stdout}\n${verified.stderr}`, /main|release|commit/i);
            } finally {
                repo.cleanup();
            }
        }
    });

    await test("recovery rerun is idempotent, tags the release commit and keeps existing tags immutable", () => {
        const repo = createReleaseFixture();
        try {
            repo.commit("feat: add first feature");
            repo.commit("fix: resolve the bug");
            const target = repo.git(["rev-parse", "HEAD"]);

            const first = repo.release();
            assert.equal(first.status, 0, `${first.stdout}\n${first.stderr}`);
            const releaseCommit = repo.git(["rev-parse", "HEAD"]);
            assert.equal(repo.git(["rev-parse", "HEAD^"]), target);
            assert.equal(repo.git(["rev-parse", "v4.1.0"]), releaseCommit);
            assert.equal(repo.gitOrigin(["rev-parse", "refs/heads/main"]), releaseCommit);
            assert.equal(repo.gitOrigin(["rev-parse", "refs/tags/v4.1.0^{commit}"]), releaseCommit);

            const changelogBefore = readFile(repo.work, "CHANGELOG.md");
            const gradleBefore = readFile(repo.work, "gradle.properties");
            const readmeBefore = readFile(repo.work, "README.md");
            const commitCountBefore = repo.git(["rev-list", "--count", "HEAD"]);

            // Model the failure after @semantic-release/git pushed the release commit but before
            // semantic-release created/pushed the tag.
            repo.git(["tag", "-d", "v4.1.0"]);
            repo.git(["push", "-q", "origin", ":refs/tags/v4.1.0"]);
            const state = parseKeyValueOutput(
                repo.runState("resolve", ["--target-sha", target]).stdout
            );
            assert.equal(state.mode, "recovery");
            assert.equal(state.checkout_sha, releaseCommit);
            assert.equal(state.version, "4.1.0");

            const recoveryEnv = {
                RELEASE_MODE: state.mode,
                RELEASE_TARGET_SHA: target,
                RELEASE_MAIN_TIP: state.main_tip,
                RELEASE_CHECKOUT_SHA: state.checkout_sha,
                RELEASE_VERSION: state.version,
            };
            const recovered = repo.release(recoveryEnv);
            assert.equal(recovered.status, 0, `${recovered.stdout}\n${recovered.stderr}`);
            assert.equal(repo.git(["rev-parse", "HEAD"]), releaseCommit, "no second release commit");
            assert.equal(repo.git(["rev-list", "--count", "HEAD"]), commitCountBefore);
            assert.equal(readFile(repo.work, "CHANGELOG.md"), changelogBefore, "changelog must not duplicate");
            assert.equal(readFile(repo.work, "gradle.properties"), gradleBefore);
            assert.equal(readFile(repo.work, "README.md"), readmeBefore);
            assert.equal(repo.git(["status", "--porcelain"]), "");
            assert.deepEqual(repo.git(["tag", "--sort=-v:refname"]).split("\n"), ["v4.1.0", "v4.0.0"]);
            assert.equal(repo.git(["rev-parse", "v4.1.0"]), releaseCommit);
            assert.equal(repo.gitOrigin(["rev-parse", "refs/tags/v4.1.0^{commit}"]), releaseCommit);
            assert.equal(repo.gitOrigin(["rev-parse", "refs/heads/main"]), releaseCommit);

            // Re-running after successful completion must not publish or move the existing tag.
            const stateAfterSuccess = repo.runState("resolve", ["--target-sha", target]);
            assert.notEqual(stateAfterSuccess.status, 0, "a completed release must not be accepted as recovery");
            const rerunRecovery = repo.release(recoveryEnv);
            assert.equal(rerunRecovery.status, 0, `${rerunRecovery.stdout}\n${rerunRecovery.stderr}`);
            assert.match(`${rerunRecovery.stdout}\n${rerunRecovery.stderr}`, /no (relevant changes|new version)/i);
            assert.equal(repo.git(["rev-parse", "v4.1.0"]), releaseCommit);
            assert.equal(repo.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(readFile(repo.work, "CHANGELOG.md"), changelogBefore);

            // Direct semantic-release rerun after success stays a clean no-op.
            const rerun = repo.release();
            assert.equal(rerun.status, 0, `${rerun.stdout}\n${rerun.stderr}`);
            assert.equal(repo.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(repo.git(["rev-parse", "v4.1.0"]), releaseCommit);
        } finally {
            repo.cleanup();
        }
    });

    await test("direct semantic-release recovery from a release commit without a tag is idempotent", () => {
        const repo = createReleaseFixture();
        try {
            repo.commit("feat: add first feature");
            repo.commit("fix: resolve the bug");
            const first = repo.release();
            assert.equal(first.status, 0, `${first.stdout}\n${first.stderr}`);
            const releaseCommit = repo.git(["rev-parse", "HEAD"]);
            const changelogBefore = readFile(repo.work, "CHANGELOG.md");
            repo.git(["tag", "-d", "v4.1.0"]);
            repo.git(["push", "-q", "origin", ":refs/tags/v4.1.0"]);

            const recovered = repo.release();
            assert.equal(recovered.status, 0, `${recovered.stdout}\n${recovered.stderr}`);
            assert.equal(repo.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(readFile(repo.work, "CHANGELOG.md"), changelogBefore);
            assert.equal(repo.git(["rev-parse", "v4.1.0"]), releaseCommit);
            assert.equal(repo.git(["status", "--porcelain"]), "");
        } finally {
            repo.cleanup();
        }
    });

    await test("recovery fails closed on version mismatch or incomplete release files without leaving changes", () => {
        const versionMismatch = createReleaseFixture();
        try {
            versionMismatch.commit("feat: add first feature");
            versionMismatch.commit("fix: resolve the bug");
            const target = versionMismatch.git(["rev-parse", "HEAD"]);
            versionMismatch.commit("chore(release): 4.2.0 [skip ci]", {
                "gradle.properties": readFile(versionMismatch.work, "gradle.properties").replace(
                    /^VERSION_NAME=.*$/m,
                    "VERSION_NAME=4.2.0"
                ),
            });
            versionMismatch.git(["push", "-q", "origin", "main"]);
            const releaseCommit = versionMismatch.git(["rev-parse", "HEAD"]);
            const changelogBefore = readFile(versionMismatch.work, "CHANGELOG.md");
            const result = versionMismatch.release({
                RELEASE_MODE: "recovery",
                RELEASE_TARGET_SHA: target,
                RELEASE_MAIN_TIP: releaseCommit,
                RELEASE_CHECKOUT_SHA: releaseCommit,
                RELEASE_VERSION: "4.2.0",
            });
            assert.notEqual(result.status, 0, "a release commit for the wrong calculated version must fail");
            assert.match(`${result.stdout}\n${result.stderr}`, /4\.2\.0|4\.1\.0|version/i);
            assert.equal(versionMismatch.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(versionMismatch.git(["status", "--porcelain"]), "");
            assert.equal(readFile(versionMismatch.work, "CHANGELOG.md"), changelogBefore);
            assert.deepEqual(versionMismatch.git(["tag", "--sort=-v:refname"]).split("\n"), ["v4.0.0"]);
        } finally {
            versionMismatch.cleanup();
        }

        const incompleteFiles = createReleaseFixture();
        try {
            incompleteFiles.commit("feat: add first feature");
            incompleteFiles.commit("fix: resolve the bug");
            const target = incompleteFiles.git(["rev-parse", "HEAD"]);
            incompleteFiles.commit("chore(release): 4.1.0 [skip ci]", {
                "gradle.properties": readFile(incompleteFiles.work, "gradle.properties").replace(
                    /^VERSION_NAME=.*$/m,
                    "VERSION_NAME=4.1.0"
                ),
            });
            incompleteFiles.git(["push", "-q", "origin", "main"]);
            const releaseCommit = incompleteFiles.git(["rev-parse", "HEAD"]);
            const changelogBefore = readFile(incompleteFiles.work, "CHANGELOG.md");
            const result = incompleteFiles.release({
                RELEASE_MODE: "recovery",
                RELEASE_TARGET_SHA: target,
                RELEASE_MAIN_TIP: releaseCommit,
                RELEASE_CHECKOUT_SHA: releaseCommit,
                RELEASE_VERSION: "4.1.0",
            });
            assert.notEqual(result.status, 0, "incomplete release files must fail recovery");
            assert.equal(incompleteFiles.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(incompleteFiles.git(["status", "--porcelain"]), "");
            assert.equal(readFile(incompleteFiles.work, "CHANGELOG.md"), changelogBefore);
            assert.deepEqual(incompleteFiles.git(["tag", "--sort=-v:refname"]).split("\n"), ["v4.0.0"]);
        } finally {
            incompleteFiles.cleanup();
        }

        const existingTag = createReleaseFixture();
        try {
            existingTag.commit("feat: add first feature");
            existingTag.commit("fix: resolve the bug");
            const target = existingTag.git(["rev-parse", "HEAD"]);
            existingTag.commit("chore(release): 4.1.0 [skip ci]", {
                "gradle.properties": readFile(existingTag.work, "gradle.properties").replace(
                    /^VERSION_NAME=.*$/m,
                    "VERSION_NAME=4.1.0"
                ),
            });
            existingTag.git(["push", "-q", "origin", "main"]);
            const releaseCommit = existingTag.git(["rev-parse", "HEAD"]);
            // An existing tag for the version named by the release commit must never be moved
            // or overwritten. Put the tag on an earlier commit so semantic-release still
            // calculates a release and reaches the recovery guard.
            const tagTarget = existingTag.git(["rev-parse", "HEAD^^"]);
            existingTag.git(["tag", "v4.1.0", tagTarget]);
            existingTag.git(["push", "-q", "origin", "refs/tags/v4.1.0"]);
            const changelogBefore = readFile(existingTag.work, "CHANGELOG.md");
            const result = existingTag.release({
                RELEASE_MODE: "recovery",
                RELEASE_TARGET_SHA: target,
                RELEASE_MAIN_TIP: releaseCommit,
                RELEASE_CHECKOUT_SHA: releaseCommit,
                RELEASE_VERSION: "4.1.0",
            });
            assert.notEqual(result.status, 0, "recovery must reject an existing tag");
            assert.match(`${result.stdout}\n${result.stderr}`, /tag|exists|release/i);
            assert.equal(existingTag.git(["rev-parse", "HEAD"]), releaseCommit);
            assert.equal(existingTag.git(["status", "--porcelain"]), "");
            assert.equal(readFile(existingTag.work, "CHANGELOG.md"), changelogBefore);
            assert.equal(existingTag.git(["rev-parse", "v4.1.0"]), tagTarget);
        } finally {
            existingTag.cleanup();
        }
    });

    if (process.exitCode) {
        console.error(`\n${passed} test(s) passed, failures above`);
        process.exit(process.exitCode);
    }
    console.log(`\nall ${passed} release policy tests passed`);
}

function readFile(root, relative) {
    return fs.readFileSync(path.join(root, relative), "utf8");
}

main().catch((error) => {
    console.error(error);
    process.exit(1);
});
