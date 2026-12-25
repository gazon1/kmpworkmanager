---
title: 'JitPack distribution and semantic-release ownership of the release'
date: 2026-12-24
status: accepted
tags: ['release', 'jitpack', 'ci']
---

# JitPack distribution and semantic-release ownership of the release

## Context

Consumers must be able to resolve KMP WorkManager as normal Gradle dependencies through
[JitPack](https://jitpack.io/) from immutable tags of the public repository, without cloning
the repository or using local staging. Before this decision the repository had:

- a manual `workflow_dispatch` release workflow (`release.yml`) that bumped the version from
  an input, generated a changelog with git-cliff, tagged, and then built a Maven Central
  bundle for manual upload;
- a legacy GitHub Packages workflow (`publish.yml`);
- no tags or semantic-release configuration to calculate a version from commits.

That left two competing release paths, a manual version input, and a distribution path
(GitHub Packages / Maven Central) that JitPack does not need.

## Decision

1. **JitPack is the public distribution path.** Consumers use the JitPack group
   `com.github.gazon1.kmpworkmanager`, the module artifact ids of the published publications,
   and an immutable `vX.Y.Z` Git tag as the version. `.github/workflows/publish.yml`,
   `release.yml`, `cliff.toml` and the manual `scripts/release-version.sh` are removed. No
   Maven Central credentials, signing keys or upload pipeline are added for JitPack.
2. **semantic-release is the single authoritative release mechanism.** `.releaserc.json`
   (angular preset, explicit `feat` → minor, `fix`/`perf` → patch, breaking → major, revert →
   no release) decides the version and notes. A single release job runs only on a push to
   `main`, only after `PR gate (all checks)` succeeded, and only for `main`'s tip.
3. **The release commit carries the synchronized version references.** A local prepare plugin
   (`scripts/release/semantic-release-version-sync.cjs`) writes the calculated version into
   `gradle.properties` (`VERSION_NAME`) and the current JitPack coordinates in the
   installation documentation. `@semantic-release/git` commits those files and pushes `main`,
   which moves `nextRelease.gitHead`; semantic-release then creates and pushes the immutable
   tag at the release commit. The GitHub Release is published by `@semantic-release/github`.
4. **The committed CHANGELOG is preserved.** `@semantic-release/changelog` writes the generated
   semantic-release notes to `CHANGELOG.md`, keeping the existing header and all previous
   entries. `git-cliff` is not used so there is no second format or duplicate section. A local
   notes-limit plugin (ported from `gazon1/sing`) bounds only the GitHub release body at a
   line boundary; the full notes remain in the changelog.
5. **No `jitpack.yml` is required today.** The checked-in Gradle wrapper, build files and
   `gradle/gradle-daemon-jvm.properties` build the repository on the current JitPack image
   (the Android SDK platform and the Java 17 toolchain are provisioned by the build). A
   `jitpack.yml` is added only if a real JitPack build proves the environment needs an
   override.
6. **The external JitPack verification covers every documented coordinate.** The standalone
   `samples/jitpack-consumer` compiles JVM and Android main/test sources, resolves every
   main/test compile and runtime classpath (the Android unit-test configurations through an
   artifact view that excludes the consumer project component), verifies the selected KMP
   variants, transitive dependencies and the single requested version, and rejects Android
   AARs on JVM classpaths. The existing `samples/ksp-consumer` is parameterized by
   `backendGroup` / `backendRepository` and reused by `scripts/test-jitpack-consumer.sh` with
   the JitPack group and repository, so `kmpworker-annotations` and `kmpworker-ksp` are
   exercised through real KSP processing on JVM and Android. The existing
   `scripts/test-ksp-consumer.sh` local-staging check remains unchanged and separate.
7. **Commit conventions are a CI quality gate.** The existing `release-policy` job checks
   out full history, refreshes `origin/main`, runs the installed commitlint on the PR commit
   range (`npm run lint:commits`), and lints the PR title from an environment variable via
   commitlint's stdin input. The title step runs only for pull requests, requires no extra
   GitHub API permission, and uses the existing `commitlint` configuration in `package.json`
   without changing `.releaserc.json` release rules.
8. **A partially completed release is recoverable without weakening the publication guards.**
   The publication job resolves the state in one shared script
   (`scripts/release/semantic-release-release-state.cjs`): either `origin/main` is the verified
   `github.sha` (normal run), or it is exactly one release commit whose only parent is
   `github.sha`, whose message is `chore(release): X.Y.Z [skip ci]`, whose `gradle.properties`
   `VERSION_NAME` matches `X.Y.Z`, and whose tag `vX.Y.Z` is absent (recovery). For recovery the
   workflow checks out that release commit, repeats the same state check immediately before
   `npx semantic-release`, and rejects arbitrary commits, multiple commits, bad messages,
   version mismatches, existing tags and any `main` movement between checks. The local
   `semantic-release-recovery-guard.cjs` plugin verifies the calculated version and file
   synchronization, and makes the changelog prepare idempotent because the installed
   `@semantic-release/changelog` prepends unconditionally and `@semantic-release/git` commits
   any modification. It removes the exact existing generated section before the changelog plugin
   writes it back identically, so `@semantic-release/git` produces no second release commit and
   semantic-release tags the existing release commit; a failure restores the changelog. Manual
   `workflow_dispatch` remains dry-run only and is never a publish fallback.

## Reused from `gazon1/sing` and deliberate deviations

| Sing file / policy | Adaptation here | Why |
|---|---|---|
| `package.json` pinned semantic-release/commitlint dependencies and scripts | Same versions and scripts, repository renamed; added `@semantic-release/changelog` and `@semantic-release/git` | This is a library with a Gradle version file and an existing `CHANGELOG.md`; Sing's app release has a separate artifact publisher. |
| `package-lock.json` | Regenerated from scratch with `npm install --package-lock-only` | Reproducible `npm ci`; never hand-edited. |
| `.releaserc.json` | `main` branch, `v${version}` tags, angular analysis and explicit rules copied; added `parserOpts` (`breakingHeaderPattern`) to commit-analyzer and release-notes-generator | Same release policy. The angular preset does not parse the Conventional Commits `feat!:` shorthand as breaking by default, so an explicit breaking type/scope syntax would be silently ignored without `parserOpts`; the acceptance requires `!` and `BREAKING CHANGE:` both to map to major. Added changelog, version-sync and git prepare plugins. |
| `scripts/release/semantic-release-notes-limit.cjs` | Copied, with the `prepare` hook signature corrected to `(pluginConfig, context)` and local policy tests | Applies to large note bodies as in Sing. semantic-release passes plugin options as the first hook argument; the single-argument port would have received options instead of the release context and never cut a body. |
| `.github/workflows/semantic-release.yml` | Adapted reusable workflow (`workflow_call` publish input + `workflow_dispatch` dry run), called from `build.yml` after `pr-gate` | This repository's `build.yml` owns CI and `pr-gate` is the required aggregate. The gate's exhaustive job poll ignores the `Semantic release` job because that job consumes the gate. |
| Commitlint in `release-policy` | Runs the existing installed commitlint on `origin/main..HEAD` and on the PR title passed through `PR_TITLE`; full-history checkout, title step skipped on push | Sing lints commit/PR titles in CI, but this repository has no separate commitlint workflow: the existing `release-policy` job is the mandatory gate, and the PR title comes from the event context without extra API permissions. |
| JitPack verification consumer | Expanded `samples/jitpack-consumer` to all nine coordinates and main/test classpaths; reused/parameterized `samples/ksp-consumer` for JitPack KSP | The original consumer only declared a subset of coordinates and ignored Android test classpaths; the existing KSP consumer is reused instead of creating a second implementation. |
| `.github/pkl/workflows/semantic-release.pkl` | Not ported; YAML is the source of truth | This repository does not use Pkl; adding Pkl just for this workflow would introduce a second build-tool requirement without a justified migration. |
| `mise.toml` Node `26.15.0` | Added minimal `mise.toml` with only Node pinned | No other external release tools exist here. |
| GitHub App installation token for tag/release creation | `GITHUB_TOKEN` with `contents: write` only on the publication job; read-only for dry run | This repository needs no tag-triggered Actions for JitPack (JitPack builds tags on demand). The optional Firebase Test Lab tag workflow has no configured secret and is not part of the release; if a future tag-triggered workflow becomes required, the credential model must be revisited because a tag pushed with `GITHUB_TOKEN` does not trigger workflows. No silent fallback is introduced. |
| Draft GitHub release (`draftRelease: true`) | `draftRelease: false` | Sing drafts a release because its `release.yml` attaches packages and publishes the draft. This repository has no artifact-attaching release workflow; a draft would remain unpublished. Publishing the release directly through semantic-release keeps the required Release and its notes visible to consumers. |
| No changelog writer (GitHub release notes only) | Committed `CHANGELOG.md` via `@semantic-release/changelog` | The repository already maintains `CHANGELOG.md`; the issue requires an explicit tested decision. The changelog writer is tested, and git-cliff is retired. |
| Recovery state and changelog idempotency | Local `semantic-release-release-state.cjs` + `semantic-release-recovery-guard.cjs` | `@semantic-release/changelog` is not idempotent on rerun and `@semantic-release/git` commits the duplicate changelog; a shared state resolver plus guard preserves the single version/tag/commit guarantee and refuses invalid or already-tagged states. |

## Baseline migration

semantic-release derives the next version from an existing tag. The repository carries
`VERSION_NAME=4.0.0` and a `4.0.0` changelog entry from the commit that set 4.0.0, so the
migration baseline is the `v4.0.0` tag on that commit. The tag must exist before semantic-release
takes over; after that, semantic-release is the only mechanism that creates release tags. The
command is documented in `docs/releasing.md`.

## Consequences

- One mechanism decides the version, the tag, the changelog and the GitHub Release; a manual
  version input or a second calculator cannot conflict with it.
- `VERSION_NAME`, the README/docs coordinates and `CHANGELOG.md` at a tag match that tag.
- A consumer resolves `com.github.gazon1.kmpworkmanager:<module>:vX.Y.Z` from JitPack with
  Gradle Module Metadata selecting the Android/JVM variants and transitive dependencies; the
  post-release job verifies all nine documented coordinates, test classpaths and KSP processing.
- An invalid conventional commit or PR title is rejected by the mandatory `release-policy` job
  before semantic-release can miscompute a release.
- Release automation has a write token only in the publication job on `main`; fork pull
  requests cannot see it.
- JitPack builds are on demand from the tag; inspecting the build log, retrying a failed build
  and the recovery procedure are documented in `docs/releasing.md`.
- A failure between the release commit push and tag creation is recoverable by re-running the
  same publication job without duplicating the changelog, release commit or tag; invalid states
  fail closed and a completed release tag is never overwritten.
- The existing local Maven staging checks (including the JVM backend consumer check) remain
  independent local verification and are not presented as proof of JitPack publication.

## Links

- `docs/releasing.md` — runbook and coordinates.
- `.releaserc.json`, `package.json`, `package-lock.json`, `mise.toml`.
- `scripts/release/semantic-release-version-sync.cjs`, `scripts/release/semantic-release-notes-limit.cjs`.
- `scripts/release/semantic-release-release-state.cjs`, `scripts/release/semantic-release-recovery-guard.cjs`.
- `.github/workflows/semantic-release.yml`, `.github/workflows/build.yml`.
- `samples/jitpack-consumer`, `samples/ksp-consumer`, `scripts/test-jitpack-consumer.sh`.
- `scripts/tests/test-release-policy.cjs`.
