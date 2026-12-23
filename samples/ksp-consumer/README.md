# KSP consumer sample

A **standalone** Gradle build (it is not part of the root build) that consumes the
*published* artifacts and proves that the KSP processor still generates working worker
factories for both supported targets:

| Module             | Target  | Generated class                    |
|--------------------|---------|------------------------------------|
| `consumer-jvm`     | JVM     | `WorkerFactoryGenerated`            |
| `consumer-android` | Android | `AndroidWorkerFactoryGenerated`     |

Both test sources reference the generated classes directly, so the build fails if KSP
does not run, if the generated package changes, or if the published KSP artifact is
incompatible with the consumer's Kotlin version.

## Running it

From the repository root:

```bash
scripts/test-ksp-consumer.sh
```

The script publishes `kmpworker-core`, `kmpworker-annotations`, `kmpworker-ksp` and the
Android facade (`kmpworker`) into `build/maven-central-staging`, then builds and tests this
sample against that staged repository. Nothing is downloaded from Maven Central for the
`dev.brewkits` group.

To point the sample at an already-published version instead:

```bash
./gradlew -p samples/ksp-consumer :consumer-jvm:test :consumer-android:test \
  -PbackendVersion=4.0.0 -PbackendRepository=https://repo1.maven.org/maven2
```
