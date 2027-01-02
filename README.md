# AutoSubHub Android

Native Android client for testing candidate proxy nodes from AutoSubHub and uploading phone-test receipts. The production probe runtime is the official sing-box Android ARM64 core; Mihomo is no longer part of the Android runtime or APK packaging.

## Future feature roadmap

### 1. Subscription source management
- Add a subscription source management interface.
- Automatically detect each source's update frequency and verify its valid nodes.
- Promote or demote source tiers based on update frequency and valid-node performance.
- Display source tiers, update history and valid-node statistics.

### 2. AutoSubHub Relay (in progress)
Build a lightweight, stateless HTTPS relay so scheduled NewApp tasks can download subscriptions and upload receipts without requiring Hiddify to be connected.

- The phone requests a subscription from the relay; the relay fetches the requested source from the existing GitHub repository and streams the response back to the phone.
- The phone sends its original receipt to the relay; the relay forwards it to the existing GitHub receipt destination.
- The relay does not persist subscription or receipt files, maintain a cache or database, interpret receipt contents, run receipt validation, or perform AutoSubHub business processing.
- Preserve receipt bytes, file names, directory paths and required metadata. Existing GitHub-side receipt validation and processing remain authoritative and unchanged.
- Keep the existing SSH receipt-upload path and all existing workflows available as fallback. This is an additional transport path, not a replacement.
- Keep GitHub credentials on the relay server only; never embed them in the Android app or return them to the phone.
- Restrict relay routes to the configured repository and required operations; apply request-size limits, timeouts and clear upstream error handling.
- The relay is intended to remove the Hiddify dependency for subscription retrieval and receipt transfer. Actual node probing continues to use the existing phone-side runtime and network behavior.

### 3. Scheduled automation
- Schedule subscription updates and node testing.
- Automate the existing probe and receipt-upload workflow.
- Use the relay as the preferred direct transport when available, without removing the existing GitHub/SSH paths.
- Handle unavailable network/relay conditions with retryable task states; retain locally pending receipts until upload is confirmed.
- Display task status and execution logs.

### 4. Log window and error reporting
- Improve the log window and error messages for clearer troubleshooting.

### 5. Receipt information
- Improve the information recorded in test receipts.

The AutoSubHub Relay is currently in progress. The other roadmap items remain planned features unless explicitly marked otherwise; roadmap status does not imply that a feature is already implemented.

## Bundled sing-box core

- Core: official [SagerNet/sing-box](https://github.com/SagerNet/sing-box), v1.14.11, Android ARM64.
- CI downloads the upstream Android ARM64 archive and verifies its pinned SHA-256 before packaging.
- The APK contains the core as an asset. On first use, the app copies it into app-private storage and invokes it through Android's `/system/bin/linker64`; no Termux or runtime core download is required.
- The upstream license is included in APK assets as `SING-BOX-LICENSE.txt`.
- Only `arm64-v8a` is packaged.

## Production probe pipeline

The production pipeline preserves the existing candidate identity, global stage order, checkpoint and receipt behavior:

1. Download and verify the immutable candidate YAML and manifest snapshot.
2. Run the TCP preflight across the complete candidate list before starting the proxy core.
3. Process runtime candidates in batches of 1,000. There is no 100-node experiment limit.
4. Start one sing-box process per runtime batch. Each worker receives its own mixed inbound and selector, and selectors can choose any supported node in that batch. The core is not restarted for every node.
5. Application checks test up to 9 URLs and stop after at least 3 successes.
6. Streaming checks test up to 6 services and stop after the first confirmed success.
7. The final gate runs the official sing-box 1.14.11 Network Quality command against the exact node outbound. It records idle latency, download/upload capacity, download/upload RPM and all four accuracy labels. The old fixed-size download stage is replaced, not appended.
8. Write the normal receipt JSON plus candidate and manifest sidecars. Existing batch checkpoints and receipt-upload flow remain in place.

Runtime worker concurrency is 1–20; TCP preflight concurrency is 1–300. These are configuration limits, not guarantees that every phone can sustain the maximum values.

## Protocol conversion coverage

The current converter supports Shadowsocks (including the listed 2022 ciphers), Trojan, VLESS, VMess, Hysteria2 and TUIC. TCP, WebSocket and gRPC transports are handled where applicable; VLESS Reality and supported Shadowsocks plugins are also mapped.

Unsupported protocols, transport options, or unavailable chained-proxy dependencies fail closed with a per-node `singbox_config` reason. They are not silently changed into another protocol and do not invalidate otherwise convertible nodes in the same batch. This coverage is not a claim that every Clash/Mihomo extension is supported.

## Related project and subscription links

This app is the phone-side testing and receipt-upload companion to [AutoSubHub](https://github.com/ccvvv/AutoSubHub). See the [AutoSubHub README](https://github.com/ccvvv/AutoSubHub#readme) for subscription formats, candidate-versus-final guidance, and public-credential risks. Check [Releases](https://github.com/ccvvv/AutoSubHub-Android/releases) for published APKs; the current release line is `v0.1.4`.

These links are different artifacts and are **not interchangeable**:

- **Candidate subscription** — nodes awaiting phone testing: [candidate/subscription.yaml](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/candidate/subscription.yaml). Use this as test input; it is not the final usable-node list.
- **Final Mihomo/Clash subscription** — phone-tested nodes in YAML: [final/latest.yaml](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest.yaml).
- **Final V2Ray share-link subscription** — the same phone-tested final nodes encoded as share links/Base64: [final/latest-v2raytun.txt](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest-v2raytun.txt). Unsupported protocols may be omitted from this format.

Do not use a candidate link as a final subscription, or treat a receipt as a subscription.

## Public credential warning

The repository and subscription data branch are public. Anyone who obtains these links can read the proxy server addresses and credentials embedded in the published data, use the proxies, or redistribute the links. Treat these credentials as publicly exposed and potentially temporary/one-time-use. Do not put personal, paid, or otherwise sensitive credentials into public sources unless you explicitly accept that exposure. Public links can be copied and cached; removing a file later cannot guarantee that existing copies disappear.

## Verification status

CI runs Kotlin unit tests, validates a generated batch configuration with the official sing-box CLI, builds the APK, verifies the bundled core asset and checks the APK signing certificate.

A successful CI build does not prove that the target phone can start sing-box or that real proxy requests, exit-IP checks and streaming checks work on-device. Record the actual device model, Android version, installation result and live probe result after testing; do not infer them from CI.

## Known limitations

- Only ARM64 Android devices are included in the current packaging target.
- Unsupported node protocols and transport options are reported as per-node conversion failures.
- Android may stop background work because of process management, memory pressure, or vendor-specific battery optimization. Keep the app unrestricted from battery optimization where appropriate, and check task status after returning to it.
- Long-running work may be interrupted if the app process is killed or the device restarts. Recovery behavior depends on the task state and whether local artifacts were durably recorded.
- If receipt upload or remote verification fails, the app is expected to retain the unconfirmed batch locally for retry. Do not delete app data or uninstall the app while a batch is pending if you need to preserve it.
- Probe throughput depends on device thermal, memory, network, and runtime conditions. A configured concurrency value is not a guarantee of sustained performance.

## Help and maintenance

- [Contributor guide](CONTRIBUTING.md)
- [Architecture and data-flow notes](docs/architecture.md)
- [Runtime execution validation](docs/runtime-execution.md)

## Third-party licensing

sing-box v1.14.11 is distributed under the upstream license included in the APK as `SING-BOX-LICENSE.txt`. Review the upstream source and license before redistributing this application.
