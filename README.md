# AutoSubHub Android

Native Android client for testing candidate proxy nodes from AutoSubHub and uploading phone-test receipts. The official APK bundles the Mihomo Meta core, so first-run core installation does not require Termux or a separate core download.

## Related project

This app is the phone-side testing and receipt-upload companion to [AutoSubHub](https://github.com/ccvvv/AutoSubHub). See the [AutoSubHub README](https://github.com/ccvvv/AutoSubHub#readme) for subscription formats, candidate-versus-final guidance, and public-credential risks. Check [Releases](https://github.com/ccvvv/AutoSubHub-Android/releases) for published APKs; the current release line is `v0.1.3`.

## Bundled Mihomo core

- Core: official [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) Android ARM64 build, v1.19.34.
- The release workflow downloads the upstream archive and verifies its pinned SHA-256 before packaging it in the APK.
- On first use, the app copies the compressed core from APK assets into app-private storage, verifies it again, extracts it, and sets its executable permission. No Termux dependency and no runtime core download.
- Only `arm64-v8a` is included, matching this app's existing ABI target.
- The upstream GPL-3.0 license text is included in APK assets as `Mihomo-GPL-3.0.txt`. The corresponding upstream source for this exact core version is available at [mihomo v1.19.34](https://github.com/MetaCubeX/mihomo/tree/v1.19.34).

## Subscription links

These links are different artifacts and are **not interchangeable**:

- **Candidate subscription** — nodes awaiting phone testing: [candidate/subscription.yaml](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/candidate/subscription.yaml). Use this as test input; it is not the final usable-node list.
- **Final Mihomo/Clash subscription** — phone-tested nodes in YAML: [final/latest.yaml](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest.yaml).
- **Final V2Ray share-link subscription** — the same phone-tested final nodes encoded as share links/Base64: [final/latest-v2raytun.txt](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest-v2raytun.txt). Unsupported protocols may be omitted from this format.

Do not use a candidate link as a final subscription, or treat a receipt as a subscription.

## Public credential warning

The repository and subscription data branch are public. Anyone who obtains these links can read the proxy server addresses and credentials embedded in the published data, use the proxies, or redistribute the links. Treat these credentials as publicly exposed and potentially temporary/one-time-use. Do not put personal, paid, or otherwise sensitive credentials into public sources unless you explicitly accept that exposure. Public links can be copied and cached; removing a file later cannot guarantee that existing copies disappear.

## Verified

The Android app has been used successfully for phone-side probing and receipt upload. The following environment details must be completed from the author's actual test record; they are intentionally not inferred:

| Item | Verified value |
| --- | --- |
| Device model | Please author fill in |
| Android version / vendor OS | Please author fill in |
| Termux version and source | Please author fill in |
| Mihomo version / build | Please author fill in |
| Verification date | Please author fill in |
| Scenarios covered (probe, upload, remote confirmation, recovery) | Please author fill in |

A successful run on one device does not establish compatibility with every Android device or OS build.

## Known limitations

- Android may stop background work because of process management, memory pressure, or vendor-specific battery optimization. Keep the app unrestricted from battery optimization where appropriate, and check task status after returning to it.
- Long-running work may be interrupted if the app process is killed or the device restarts. Recovery behavior depends on the task state and whether local artifacts were durably recorded.
- If receipt upload or remote verification fails, the app is expected to retain the unconfirmed batch locally for retry. Do not delete app data or uninstall the app while a batch is pending if you need to preserve it.
- Device, Android version, vendor power management, ABI, and runtime packaging can affect compatibility. The currently configured ABI target is arm64-v8a; other ABIs are not claimed to be supported.
- Probe throughput and high concurrency depend on device thermal, memory, network, and runtime conditions. A configured concurrency value is not a guarantee of sustained performance.

## Help and maintenance

- [Termux probe guide](docs/TERMUX_PROBE.md) — legacy/manual workflow documentation; the NewApp APK itself does not depend on Termux.
- [Contributor guide](CONTRIBUTING.md)
- [Architecture and data-flow notes](docs/ARCHITECTURE.md)

## Third-party licensing

Mihomo is distributed under GPL-3.0. The APK includes the upstream license text and the exact corresponding source is linked above. Review the upstream license and source when redistributing this APK.
