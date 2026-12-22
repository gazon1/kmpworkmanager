# External backend sample

This independent Gradle build demonstrates an injected `PlatformBackend` using the
published Core artifact. Its source is entirely in `commonMain`, with no friend
modules, project dependency, platform imports or DI framework. The inline backend
is a compile-only example for zero-delay one-time tasks.

From the repository root, publish a local verification version and compile the consumer.

```sh
./gradlew :kmpworker:publishAndroidReleasePublicationToMavenCentralLocalRepository \
  :kmpworker:publishKotlinMultiplatformPublicationToMavenCentralLocalRepository \
  -PVERSION_NAME=0.0.0-spi-local
./gradlew -p samples/external-backend compileDebugKotlinAndroid
```

On macOS, `publishAllPublicationsToMavenCentralLocalRepository` and
`compileKotlinIosSimulatorArm64` also verify the iOS consumer. The sample resolves
Core exclusively from the local publication repository. Set `-PcoreVersion` and
`-PcoreRepository` to use a different local publication.
