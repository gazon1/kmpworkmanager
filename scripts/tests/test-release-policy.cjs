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
    "kmpworkmanager-http",
    "kmpworker-annotations",
    "kmpworker-ksp",
    "kmpworkmanager-testing",
    "kmpworker-testing",
];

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
        assert.equal(changelog.changelogTitle, read("CHANGELOG.md").slice(0, read("CHANGELOG.md").indexOf("## [")).trim());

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
        assert.match(workflow, /The commit must be the tip of main/);
        assert.match(workflow, /main must still be at this commit/);
        assert.match(workflow, /Require the migration baseline tag/);
        assert.match(workflow, /refs\/tags\/v4\.0\.0/);
        assert.match(workflow, /Verify the tagged release from a clean JitPack consumer/);
        assert.match(workflow, /JITPACK_VERSION="\$TAG" scripts\/test-jitpack-consumer\.sh/);
        assert.match(workflow, /git describe --tags --exact-match HEAD/);
        assert.match(workflow, /socketTimeout=300000/);
        assert.doesNotMatch(workflow, /RELEASE_APP|create-github-app-token|Maven Central|SIGNING_/);
        assert.match(read("docs/releasing.md"), /https:\/\/jitpack\.io\/com\/github\/gazon1\/kmpworkmanager\/<tag>\/build\.log/);
        assert.match(read("docs/releasing.md"), /com\.github\.gazon1\.kmpworkmanager:kmpworkmanager-jvm/);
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
            fs.mkdirSync(path.join(work, "scripts"), { recursive: true });
            fs.cpSync(path.join(ROOT, "scripts/release"), path.join(work, "scripts/release"), { recursive: true });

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

    await test("JitPack consumer covers all nine published coordinates and real test/KSP paths", () => {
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
