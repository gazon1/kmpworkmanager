# ADR-002 — Core-owned calendar recurrence contract

- Status: Accepted, SPI major 1 (unchanged, additive only)
- Date: 2026-12-23
- Issue: [#9](https://github.com/gazon1/kmpworkmanager/issues/9)
- Builds on: [ADR-001](2026-12-23-platform-backend-spi.md)

## Context

A recurring task can be expressed in two ways, and only one of them is an interval:

- `Periodic(24h)` means "every 24 hours from the moment the task was armed". Armed at 09:00 it
  runs at 09:00, forever, and the boundary drifts across a daylight-saving change.
- "Every day at 03:00" names a wall-clock time. It is the intention of a reminder, of a nightly
  maintenance job, of a weekly report - and no fixed interval expresses it.

The Sing scheduler already implements this: a daily and a weekly rule plus the pure arithmetic
that turns a rule into the next boundary. That implementation was ported into the JVM backend of
PR #37 as a second, private copy of the calendar math. Two copies of the same arithmetic drift
apart, and the copy inside a backend cannot be reused by the Android backend, by a future iOS
backend or by a consumer that wants to compute the boundary itself.

[ADR-001](2026-12-23-platform-backend-spi.md) settled the division of labour: Core owns portable
contracts, a backend owns OS registration, wakeups, retries and persistence. It also listed
calendar recurrence as separate work, and it did not define a recurrence contract - so the
contract had to be decided before the arithmetic could be moved.

## Decision

### Core owns the calendar arithmetic

`:kmpworker-core` gains three declarations, all platform-neutral and all in `commonMain`:

- `RecurrenceRule` - `Daily(hour, minute)` and `Weekly(dayOfWeek, hour, minute)`. The hour and
  the minute are validated when the rule is built: an impossible boundary is rejected at the
  public boundary instead of becoming a task that never runs.
- `RecurrenceCalculator` - the pure calculation: `nextOccurrence`, `nextOccurrenceInstant`,
  `delayUntil` and `localTimeToInstant`.
- `BackendRecurrenceRequest` - the request a backend takes for a recurring task: id, rule, zone,
  worker, input, constraints, tags, deadline and the policy for an already registered id.

The calculation is pure in the strict sense: the current time and the time zone are explicit
parameters, and nothing inside reads the system clock or the system default zone. The same input
produces the same output on every platform, which is what makes the rules below testable
without a wall clock.

### The SPI trigger set does not change

`TaskTrigger` keeps its five variants. No `TaskTrigger.Daily` and no `TaskTrigger.Weekly` are
added: the trigger contract describes *when a platform should run a task*, and a wall-clock
recurrence is a different intention that the SPI v1 trigger set cannot express without changing
the meaning of the existing variants. The SPI major stays 1, and every existing declaration keeps
its shape.

A backend that supports calendar recurrence therefore takes a `BackendRecurrenceRequest`
instead of a `BackendTaskRequest`. The JVM backend exposes it as `enqueueRecurrence`; when the SPI
grows trigger variants, that method maps onto them and the Core calculation stays where it is.

`BackendCapability` gains one constant, `CALENDAR_RECURRENCE`. The addition is additive: the
enum keeps its existing constants and their meaning, and a backend declares the capability only
if it really implements the recurrence.

### The calendar rules

- **Strictly after.** The next occurrence is always after the given instant, never equal to it.
  A boundary that was just reached is the next one, otherwise the loop around it spins.
- **Wall clock, not elapsed time.** The arithmetic compares local date-times, so a day that is 23
  or 25 hours long still has exactly one 03:00.
- **A skipped local time fires after the gap.** When a spring-forward transition removes the
  target time - Europe/Berlin jumps from 02:00 to 03:00 on 2026-03-29, so the local times
  between 02:00 and 03:00 do not exist that day - the occurrence fires at the first instant after
  the gap. The wall-clock time is shifted forward by the length of the gap, so a daily 02:30 task
  runs at 03:30 local that day: late, but it runs.
- **A repeated local time fires at the first of the two instants.** When a fall-back transition
  repeats the target time - Europe/Berlin repeats 02:00 to 03:00 on 2026-10-25 - the occurrence
  fires at the earlier of the two instants, so it runs at the first pass of that wall-clock time.
- **A boundary that already passed is not returned as a past instant.** The comparison happens on
  instants, so the ambiguous hour of a fall-back day cannot produce an instant in the past.
- **Missed occurrences are not replayed.** The next occurrence is derived from *now*, so a
  machine that was asleep for three days runs the task once at the next boundary. Replaying the
  missed ones would turn a weekend into a burst of work. The timer that was already pending may
  still fire late - it cannot be moved back - but it fires once, and the occurrence after that
  run is derived from the clock of that moment.
- **The zone is explicit.** A wall-clock time without a zone is not a time. The zone travels with
  the request; a consumer that wants the schedule to follow another zone re-arms the task with
  that zone rather than relying on the host's default.
- **Calendar recurrence is not `Periodic(24h)`.** The two are different intentions and stay
  separate.

### The backend owns the timer lifecycle

A backend realises a recurrence as a one-shot plus a successor: it asks Core when the next
occurrence is, waits for it, runs the worker, and asks again afterwards. The successor is
computed *after* the run, so the next occurrence is not lost while the task is still running, and
it is computed from the current time, so the boundary stays on the wall clock and a long gap
produces one run instead of a catch-up burst. The `KEEP` policy keeps the existing loop and its
boundary; `REPLACE` invalidates the old generation and arms a new one.

The timer is an ordinary coroutine timer: it measures elapsed time, and it is not re-checked
against the wall clock before the worker starts. A machine whose clock jumped forward while the
timer was pending therefore sees one late run - never a burst of the boundaries it passed, and
never a lost occurrence afterwards.

Core's calculation never enqueues, persists, retries, starts a worker or manages a lifecycle.

## Consequences

- The JVM backend consumes the Core helper instead of carrying a second copy of the arithmetic;
  the copy it had is gone.
- The Android backend and the iOS behaviour are unchanged. Adopting the contract there is a
  separate, separately reviewed change.
- A consumer of `dev.brewkits:kmpworkmanager-core` sees `kotlinx-datetime` types in the
  recurrence API. The dependency is platform-neutral and declared as `api`, because the types
  appear in the public signatures.
- The SPI major version is untouched: the additions are new declarations and one new enum
  constant.

## Verification

- The migrated arithmetic cases - before/equal/after a boundary, weekday rollover, month and year
  rollover, leap day - run in `:kmpworker-core` against fixed dates and zones.
- The daylight-saving cases run against `Europe/Berlin`: the skipped hour of the spring-forward
  transition and the repeated hour of the fall-back transition, in both directions.
- The orchestration layer - the JVM backend - proves that the successor is re-derived after a
  run, that a long gap produces one run and not a burst, that a wall clock that jumps forward
  independently of the timer produces no catch-up burst, that `KEEP` keeps the boundary and that
  a cancellation stops the recurrence.

## Versioning

Additive. `BACKEND_SPI_MAJOR` stays 1. `TaskTrigger`, `BackendTaskRequest`,
`BackendChainRequest` and `PlatformBackend` keep their existing shape; the new declarations are
additions to Core.
