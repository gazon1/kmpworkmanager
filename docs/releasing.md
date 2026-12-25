# Releasing

This repository uses [semantic-release](https://github.com/semantic-release/semantic-release)
as the **single authoritative release mechanism**. semantic-release decides the version from
Conventional Commits, keeps `gradle.properties` and the user-facing dependency coordinates in
sync, updates `CHANGELOG.md`, pushes the release commit and the immutable `vX.Y.Z` tag, and
publishes the GitHub Release with the generated notes. There is no manual version-bump input
and no second version calculator.

The public distribution path is [JitPack](https://jitpack.io/). JitPack builds the pushed
`vX.Y.Z` tag on demand with the checked-in Gradle wrapper. No release workflow uploads
artifacts, holds Maven Central credentials or signs anything for JitPack.

See [the ADR](decisions/2026-12-24-jitpack-semantic-release.md) for the decisions and the
deliberate deviations from the Sing template.

## JitPack coordinates

Repository configuration for consumers:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        maven {
            url = uri("https://jitpack.io")
            content { includeGroup("com.github.gazon1.kmpworkmanager") }
        }
    }
}
```

Group: `com.github.gazon1.kmpworkmanager`.

### Publication audit

- **Modules and boundaries.** Published modules are `kmpworker-core` (Core SPI/runtime),
  `kmpworker` (Android facade), `kmpworker-jvm`, `kmpworker-jvm-durable`,
  `kmpworker-room-durable`, `kmpworker-http`,
  `kmpworker-annotations`, `kmpworker-ksp`, `kmpworker-testing-android` (legacy test doubles,
  published as `kmpworker-testing`) and `kmpworker-testing` (reusable conformance suite,
  published as `kmpworkmanager-testing`). `composeApp` and `spikes:db-scheduler-spike` are not
  published; JitPack already excludes the app assemble task.
- **Version source.** Each module reads `VERSION_NAME` from the root `gradle.properties` (or the
  environment fallback for local snapshots). semantic-release writes the next version there and
  pushes the release commit, so the tag and `VERSION_NAME` match. JitPack publishes the build
  under the requested tag version.
- **Repository namespace.** The Gradle publications name their Maven group `dev.brewkits` for
  the local/Maven Central staging path. JitPack's on-demand build publishes the same artifacts
  under `com.github.gazon1.kmpworkmanager` and rewrites the POM/module dependency group and
  version to that namespace; no Gradle publication change is required for JitPack, and the
  local staging checks remain independent. The consumer-facing coordinates are the JitPack
  ones below.
- **Kotlin Multiplatform metadata and variants.** The root KMP publications keep Gradle Module
  Metadata with `available-at` redirects: a JVM consumer of `kmpworkmanager-jvm`,
  `kmpworkmanager-core` or `kmpworkmanager-http` resolves the `-jvm` artifact;
  an Android consumer of `kmpworkmanager` or `kmpworkmanager-http` resolves the `-android`
  AAR plus the JVM Core artifact transitively. `kmpworkmanager-room-durable` is a
  Kotlin Multiplatform publication (Android and JVM Desktop) over Room. `kmpworker-jvm-durable`,
  `kmpworker-ksp` and `kmpworkmanager-testing` are plain JVM publications.
- **Build requirements.** The repository needs JDK 17 for its toolchain and the Android SDK
  for the Android modules. JitPack runs the checked-in Gradle 9.0.0 wrapper; the build uses
  `gradle/gradle-daemon-jvm.properties` (JetBrains JDK 21 on the current image) and the
  foojay toolchain resolver provisions the Java 17 toolchain, while the Android SDK platform
  and build tools are installed by JitPack.

| Consumer artifact | Coordinate | Module | Notes |
|---|---|---|---|
| Core SPI / runtime | `com.github.gazon1.kmpworkmanager:kmpworkmanager-core:<tag>` | `kmpworker-core` | Kotlin Multiplatform metadata; JVM variant is `kmpworkmanager-core-jvm`. |
| Android facade | `com.github.gazon1.kmpworkmanager:kmpworkmanager:<tag>` | `kmpworker` | Resolves the `kmpworkmanager-android` AAR for an Android consumer. |
| JVM Desktop backend | `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:<tag>` | `kmpworker-jvm` | Resolves `kmpworkmanager-jvm-jvm` for a JVM consumer; brings Core transitively. |
| Durable JVM backend | `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:<tag>` | `kmpworker-jvm-durable` | Plain JVM artifact; Room-backed default; brings the in-process JVM backend, the Room scheduler engine and Core transitively. |
| Room scheduler engine | `com.github.gazon1.kmpworkmanager:kmpworkmanager-room-durable:<tag>` | `kmpworker-room-durable` | Kotlin Multiplatform (Android + JVM Desktop) Room Scheduler Engine; resolves `-android` / `-jvm` variants. |
| HTTP workers | `com.github.gazon1.kmpworkmanager:kmpworkmanager-http:<tag>` | `kmpworker-http` | Resolves `kmpworkmanager-http-android` or `kmpworkmanager-http-jvm`. |
| KSP annotations | `com.github.gazon1.kmpworkmanager:kmpworker-annotations:<tag>` | `kmpworker-annotations` | Kotlin Multiplatform metadata; Android and JVM variants. |
| KSP processor | `com.github.gazon1.kmpworkmanager:kmpworker-ksp:<tag>` | `kmpworker-ksp` | JVM artifact used in the `ksp(...)` configuration. |
| Backend conformance suite | `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:<tag>` | `kmpworker-testing` | Test-only reusable backend conformance suite. |
| Test doubles (legacy facade API) | `com.github.gazon1.kmpworkmanager:kmpworker-testing:<tag>` | `kmpworker-testing-android` | Test-only fake scheduler; resolves `kmpworker-testing-android` or `kmpworker-testing-jvm`. |

The consumed version is the exact Git tag `vX.Y.Z` (JitPack versions are the tag name). Do not
use `main` or a `-SNAPSHOT` branch coordinate for normal consumers. Gradle Module Metadata selects the
target variant automatically, including transitive dependencies; the `-jvm` / `-android`
artifacts are implementation details of that metadata and are not the coordinates a consumer
should declare.

## JitPack build environment

JitPack auto-detects the Gradle wrapper (`gradle/wrapper/gradle-wrapper.properties`, Gradle
9.0.0) and runs `./gradlew clean -Pgroup=... -Pversion=<tag> -xtest -xlint -x :composeApp:assemble
assemble publishToMavenLocal`. That build:

- uses the JDK selected by the checked-in `gradle/gradle-daemon-jvm.properties` (JetBrains
  JDK 21 on current JitPack images) and the `org.gradle.toolchains.foojay-resolver-convention`
  plugin provisions the Kotlin/Java 17 toolchain required by the Android and JVM targets;
- installs the Android SDK platform/build-tools that `compileSdk` asks for (JitPack accepts the
  Android licenses on its build image);
- publishes every published module to the JitPack-rewritten coordinate namespace, rewrites the
  POM/metadata dependency group to `com.github.gazon1.kmpworkmanager` and the version to the
  tag/commit.

No `jitpack.yml` is checked in because the build already succeeds with the checked-in wrapper
and build files. Add one only if a real JitPack build shows the build environment actually
needs an override (for example a different JDK or a custom install command); a custom
`install:` command must preserve the JitPack group/version rewriting contract.

## The release pipeline

```
merge/push to main
        │
        ▼
CI (.github/workflows/build.yml) - every check, including
   `Release automation policy` (npm ci + scripts/test-release-policy.sh)
        │
        ▼
PR gate (all checks) - the one aggregate required status
        │  (the `release` job needs this gate and exists only on a push to main)
        ▼
Semantic release (.github/workflows/semantic-release.yml, reusable)
   - only a push to main may publish
   - the released SHA must be main's tip (checked twice)
   - npx semantic-release (GITHUB_TOKEN, contents: write)
        │
        ├─ prepares VERSION_NAME, README/docs coordinates, CHANGELOG.md
        ├─ commits `chore(release): X.Y.Z [skip ci]`, pushes main
        ├─ creates the immutable `vX.Y.Z` tag at that release commit and pushes it
        ├─ creates the GitHub Release with the generated notes
        └─ verifies `vX.Y.Z` from the clean JitPack consumer sample (JVM + Android)
        │
        ▼
JitPack builds `vX.Y.Z` on demand (triggered by the verification consumer, and by
any consumer that first resolves the tag)
```

A manual run of **Semantic release** (`workflow_dispatch`) is always a **dry run**: it checks
out the full history, runs `npm ci`, and runs `npx semantic-release --dry-run --no-ci` with a
read-only `GITHUB_TOKEN`. It prints the next version and notes and writes nothing. There is no
input that turns the manual run into a publication.

The release job is the only job with `contents: write`. Pull requests never run it, so no
release credential is exposed to a fork pull request. After semantic-release publishes the
tag and GitHub Release, the same job runs `scripts/test-jitpack-consumer.sh` against that exact
tag: the JitPack build is triggered on demand and the clean JVM and Android consumer sample
must compile, resolve every main/test classpath and the selected variants, and exercise KSP
processing on both targets before the release job succeeds. If the tag is not at `HEAD` (no
relevant commits since the previous release), the verification step is a no-op.

The `Release automation policy` CI job also enforces the conventional commit contract before a
pull request can merge: it checks out the full history (plus `origin/main`), lints the PR
commit range `origin/main..HEAD` with the installed `commitlint` via `npm run lint:commits`,
and lints the PR title by piping the event title through `commitlint` from an environment
variable. The title step is skipped on ordinary push events, where no PR title exists. No
extra GitHub API permission is needed.

### Commit conventions and version rules

Pull request titles and commit messages must follow
[Conventional Commits](https://www.conventionalcommits.org/):

```
<type>[optional scope][!]: <description>

[optional body]

[BREAKING CHANGE: description]
```

| Commit | Release |
|---|---|
| `feat: ...` / `feat(scope): ...` | minor (`X.Y+1.0`) |
| `fix: ...` / `perf: ...` | patch (`X.Y.Z+1`) |
| `!` after type/scope or a `BREAKING CHANGE:` footer | major (`X+1.0.0`) |
| `revert: ...` | no release |
| `docs`, `chore`, `refactor`, `test`, `ci`, `build`, `style` | no release |

A revert that also carries a `BREAKING CHANGE:` footer is still a major release. The rules are
in `.releaserc.json`; example commits can be linted locally with:

```sh
npm ci
npm run lint:commits
```

## What semantic-release updates

1. `@semantic-release/commit-analyzer` (angular preset + explicit release rules) calculates the
   next version. `parserOpts` adds `breakingHeaderPattern` to the angular preset so both the
   `feat!:` shorthand and the `BREAKING CHANGE:` footer produce a breaking note and a major
   release.
2. `@semantic-release/release-notes-generator` (angular preset, same `parserOpts`) generates
   notes from the commits since the previous tag.
3. `scripts/release/semantic-release-recovery-guard.cjs` runs before the changelog plugin:
   for a recovered release commit it verifies the calculated version against the release
   commit message and removes the existing generated changelog section so
   `@semantic-release/changelog` writes the identical section back without creating a diff.
   Normal releases pass through unchanged.
4. `@semantic-release/changelog` prepends the generated notes to `CHANGELOG.md`, keeping the
   existing header and all previous release entries. **The committed CHANGELOG is preserved**
   as a tested writer decision; `git-cliff` and `cliff.toml` are removed so there is no second
   changelog format or duplicate section.
5. `scripts/release/semantic-release-version-sync.cjs` (local plugin) writes the version into
   `gradle.properties` (`VERSION_NAME`, without a `v`) and every current JitPack dependency
   coordinate in the installation READMEs/docs as the exact `vX.Y.Z` Git tag (JitPack's version
   is the tag itself). Historical migration guides, release notes and the deliberate Ktor 2 pin
   are not rewritten. The operation is idempotent.
6. `@semantic-release/git` commits the updated files with
   `chore(release): <version> [skip ci]` and pushes `main`. Because the commit moves `HEAD`,
   semantic-release tags the **release commit** (not the pre-release commit), so `VERSION_NAME`,
   the README coordinates and `CHANGELOG.md` at the tag all match the tag. In recovery there
   are no updated files left, so it creates no second commit.
7. `scripts/release/semantic-release-notes-limit.cjs` truncates only the GitHub release body if
   a large release would exceed GitHub's 125000-character limit (at a line boundary, with a
   marker pointing at the compare link). The full notes remain in `CHANGELOG.md`.
8. `@semantic-release/github` publishes the GitHub Release for the tag with the generated notes.
   `draftRelease` is `false` here because this repository has no artifact-attaching release
   workflow that would publish a draft; a draft would otherwise remain unpublished.

`gradle.properties` stays the version source used by every Gradle module
(`VERSION_NAME`), and `kmpworker-http` derives its `LIBRARY_VERSION` constant from it. There is
no manual bump input and no `scripts/release-version.sh`.

### Baseline tag migration

semantic-release starts from an existing Git tag. The repository was at `VERSION_NAME=4.0.0`
before semantic-release was introduced, so the migration baseline is the `v4.0.0` tag on
commit `6b26176b9d59cdea4d89e0ca1beb54563b7ad314` (the `feat!: publish an Android + JVM only matrix and remove the iOS target`
commit that set 4.0.0). Create it once before the first automated release if it does not
exist. Both the manual dry-run and the real publication verify that the tag peels to this
exact commit; a tag with the right name but a different target is rejected. Lightweight and
annotated tags are both accepted:

```sh
git tag v4.0.0 6b26176
git push origin v4.0.0
```

After that, semantic-release is the only mechanism that creates release tags; never create a
release tag by hand. Both the dry-run and publication jobs run
`scripts/release/verify-baseline-tag.sh` against the full expected SHA and fail closed if the
tag is missing or points elsewhere. Without the baseline tag semantic-release would otherwise
calculate the first release as `1.0.0`.

The first publication requires a real `push` event on `main`. Merge the bootstrap PR through
GitHub's normal UI or push the resulting commit with a user/PAT credential. Do not merge/push
from another Actions workflow using its default `GITHUB_TOKEN`: GitHub suppresses most
downstream workflow runs for events caused by that token, so the release job may never start.
The `workflow_dispatch` run is intentionally read-only and cannot be used as a publish
fallback. After merging, verify that the CI workflow has a `push` run for the resulting
`main` commit and that its `Semantic release` job ran.

### Recovery

`@semantic-release/git` commits and pushes the release commit during `prepare`, while
semantic-release creates and pushes the tag only after `prepare` succeeds. If the job fails in
between, `main` already contains the release commit but the immutable tag is missing. The
publication job's state resolver handles this exact state without a second release mechanism:

- **Normal publication:** `origin/main` is the verified `github.sha`; the workflow checks out
  that commit, verifies the state again immediately before semantic-release, and runs it.
- **Recovery of an unfinished release:** `origin/main` is exactly one commit whose only parent
  is `github.sha`, whose message is `chore(release): X.Y.Z [skip ci]`, whose
  `gradle.properties` `VERSION_NAME` is `X.Y.Z`, and whose tag `vX.Y.Z` does not exist. The
  workflow checks out that release commit instead of the old `github.sha` and runs
  semantic-release from it.

The state contract is implemented once in
`scripts/release/semantic-release-release-state.cjs`: `resolve` chooses the checkout SHA and
`verify` repeats the same check immediately before `npx semantic-release`. The workflow refuses
to continue (without creating a tag or release) when `origin/main` is anything else: an
arbitrary commit, more than one extra commit, a commit whose parent is not `github.sha`, an
unknown or extra-body release message, a mismatched `VERSION_NAME`, an existing tag, or any
change of `main` between the two checks. An existing tag is never moved or overwritten.

A recovery rerun is idempotent. The local `semantic-release-recovery-guard.cjs` plugin runs
before `@semantic-release/changelog` and before `@semantic-release/git`:

- its `verifyRelease` hook refuses a release commit whose message version differs from the
  version semantic-release calculated (the usual consequence of an arbitrary or stale commit);
- its `prepare` hook verifies `VERSION_NAME` and every current JitPack coordinate reference is
  already synchronized, checks that the release notes for `X.Y.Z` exist exactly once, and
  removes the existing generated section from `CHANGELOG.md` immediately before
  `@semantic-release/changelog` writes the identical section back. This is required because the
  installed `@semantic-release/changelog` prepends unconditionally and is not idempotent on its
  own;
- `@semantic-release/git` then finds no modified files and does not create a second release
  commit; semantic-release creates and pushes the tag on the existing release commit;
- the guard restores the original changelog if a later step fails, so a rejected run leaves no
  partial working-tree change.

- **Re-run the failed publication job** after an interruption between the release commit and
  the tag. Do not run a manual publish: `workflow_dispatch` is intentionally dry-run only.
- **Tag pushed but the GitHub Release is missing** (for example a transient GitHub API error):
  the tag is already the release contract. Do not move or delete it. Create the missing GitHub
  Release for the tag from the generated changelog section:

  ```sh
  gh release create vX.Y.Z --title vX.Y.Z --notes-file <(sed -n ... CHANGELOG.md)
  ```

  The workflow does not accept an already-tagged release as recovery.
- **`main` moved while the release was waiting:** the resolver/verifier ends without a tag or
  release; the next push to `main` computes the version from the commits since the previous
  tag.
- **A tag must not be rewritten:** published tags and JitPack artifacts are immutable for
  consumers. Fix forward with a new patch/minor/major release.

## JitPack build logs, retries and diagnosis

JitPack builds on demand when a consumer first resolves a tag:

- Build page: `https://jitpack.io/#gazon1/kmpworkmanager/<tag>`
- Build log: `https://jitpack.io/com/github/gazon1/kmpworkmanager/<tag>/build.log`
- Module metadata: `https://jitpack.io/com/github/gazon1/kmpworkmanager/<tag>/<module>/<tag>/<module>-<tag>.module`
- API build status: `https://jitpack.io/api/builds/com.github.gazon1.kmpworkmanager/<tag>`

If a build fails, open the build log first. The common failures and their fixes:

| Log symptom | Cause | Fix |
|---|---|---|
| A module's publish task fails, `publishToMavenLocal` missing artifacts | Gradle build error, Android SDK not accepted, missing dependency | Fix the build on `main` and publish a new tag. For a transient infrastructure failure use **Rebuild** on the JitPack build page (or trigger again by resolving the tag with `--refresh-dependencies`). |
| `Android SDK` / platform not found | JitPack image changed its SDK provisioning | Inspect the SDK lines in the log; if needed add `jitpack.yml` with the required `jdk` and install override while preserving the `publishToMavenLocal` step. |
| Gradle cache corruption / stale metadata | stale JitPack cache | Use **Clean Gradle cache** / **Rebuild** on JitPack (see JitPack troubleshooting docs). |
| Consumer cannot resolve a transitive module | tag/version mismatch or wrong group | Verify the coordinate is `com.github.gazon1.kmpworkmanager:<module>:<tag>` and that the POM/module metadata in the JitPack URL above carries the rewritten group. |

A retry of the same tag is safe for diagnosis; never replace a released tag with different
content. If a published artifact is wrong, cut a new version. The consumer verification script
uses 300000 ms Gradle HTTP connection/socket timeouts so the first on-demand JitPack build of a
tag has time to finish; a transient failure is handled with **Rebuild** on the build page.

## Verifying a clean external consumer

The verification must not use Maven Local, the local staging repository, a composite build or
a checkout of this repository. It is a separate Gradle build that declares only the JitPack
repository for `com.github.gazon1.kmpworkmanager` and covers all ten documented coordinates:

```sh
# JVM consumer: main + test sources compile; compile/runtime and test compile/runtime
# classpaths are resolved; the conformance-suite probe runs.
# Android consumer: main + unit-test sources compile; debug compile/runtime and unit-test
# compile/runtime classpaths are resolved; the test probe runs.
# KSP consumer: samples/ksp-consumer runs real KSP processing on JVM and Android with the
# published kmpworker-annotations and kmpworker-ksp artifacts.
JITPACK_VERSION=<tag> scripts/test-jitpack-consumer.sh
```

`samples/jitpack-consumer` is the standalone Gradle build for the facade, Core, JVM backend,
durable backend, Room scheduler engine, HTTP workers, annotations and both test artifacts. It verifies the requested
version is used by every resolved `com.github.gazon1.kmpworkmanager` module, checks the
expected JVM jars / Android AARs, rejects Android artifacts on JVM classpaths and checks
transitive dependencies. The Android unit-test configurations are resolved through an
artifact view that excludes the consumer's own project component, so the published test
dependencies are actually resolved on both compile and runtime classpaths.

The KSP part reuses the existing [`samples/ksp-consumer`](../samples/ksp-consumer) unchanged
except for parameterized `backendGroup` / `backendRepository` properties. The existing
`scripts/test-ksp-consumer.sh` still uses it with the default `dev.brewkits` group and local
staging repository, so the local-staging check remains independent.

The verified module matrix and variant selection for the pre-tag commit were recorded from
the JitPack build of `3d14579`
(<https://jitpack.io/com/github/gazon1/kmpworkmanager/3d14579/build.log>): the nine root
coordinates documented at that time were downloaded, the JVM consumer resolved `kmpworkmanager-core-jvm`,
`kmpworkmanager-jvm-jvm`, `kmpworkmanager-jvm-durable`, `kmpworkmanager-http-jvm`,
`kmpworker-annotations-jvm`, `kmpworkmanager-testing` and `kmpworker-testing-jvm`, the
Android consumer resolved `kmpworkmanager-android`, `kmpworkmanager-http-android`,
`kmpworkmanager-core-jvm`, `kmpworker-annotations-android`, `kmpworkmanager-testing` and
`kmpworker-testing-android` (including the Android unit-test compile/runtime classpaths), and
the KSP consumer generated and ran the JVM and Android factories from `kmpworker-ksp` +
`kmpworker-annotations`. Re-run the same verification against the first semantic-release
`vX.Y.Z` tag after it is published; the tag is the immutable consumer contract.
