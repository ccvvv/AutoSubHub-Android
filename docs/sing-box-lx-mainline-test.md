# sing-box-lx mainline test

The app build now packages the pinned `Leadaxe/sing-box-lx` source tag
`v1.14.7-lx.50` as its Android ARM64 CLI core. The build enables XHTTP and
retains the app's existing process manager and configuration converter.

The official SagerNet sing-box Linux binary remains used by
`scripts/check-sing-box-config.sh` as a separate baseline config-validation
tool; it is not bundled into the APK.

This is a reversible core substitution. Device acceptance must verify:
- app startup and core version output;
- XHTTP + Reality and previously supported protocols;
- actual proxied HTTP request and exit-IP result;
- concurrent workers, stop/restart and resource stability;
- fixed-node A/B results against the previous official-core APK.

Do not interpret a successful CI build as proof of device-level protocol
compatibility or higher node pass rates. Roll back by restoring the previous
`scripts/fetch-sing-box.sh` invocation in both Android workflows.
