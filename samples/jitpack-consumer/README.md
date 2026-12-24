# JitPack consumer sample

A standalone Gradle build that resolves the published KMP Work Manager coordinates from
[JitPack](https://jitpack.io/) - no local staging repository, Maven Local, project dependency
or checkout of this repository. It compiles one representative JVM source set and one
representative Android library source set, and prints the resolved classpath artifacts so the
Gradle Module Metadata variant selection and transitive dependencies are visible.

Run it from the repository root against an immutable tag (or a commit for pre-release checks):

```sh
JITPACK_VERSION=vX.Y.Z scripts/test-jitpack-consumer.sh
```

Replace `vX.Y.Z` with an existing immutable release tag.

The same build can be copied out of the repository into any directory; it only needs the
JitPack repository and the `jitpackVersion` Gradle property.
