# CI and required status checks

The continuous integration of this repository lives in
[`.github/workflows/build.yml`](../.github/workflows/build.yml). This page lists the checks it
produces, the ones branch protection requires, and how the local verification commands map to
them.

## When the workflow runs

| Trigger | Branches | Path filter |
|---|---|---|
| `pull_request` | `main` | **none** - every pull request runs the whole matrix. |
| `push` | `main` | documentation only (`**/*.md`, `docs/**`, `LICENSE`, `NOTICE`, `.gitignore`, `.gitattributes`, `.mailmap`). |
| `workflow_dispatch` | any | none. |

The pull request trigger deliberately has **no** path filter: a filtered pull request would never
report the required status checks, and an unreported required check blocks the merge forever.
The expensive matrix is therefore skipped only for pushes to `main`, where no merge is waiting
for a green check. Build logic (`build-logic/**`), Gradle scripts (`*.gradle.kts`), the version
catalogue (`gradle/**`), the API dumps (`api/*.api`), the scripts (`scripts/**`), the workflows
(`.github/workflows/**`) and every shared source file are never filtered out.

Superseded runs of the same pull request are cancelled; the concurrency group is keyed by the
ref, which for a pull request is its own merge ref, so one pull request never cancels the
checks of another.

## The checks

| Check name (as it appears in the GitHub UI) | Job | What it proves |
|---|---|---|
| `Common + KSP unit tests` | `common-tests` | Core, facade, HTTP, testing, JVM backend, durable JVM backend and conformance-suite checks plus the KSP processor tests. The durable backend job includes the crash tests, which kill a real child JVM on Linux. |
| `HTTP JVM tests` | `http-jvm-tests` | The HTTP module on the plain JVM (OkHttp) engine: streaming, cancellation, timeouts, TLS mapping and partial-file cleanup. |
| `KSP consumer compilation` | `ksp-consumer` | A standalone consumer compiles against the staged KSP processor and the generated worker factories resolve. |
| `Compose Desktop build` | `compose-desktop` | The Compose demo still compiles for the JVM Desktop target. |
| `Platform dependency boundary` | `platform-boundary` | No Apple / Kotlin-Native dependency leaks into the supported Android + JVM artifacts (Core, facade, HTTP, JVM backend, durable JVM backend, Koin integration, test doubles, conformance suite). |
| `Published Core backend sample and conformance suite` | `external-backend` | The standalone consumer of #11 resolves the **staged** Core and testing artifacts and runs its own tests plus the published conformance suite - with `ANDROID_HOME` and `ANDROID_SDK_ROOT` unset. |
| `Published JVM backend sample` | `jvm-backend` | The standalone JVM backend consumer of the staged publication. |
| `Published durable JVM backend sample` | `jvm-durable-backend` | The standalone consumer of the durable Room-backed backend resolves the **staged** durable artifact and the **staged** conformance suite from Maven and runs the shared suite against the published backend. |
| `Published Android Room durable consumer` | `common-tests` step (`scripts/test-room-durable-android-consumer.sh`) | The standalone Android consumer resolves the **staged** `kmpworkmanager-room-durable` Android artifact and proves persistence across a consumer restart on the Android runtime (Robolectric + AndroidSQLiteDriver). |
| `db-scheduler spike` | `db-scheduler-spike` | The spike that evaluates the db-scheduler as the substrate of the persistent JVM scheduler. |
| `Static analysis (detekt + binary compatibility)` | `static-analysis` | detekt and the binary-compatibility validator for every published module, plus the Android facade publication boundary check. |
| `Publication verification (staged metadata)` | `publication-verification` | Every published artifact is staged and checked: coordinates, variants, Gradle module metadata and the dependency boundary. A missing artifact fails the job. |
| `Release automation policy` | `release-policy` | The semantic-release toolchain, commit analysis rules, version-sync plugin, notes limit and changelog decision are tested from the committed lockfile. Also lints the PR commit range against `origin/main` and (on pull requests only) the PR title with the installed commitlint configuration; the checkout fetches full history. |
| `Semantic release` | `release` | Runs only on a push to `main` after `PR gate (all checks)` succeeds. semantic-release decides the version, updates `VERSION_NAME`/README/`CHANGELOG.md`, pushes the release commit and the immutable `vX.Y.Z` tag, publishes the GitHub Release, and verifies the tag from the clean JitPack consumer sample (all nine coordinates, JVM/Android test classpaths and KSP on both targets). A manual dispatch of `semantic-release.yml` is a dry run. |
| `Android unit tests` | `android-unit-tests` | The Android facade and the HTTP module in their debug and release unit-test (Robolectric) variants. |
| `Android instrumented (API 28)` ... `Android instrumented (API 35)` | `android-instrumented-tests` | The instrumented tests of the facade and of the demo app on the supported API levels (28, 30, 33, 35) on the Linux emulator with KVM. |
| `Android instrumented tests (all API levels)` | `android-instrumented-gate` | A **stable** aggregate over the emulator matrix - it succeeds only when every API level passed. |
| `Demo app builds` | `demo-builds` | The Android demo application still assembles. |
| `PR gate (all checks)` | `pr-gate` | A **stable** aggregate: it checks its own dependencies and then asks the Actions API for **every** job of the run and waits for the ones that are still running. It fails when a job failed, was cancelled or was skipped. |

## The required checks

Branch protection on `main` requires these stable check names:

```
PR gate (all checks)
```

The dynamic names of the emulator matrix (`Android instrumented (API 28)` ...) are deliberately
**not** required: a matrix changes its names whenever the supported API levels change, and a
required check that no longer exists blocks every pull request. The stable aggregate
`Android instrumented tests (all API levels)` covers the matrix instead.

## What was configured, and what was not

- **Configured and verified:** the `main` branch requires the status check `PR gate (all checks)`.
  The configuration was read from the GitHub API (2026-12-24): the required context of `main` is
  exactly `PR gate (all checks)`. Verify it again with:

  ```sh
  gh api repos/gazon1/kmpworkmanager/branches/main/protection
  ```

  The name of the check is part of the contract: renaming the `pr-gate` job in the workflow
  without updating the branch protection blocks every pull request, because the required context
  no longer exists.

- **Not configured on purpose:** required pull request reviews, the dismissal of stale reviews
  and the conversation-resolution requirement. Those are repository-owner decisions and are not
  part of the CI change.

- **Not configured:** the durable JVM jobs of #42-#45. They are added when the durable backend
  and its conformance contract exist - a job that claims a persistence guarantee the code does
  not implement is worse than no job.

## Local equivalents

```sh
./gradlew :kmpworker-core:check :kmpworker:check :kmpworker-http:check \
    :kmpworker-testing-android:check :kmpworker-testing:check :kmpworker-jvm:check \
    -x :kmpworker:connectedAndroidTest -x :kmpworker-http:connectedAndroidTest
./gradlew :kmpworker-ksp:test
./gradlew :spikes:db-scheduler-spike:test
./gradlew :kmpworker-http:jvmTest
./gradlew verifySupportedPlatforms
npm ci
npm run lint:commits
scripts/test-release-policy.sh
./gradlew :kmpworker-core:detekt :kmpworker:detekt :kmpworker-http:detekt :kmpworker-ksp:detekt \
    :kmpworker-annotations:detekt :kmpworker-testing-android:detekt \
    :kmpworker-testing:detekt :kmpworker-jvm:detekt
./gradlew :kmpworker-core:apiCheck :kmpworker:apiCheck :kmpworker-http:apiCheck \
    :kmpworker-annotations:apiCheck :kmpworker-testing-android:apiCheck \
    :kmpworker-testing:apiCheck :kmpworker-jvm:apiCheck
./gradlew verifyMavenStaging
env -u ANDROID_HOME -u ANDROID_SDK_ROOT scripts/test-core-consumer.sh
env -u ANDROID_HOME -u ANDROID_SDK_ROOT scripts/test-jvm-backend-consumer.sh
JITPACK_VERSION=<tag> scripts/test-jitpack-consumer.sh
```

The Android jobs need the Android SDK and an emulator; they are the only jobs that cannot be
reproduced on a plain Linux/JDK 17 machine.
