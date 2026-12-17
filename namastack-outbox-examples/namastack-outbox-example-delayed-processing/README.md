# Delayed outbox processing

This Spring Boot example requests temporary previews for two pull requests. It uses JDBC
and an in-memory H2 database. The handlers log the calls they would make to a preview
service and an email provider. You can run it without Docker or external services.

## Run the demo

From the repository root, install the current outbox snapshot and start the example.

```shell
./gradlew publishToMavenLocal -x test
cd namastack-outbox-examples/namastack-outbox-example-delayed-processing
./gradlew bootRun
```

Watch the logs for about ten seconds, then press Ctrl+C. A typical run looks like this.

```text
Created preview pr-42
Created preview pr-43
Deleted preview pr-43
Sent expiry notice for pr-43 to bob@example.com
Deleted preview pr-42
Sent expiry notice for pr-42 to alice@example.com
```

The two creates can happen in either order. The second preview expires after three seconds
and the first after eight. Each preview has its own key, so `pr-43` can finish while `pr-42`
is still waiting.

## Why the notice waits

[PreviewService.request](src/main/kotlin/io/namastack/demo/preview/PreviewService.kt) inserts
the preview request into H2 and schedules three records in the same transaction.

```kotlin
outbox.schedule(CreatePreview(previewId), key = previewId)
outbox.schedule(DeletePreview(previewId), key = previewId, notBefore = expiresAt)
outbox.schedule(SendExpiryNotice(previewId, ownerEmail), key = previewId)
```

Only the deletion has a `notBefore` time. With the default `stop-on-first-failure=true`,
records sharing a key are processed in order. The notice therefore waits for the deletion
to succeed, even though it has no delay of its own.

`notBefore` sets the earliest time for the first attempt. The outbox rounds future timestamps
up to the next whole second and the demo polls every 200 ms. Busy workers or retries can
delay processing further. The expiry here is measured from the request. If the preview
needs a full lifetime after creation, schedule deletion once the remote creation succeeds.

## Try a different ordering policy

Run the same example with strict ordering disabled.

```shell
./gradlew bootRun --args='--namastack.outbox.processing.stop-on-first-failure=false'
```

The poller can now skip the delayed deletion and send the notice while the preview is
still active. The deletion still respects `notBefore`. Use the default policy for this
workflow because the notice depends on successful deletion.

## Test

Run `./gradlew test` in the example directory. The [smoke test](src/test/kotlin/io/namastack/demo/ExampleSmokeTest.kt)
advances a test clock and polls at zero, three and eight seconds to verify both timelines.
