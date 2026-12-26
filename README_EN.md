# AutoSubHub Android

[简体中文](README.md) | [English](README_EN.md)

AutoSubHub Android is the companion native Android client. It loads candidate nodes from the cloud, tests them in the phone's real network environment, and uploads test receipts over SSH.

## Runtime core

- Uses the official [SagerNet/sing-box](https://github.com/SagerNet/sing-box) Android ARM64 core, pinned by this project to v1.14.11.
- CI downloads the official Android ARM64 core and verifies its pinned SHA-256 before packaging.
- The APK bundles the core. On first use, the app copies it into app-private storage and launches it through Android's linker64. Termux and runtime core downloads are not required.
- The APK packages only `arm64-v8a`.
- The upstream license is included in the APK.

## Phone-side testing pipeline

The production pipeline runs in order. Each stage processes only nodes that passed the previous stage:

1. Download the candidate YAML and manifest, then verify the snapshot.
2. Run TCP preflight across the complete candidate list.
3. Load candidates in batches, using one sing-box process per runtime batch.
4. Verify nodes through the actual sing-box proxy.
5. Application checks: test up to 9 targets and require at least 3 successes.
6. Streaming checks: test up to 6 services and require at least 1 confirmed success.
7. Run the official sing-box Network Quality test as the final stage. It targets the exact outbound being tested and measures idle latency, download/upload capacity, RPM, and accuracy levels.
8. Persist the receipt and batch checkpoint, then upload over SSH and verify the remote receipt.

Network Quality is the final phone-side test stage. It is separate from the cloud-side BNST/throughput tests that have been discontinued. The current phone pipeline does not append the former fixed-size download test.

TCP preflight concurrency is configurable from 1 to 300; runtime worker concurrency is configurable from 1 to 20. These are configuration ranges, not guarantees that every device can sustain the maximum values.

## Protocol conversion

The current converter supports Shadowsocks (including the listed 2022 ciphers), Trojan, VLESS, VMess, Hysteria2, and TUIC. Applicable TCP, WebSocket, and gRPC transports, VLESS Reality, and supported Shadowsocks plugins are mapped according to the implementation.

Unsupported protocols, transport options, or unavailable chained-proxy dependencies are reported as per-node conversion failures. They are not silently rewritten as another protocol, and they do not invalidate other convertible nodes in the same batch. This does not imply support for every Clash/Mihomo extension.

## Backend and subscriptions

This app is the phone-testing and receipt-upload companion to the [AutoSubHub cloud backend](https://github.com/ccvvv/AutoSubHub). See the backend README for candidate and final subscription formats and public-credential risks.

- [Candidate subscription (test input)](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/candidate/subscription.yaml)
- [Final Clash/Mihomo subscription](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest.yaml)
- [Final sing-box subscription](https://ccvvv.github.io/AutoSubHub/final/latest-singbox.json)

The candidate subscription is not the final usable-node list, and a phone-test receipt is not a subscription file.

## AI-Assisted Development

AI tools are used to assist with development, code analysis, troubleshooting, documentation, and maintenance.

They help improve development efficiency, support technical analysis, and explore implementation improvements. Architecture decisions, technical choices, review of code changes, and real-device validation remain the responsibility of the project maintainer.

## Verification and CI

CI runs Kotlin unit tests, validates generated batch configurations with the official sing-box CLI, builds the APK, checks the bundled core asset, and verifies the APK signing certificate.

A successful CI build does not prove that the core will start successfully on every target phone, or that real proxy requests and network checks have passed on that device. Device compatibility must be established through actual installation and on-device testing.

## Known limitations

- The current APK targets ARM64 Android devices only.
- Unsupported node protocols and transport options are reported as per-node conversion failures.
- Android may stop background tasks because of process management, memory pressure, or vendor-specific battery policies.
- Long-running tasks may be interrupted if the app process is killed or the device restarts. Recovery depends on task state and whether local data has been persisted.
- If receipt upload or remote verification fails, the app is expected to retain the unconfirmed batch for retry. Do not clear app data or uninstall the app while a batch is pending if you need to preserve it.
- Test performance depends on device temperature, memory, network conditions, and runtime environment. A configured concurrency value is not a guarantee of sustained performance.

## Development and maintenance docs

- [Contributor guide](CONTRIBUTING.md)
- [Architecture and data flow](docs/architecture.md)
- [Runtime execution validation](docs/runtime-execution.md)

## Third-party license

The APK includes the upstream sing-box v1.14.11 license. Review the upstream source and license before redistributing this application.
