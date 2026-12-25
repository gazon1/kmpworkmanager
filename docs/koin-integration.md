# Koin integration (optional)

Koin is **not** a dependency of KMP WorkManager. It lives in its own artifact,
`dev.brewkits:kmpworkmanager-koin`, and an application pulls it in only when it wants it.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-koin:4.0.0")
}
```

Core (`kmpworkmanager-core`), the Android facade (`kmpworkmanager`) and the JVM backend
(`kmpworkmanager-jvm`) never depend on Koin - an application without a DI container keeps
working exactly as before. The publication check `verifyKoinPublication` fails the build
if a Koin dependency ever appears in another artifact.

---

## Setup

Register the workers as **named** Koin definitions and hand the Koin instance to the
factory:

```kotlin
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.koin.koinWorkerFactory
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module

val koin = koinApplication {
    modules(
        module {
            factory<Worker>(named("sync")) { SyncWorker(get()) }
            factory<Worker>(named("upload")) { UploadWorker(get(), get()) }
        }
    )
}.koin

val runtime = BackendRuntime.create(
    backend = backend,
    workerFactory = koinWorkerFactory(koin),
)
```

The worker key of a request is the named key of the definition:

```kotlin
runtime.operations.enqueue(
    BackendTaskRequest(
        id = "sync-now",
        trigger = TaskTrigger.OneTime(),
        workerKey = "sync",       // <- the named key of the Koin definition
    )
)
```

### Why a named key and not a class name

The key is a string the application chooses. It is not a JVM or Android class name, which a
minifier may rewrite: a worker definition that survives shrinking is a worker definition that
still resolves in a release build. A class name can still be the key - it is just a string
like any other - but nothing in the resolution depends on it being one.

---

## The contract

| Question | Answer |
| --- | --- |
| How is a worker found? | The `Worker` definition with the named key equal to the worker key. |
| What if there is no such definition? | `null` - exactly like any other `WorkerFactory` that does not handle the key. The backend reports the standard failure `"Worker not registered: <key>"`. |
| Who decides the scope? | Koin. A `factory { }` definition produces a new worker per execution - the safe default, because two concurrent executions never share a worker. A `single { }` definition hands the same instance to every execution, which is an explicit choice of the application. |
| Does the factory close the worker? | No. The worker lifecycle belongs to the runtime that created it. |
| Does the factory close the Koin instance? | No. The Koin instance belongs to the application; closing a runtime leaves it untouched. |
| Does it use a global container? | No. The Koin instance is passed in. Two applications - or two runtimes in one process - can use two Koin instances and resolve their own definitions. |
| How are the dependencies injected? | By Koin, in the definition itself: `factory<Worker>(named("sync")) { SyncWorker(get()) }`. |

---

## A custom resolution rule

The default is a named `Worker` definition. An application that needs another rule - a
qualifier, a type, a map of keys - passes its own resolver:

```kotlin
val factory = koinWorkerFactory(koin) { workerKey ->
    when (workerKey) {
        "sync" -> koin.getOrNull<Worker>(Worker::class, named("sync-definition"))
        else -> null
    }
}
```

The resolver is called for every execution, so it decides the scope of the worker as well:
return a fresh instance per call, or the shared one on purpose.

---

## Android

The same adapter works on Android: the Android backend resolves its workers through the
same `WorkerFactory` SPI. An application that already has an `AndroidWorkerFactory` keeps
using it - the Koin adapter is an alternative, not a replacement.

```kotlin
KmpWorkManager.initialize(
    context = this,
    workerFactory = koinWorkerFactory(koin),
)
```

---

## Tests

The module ships its own tests: a worker is resolved with its dependencies injected, two
keys resolve their own definitions, a missing definition produces the standard registration
failure, two Koin instances stay isolated, concurrent resolutions of a `factory` definition
do not share an instance, and closing a runtime leaves the application-owned Koin instance
alone.

```sh
./gradlew :kmpworker-koin:jvmTest
```
