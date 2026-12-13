# sing-box-lx isolated evaluation

This experiment is based on the current AutoSubHub-Android `main` branch, including PR #63 protocol-conversion fixes. It does not change the production runtime or APK.

## Candidate

- Upstream fork: [Leadaxe/sing-box-lx](https://github.com/Leadaxe/sing-box-lx)
- Pinned release: `v1.14.7-lx.50`
- Required feature: XHTTP (`with_xhttp`)
- Target: Android `arm64-v8a` CLI executable
- Runtime compatibility target: the existing `ProcessBuilder` executable model

## Why the AAR is not used

The published Android AAR is a gomobile/libbox library, not the command-line executable that AutoSubHub currently launches. Integrating it would require changing runtime lifecycle and control APIs. This experiment instead compiles the fork's `cmd/sing-box` for Android ARM64 with the Android NDK, retaining the existing process-based integration boundary.

## Minimal build profile

The CI build uses Go version pinned by the fork's `go.version`, Android NDK r28c, and only these build tags:

- `with_gvisor`
- `with_quic`
- `with_wireguard`
- `with_utls`
- `with_xhttp`
- `badlinkname`
- `tfogo_checklinkname0`

It deliberately omits optional desktop/server features, the LX daemon, Clash API, Tailscale, AWG, OpenVPN/OpenConnect, and other feature bundles. The selected tags retain the runtime capabilities relevant to the app's existing supported node protocols: VLESS/Reality and TLS fingerprinting, XHTTP, QUIC-based protocols such as Hysteria2/TUIC, and WireGuard.

The binary is linked with `-s -w` and no build ID to remove symbol/debug data. The build does not package multiple Android ABIs.

## What CI verifies

1. Checks out the pinned fork and all required submodules.
2. Builds only the Android ARM64 CLI with XHTTP enabled.
3. Verifies the output is a non-empty AArch64 ELF executable.
4. Records exact binary byte size, dynamic dependencies, and SHA-256.
5. Uploads the standalone binary and diagnostic metadata as a 14-day artifact.

## Acceptance checks before any production integration

- Confirm the executable can start on the target Android device and reports its version.
- Load XHTTP + Reality and representative existing protocol configurations.
- Confirm actual outbound selection, proxied application requests, streaming checks, exit-IP requests, and download checks.
- Verify stop, cancellation, process cleanup, restart recovery, and concurrent workers.
- Compare the same fixed node sample against the official sing-box core.
- Keep existing stage thresholds, receipt schema, and business logic unchanged.

A successful CI cross-build is not proof of Android runtime compatibility. No production merge or APK replacement is authorized by this experiment.
