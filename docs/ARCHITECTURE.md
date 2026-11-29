# Architecture and data flow

This document is for maintainers. User-facing subscription explanations and operational caveats are in the [README](../README.md).

## Pipeline boundaries

### Candidate pipeline

The backend candidate workflow gathers and filters source subscriptions, deduplicates proxy configurations, and publishes the candidate snapshot and manifest under the data branch. The Android client downloads that immutable candidate snapshot and verifies its binding to the manifest. Candidate generation does not mean a node has passed phone testing.

### Phone pipeline

The phone-side probe consumes a candidate snapshot, tests nodes from the phone's network, and produces a complete receipt plus the exact candidate/manifest sidecars. The client uploads that bundle and verifies the remote copy. The backend receipt-finalization workflow is responsible for turning accepted phone results into the final subscription artifacts.

Keep these boundaries explicit:
- Candidate YAML is test input; final subscriptions are output from accepted phone results.
- The probe engine does not choose backend repository/branch or upload credentials.
- Upload acknowledgement is not remote processing confirmation.
- Do not advance the candidate cursor or discard local receipt data on a partial run, failed upload, or unverified remote write.

## Receipt idempotency

Receipt upload and processing must be retry-safe:
1. Bind a receipt to the immutable candidate commit and exact candidate YAML/manifest bytes.
2. Require one result for every manifest `node_id`, with no duplicates or unknown IDs.
3. Treat a receipt identity/content hash as the idempotency key; retries of the same bundle must not create duplicate lifecycle events or advance state twice.
4. After upload, fetch the remote receipt and sidecars and compare their exact expected hashes before recording remote confirmation.
5. On network loss or verification failure, preserve the local bundle and retry the same receipt. Do not rerun probing merely because upload confirmation was lost.
6. Keep local cleanup behind durable remote-proof verification; a successful push exit code alone is insufficient.

`node_id` is the backend-generated SHA-256 identity of a proxy configuration, not a phone/device fingerprint.

## Lifecycle statistics

Lifecycle tracking is based on nodes included in a successfully generated and published final subscription—not candidate pool entries, probe attempts, or every receipt row. A node's identity excludes its mutable display name, so renaming a node does not reset its first-seen timestamp. `first_seen_at` means first observed by the deployed tracker in a final publication; it is not reconstructed historical age.

When changing statistics, document whether the unit is a unique node, a receipt result, a candidate, or a final published entry. Avoid counting retries or duplicate receipts as new observations.

## Local development and tests

Requirements: JDK 17 and Android SDK/NDK versions configured by the Gradle project. The project currently targets Android SDK 35 and NDK 27.2.12479018; CI is the reference for the complete toolchain.

From the repository root:

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

On Windows, use `gradlew.bat` instead. To run a specific local JVM test class:

```sh
./gradlew testDebugUnitTest --tests 'com.ccvvv.autosubhubclient.*'
```

Review CI results as well as local tests. Unit tests and successful APK packaging do not establish device-level compatibility; record real-device checks separately in the README's verification table. Do not claim a runtime, background-recovery, or upload scenario was verified unless it was actually exercised.
