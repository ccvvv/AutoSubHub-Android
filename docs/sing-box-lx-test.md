# sing-box-lx isolated evaluation

This branch evaluates the third-party `Leadaxe/sing-box-lx` core without changing the production runtime or the main branch.

## Pinned candidate

- Upstream base: sing-box 1.14.7
- Fork release: `v1.14.7-lx.50`
- XHTTP feature: `with_xhttp`
- Android artifact: `libbox-1.14.7-lx.50.aar`
- AAR SHA-256: `28a20408dcc314d9b6d907f3f0c7e3eef7ecee23328f0a315779e40dc28aafee`

## What this isolated CI test proves

1. The fork's published Linux CLI starts and reports its version.
2. The fork's own XHTTP + Reality sample configuration passes the core's native `check`.
3. The published Android AAR passes SHA-256 verification and archive integrity checks; CI stores it as a short-lived artifact.

## Important Android integration boundary

The current AutoSubHub app launches a private Android ARM64 `sing-box` executable with `ProcessBuilder`. The fork's published Android artifact is a gomobile `libbox.aar`, not an Android ARM64 command-line executable. It cannot be dropped into the existing executable path.

Therefore this branch deliberately does **not** replace the production core, alter the probe pipeline, or change receipts. A separate Android integration spike must first verify the AAR's `Libbox` API and lifecycle (start, select outbound, proxy requests, stop, concurrency, and cleanup). Only after those checks pass should we decide whether to adapt the runtime to libbox or build a compatible Android CLI from source.

## Acceptance checks after Android integration

- XHTTP + Reality node can be loaded and selected.
- Existing SS, VLESS Reality/WS, Trojan, Hysteria2, TUIC, AnyTLS and other currently supported protocols remain functional.
- Probe requests traverse the selected outbound and return a real exit IP.
- Parallel workers, cancellation, process/library cleanup and restart recovery behave correctly.
- Existing stage thresholds and receipt schema remain unchanged.
- Compare a fixed sample set against the current official core; do not infer speed improvements from protocol support alone.

No production merge is authorized by this experiment.
