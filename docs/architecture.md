# Architecture

## Product boundary

The Android client is the phone-side tester and receipt uploader. AutoSubHub remains authoritative for candidate generation, receipt validation and final subscription publication. The Android app does not import or build the backend repository.

## Runtime architecture

```text
Android UI
  └─ NewApp task coordinator
       ├─ Candidate snapshot / manifest validator
       ├─ PhoneProbeEngine
       │    ├─ Global TCP preflight
       │    ├─ Batch config builder
       │    ├─ One sing-box ARM64 process per runtime batch
       │    │    ├─ worker 0: mixed inbound + selector 0
       │    │    ├─ worker 1: mixed inbound + selector 1
       │    │    └─ ...
       │    ├─ application checks
       │    ├─ streaming checks
       │    ├─ official sing-box Network Quality final gate
       │    └─ receipt + batch checkpoints
       ├─ GitHub read-only candidate adapter
       └─ SSH receipt uploader / remote verification
```

Mihomo is not used by the production Android runtime. The app bundles the official sing-box v1.14.11 Android ARM64 executable and starts it as a child process. The process owns the whole current runtime batch; it is not restarted for each node.

## Candidate snapshot lifecycle

1. Validate the configured repository and data branch.
2. Resolve the latest candidate snapshot and immutable commit.
3. Download the YAML and manifest.
4. Verify YAML SHA-256, manifest schema, node identities and candidate count.
5. Keep the candidate snapshot immutable for the complete task.
6. Use the manifest node IDs as the receipt identity; raw proxy names are only conversion and runtime keys.

## Global probe stages

The outer scheduler processes the complete manifest in 1,000-node batches while preserving one global stage order:

1. Finish TCP preflight for every candidate before starting any sing-box runtime batch.
2. For TCP survivors, create a sing-box batch config containing only successfully convertible nodes.
3. Start one sing-box process for that batch. Each worker has its own mixed inbound and selector. Every selector can choose any supported node in the batch.
4. Run application checks through the selected worker listener; stop after 3 successes from the 9 configured URLs.
5. Run streaming checks; up to 6 services are checked and one confirmed success is sufficient.
6. Run the official sing-box Network Quality command as the final gate. It uses a temporary config without inbound listeners or Clash API, and explicitly targets the tested node outbound. It records idle latency, download/upload capacity, download/upload RPM and each accuracy level. The former fixed-size download test is not run.
7. Persist the batch receipt/checkpoint before moving to the next batch.

The TCP worker setting is limited to 1–300. Runtime worker concurrency is limited to 1–20. These are configuration limits, not device performance guarantees. There is no 100-node experiment limit.

## sing-box configuration conversion

The converter currently supports Shadowsocks (including the accepted 2022 cipher set), Trojan, VLESS, VMess, Hysteria2 and TUIC. It maps TCP, WebSocket and gRPC transports where applicable, VLESS Reality and supported Shadowsocks plugins.

Unsupported protocols, transport features or missing chained-proxy dependencies are recorded as per-node `singbox_config` failures. They are not silently translated and do not discard supported nodes in the same batch. A chain dependency must be present and convertible in the same runtime batch.

Each worker has a unique mixed inbound and selector tag. The Clash-compatible API is bound to loopback with a random per-task secret. There is no DIRECT fallback in the probe selectors.

## Receipt and recovery lifecycle

The probe engine owns testing and receipt creation, not GitHub upload. It writes one result per candidate, plus candidate YAML and manifest sidecars. The outer batch scheduler stores completed batch results and checkpoints so a task can resume without repeating already completed batches.

An interrupted task is not a completed receipt. A complete local probe is not equivalent to a published receipt. Upload acknowledgement is not remote verification. Local artifacts remain available until the existing upload and remote-verification rules permit cleanup.

## Runtime cleanup

Before a manual reset, the runtime initializer scans process command lines for this app's private sing-box binary and session config path. It checks process UID, rechecks the command line before termination, waits for confirmed process exit, then removes only sing-box session directories and incomplete batch checkpoints. Completed receipts, candidate snapshots, SSH credentials and the copied sing-box core are preserved.

## CI verification

CI verifies the upstream Android ARM64 archive SHA-256, runs unit tests, emits a generated batch config and validates it with the official sing-box Linux CLI, builds the APK, verifies the packaged sing-box binary and license asset, and checks the stable APK signing certificate.

These checks establish build and config-schema validity. They do not replace on-device tests for child-process startup, actual proxy traffic, exit IP, Network Quality results or streaming availability.
