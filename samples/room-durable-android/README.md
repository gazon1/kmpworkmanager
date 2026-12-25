# Room durable backend — Android consumer sample

A standalone Android library project that consumes the **published**
`dev.brewkits:kmpworkmanager-room-durable` Android artifact from the local Maven staging
directory (`-PbackendRepository`, default `../../build/maven-central-staging`) together with
the published Core/SPI transitively.

Run from the repository root:

```sh
scripts/test-room-durable-android-consumer.sh
```

The script publishes Core and the Room scheduler engine, then runs the sample's Robolectric
unit tests against the published Android artifact.

What it proves:

- The published Android artifact creates and migrates its scheduler-owned tables in the
  **consumer's own RoomDatabase** (`ConsumerDatabase`, Android `AndroidSQLiteDriver`).
- A pending registration committed before the consumer closes the runtime and the database is
  executed after the database file is reopened by a new consumer runtime.
- The published artifact declares the capabilities it implements (`PERSISTENT_SCHEDULE`,
  `FOLLOW_UP_SCHEDULING`) through the SPI.
