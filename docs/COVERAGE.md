# Test coverage — what is measured, and what is not

**Historical measurements:** 2026-09-10 · **Core reporting boundary:** 2026-12-23

This document exists to answer one question honestly: *how much of this library is covered
by automated tests, and how much of that is actually measured rather than asserted?*

---

## Current coverage after the Core extraction

The existing 70% line-coverage gate in `:kmpworker` aggregates the Android facade
and `:kmpworker-core`, including the moved runtime's JVM tests. Core also has a
standalone coverage report. The HTTP module retains its existing 74% gate.
Measured on 2026-12-23, aggregate Core/facade line coverage is 78.7%, Core's
standalone coverage is 74.5% and HTTP coverage is 77.5%.

```bash
./gradlew :kmpworker-core:koverHtmlReport :kmpworker:koverHtmlReport :kmpworker:koverVerify
```

CI uploads both reports alongside the HTTP report.

The JVM backend module `:kmpworker-jvm` (added for [#8](https://github.com/gazon1/kmpworkmanager/issues/8))
ships 44 JVM tests - the ported Sing scheduler suite plus the SPI conformance tests - and is
measured by its own Kover report. It has no coverage floor yet; the other modules' floors stay
where they are until the backend's own baseline is taken.

## Historical summary before the Core extraction

| Area | Tests | Line coverage | How it is measured |
|---|---:|---|---|
| `kmpworker` — JVM/Android side | 253 | 74.3% measured, **≥ 70%** (CI-enforced floor) | Kover |
| `kmpworker-http` | 105 | 77.5% measured, **≥ 74%** (CI-enforced floor) | Kover |
| `kmpworker` — `commonMain` | 485 | included in the Kover figures above | Kover, via the JVM/Android target |
| `kmpworker-ksp` | 29 | not measured | — |
| `kmpworker-testing-android` | 8 | not measured | — |

The floors are declared in each module's `build.gradle.kts` (`kover { reports { verify { rule
{ minBound(...) } } } }`) and enforced by `koverVerify`, which runs as part of `./gradlew
check`. They are floors, not current values, and the measured figures above were taken on
2026-09-10 — run the report to see where coverage stands today. The `kmpworker` floor moved
from 62% to 70% in v3.5.0 after new tests took the measured figure from 69.4% to 74.3%; a
floor left far below the real number stops being a ratchet and silently permits regressions.

```bash
./gradlew :kmpworker:koverHtmlReport :kmpworker-http:koverHtmlReport
# open kmpworker/build/reports/kover/html/index.html
```

CI publishes the same HTML as a downloadable artifact on every push to `main`
(`.github/workflows/coverage.yml`).

---

## The retired iOS half

The iOS source set was removed in 4.0.0. Until then it was the part of the library
Kover could not measure: Kover instruments JVM bytecode, and `iosMain` never became
JVM bytecode, so the queue, chain executor, file storage and BGTask integration carried
**no line-coverage number at all** - only a test count.

With iOS removed, every published source set is JVM- or Android-based, and Kover measures
all of them. The historical table above keeps the old numbers for the record; the current
figures are in the reports themselves.

---

## History of this document

Everything above replaces a version of this file that overstated the position, in ways worth
recording so they are not reintroduced:

| Prior claim | Reality |
|---|---|
| "Enabled `-Xbinary-test-coverage` for deep native analysis" | The flag appears in no build file in the repository, and never has |
| "iOS Logic: ~65.0% line, 100% branch — verified via binary instrumentation" | `IosBranchCoverageTest.kt` is an ordinary test class, not instrumentation; these numbers had no measurement behind them |
| Kover floors of "60%" and "70%" | The declared floors are 62% and 74% |
| "`TaskTrigger` — 100% — all trigger types (Periodic, OneTime, Windowed) covered" | Its own list omitted `Exact` and `ContentUri`, so the parenthetical and the percentage disagreed |
| "**KMP WorkManager v2.4.3** is certified as **Gold Master**" | Self-certification against no external standard |

The numbers in the old document were recorded at v2.4.3 and carried a warning that they could
not be reproduced. Numbers that cannot be reproduced should not be published at all — hence
this rewrite.
