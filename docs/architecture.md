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
       │    ├─ Global cross-batch stage coordinator
       │    │    ├─ sing-box HTTP proxy stage
       │    │    ├─ application stage
       │    │    ├─ streaming stage
       │    │    └─ final download stage
       │    ├─ Per-stage/per-batch sing-box config + runtime
       │    │    ├─ worker 0: mixed inbound + selector 0
       │    │    ├─ worker 1: mixed inbound + selector 1
       │    │    └─ ...
       │    └─ receipt + stage checkpoints
       ├─ GitHub read-only candidate adapter
       └─ SSH receipt uploader / remote verification
```

Mihomo is not used by the production Android runtime. The app bundles the official sing-box v1.14.7 Android ARM64 executable and starts it as a child process. A sing-box process is reused for all nodes in one stage/batch, then stopped before the next batch or global stage. This deliberately trades additional core startups for strict cross-batch stage barriers.

## Candidate snapshot lifecycle

1. Validate the configured repository and data branch.
2. Resolve the latest candidate snapshot and immutable commit.
3. Download the YAML and manifest.
4. Verify YAML SHA-256, manifest schema, node identities and candidate count.
5. Keep the candidate snapshot immutable for the complete task.
6. Use the manifest node IDs as the receipt identity; raw proxy names are only conversion and runtime keys.

## Global probe stages

The outer scheduler first completes TCP preflight for the entire manifest, then runs each runtime stage across every 1,000-node batch before advancing:

1. Finish TCP preflight for every candidate. UDP/QUIC endpoints that are not TCP-applicable remain eligible for sing-box verification.
2. For every batch containing TCP survivors, build the sing-box config with the primary nodes and their chained dependencies, then perform a real HTTP request through each selected outbound. No exit-IP lookup is performed.
3. After every proxy batch is complete, run application checks for proxy-passing nodes. Check up to 9 URLs and stop after 3 successes.
4. After every application batch is complete, run streaming checks for application-passing nodes. Check up to 6 services and stop after the first confirmed success.
5. After every streaming batch is complete, run the 5 MiB download-speed check for streaming-passing nodes. Require at least 500 KB/s and a real speed value.
6. Persist each completed stage/batch result independently. Later stages restore the preceding stage's complete rows, including chained-dependency state; the final receipt aggregates only each primary node's owning batch.

A sing-box process is started separately for each active stage/batch and reused across that batch's worker queue. This is necessary to keep memory bounded while enforcing global stage barriers. A failed gate prevents that node from entering later stages.

The TCP worker setting is limited to 1–300. Runtime worker concurrency is limited to 1–20. These are configuration limits, not device performance guarantees. There is no 100-node experiment limit.

## sing-box configuration conversion

The converter currently supports Shadowsocks (including the accepted 2022 cipher set), Trojan, VLESS, VMess, Hysteria2 and TUIC. It maps TCP, WebSocket and gRPC transports where applicable, VLESS Reality and supported Shadowsocks plugins.

Unsupported protocols, transport features or missing chained-proxy dependencies are recorded as per-node `singbox_config` failures. They are not silently translated and do not discard supported nodes in the same batch. A chain dependency must be present and convertible in the same runtime batch.

Each worker has a unique mixed inbound and selector tag. The Clash-compatible API is bound to loopback with a random per-task secret. There is no DIRECT fallback in the probe selectors.

## Receipt and recovery lifecycle

The probe engine owns testing and receipt creation, not GitHub upload. It writes one result per candidate, plus candidate YAML and manifest sidecars. The outer scheduler stores independent TCP and per-stage/per-batch checkpoints. On resume, a complete stage/batch is reused only when its node-ID set matches the expected batch; later stages restore the preceding stage's full rows. Existing receipts and candidate snapshots are preserved.

An interrupted task is not a completed receipt. A complete local probe is not equivalent to a published receipt. Upload acknowledgement is not remote verification. Local artifacts remain available until the existing upload and remote-verification rules permit cleanup.

## Runtime cleanup

Before a manual reset, the runtime initializer scans process command lines for this app's private sing-box binary and session config path. It checks process UID, rechecks the command line before termination, waits for confirmed process exit, then removes only sing-box session directories and incomplete batch checkpoints. Completed receipts, candidate snapshots, SSH credentials and the copied sing-box core are preserved.

## CI verification

CI verifies the upstream Android ARM64 archive SHA-256, runs unit tests, emits a generated batch config and validates it with the official sing-box Linux CLI, builds the APK, verifies the packaged sing-box binary and license asset, and checks the stable APK signing certificate.

These checks establish build and config-schema validity. They do not replace on-device tests for child-process startup, actual proxy traffic, download speed or streaming availability.
