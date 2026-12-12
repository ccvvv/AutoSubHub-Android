# Contributing

This guide is for contributors and maintainers. User-facing setup and limitations belong in the [README](README.md); data-flow and lifecycle rules are in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Before changing code

- Keep Android client responsibilities separate from backend candidate generation and final publication.
- Never commit SSH private keys, GitHub tokens, subscription URLs containing credentials, personal receipts, or local secrets.
- Preserve receipt data until the complete remote bundle has been independently verified. A successful push is not publication proof.
- Do not describe a device/runtime scenario as verified based only on a unit test or successful APK build.

## Development environment

- JDK 17
- Android SDK 35
- Android NDK 27.2.12479018 (configured in the app Gradle file)
- Gradle wrapper included in the repository

## Run tests and build

From the repository root:

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Run both before submitting a change. On Windows, use `gradlew.bat`. CI also runs the configured Kotlin unit tests and debug APK build; check the workflow result for the branch or pull request.

To run an individual JVM test class, use its fully qualified name:

```sh
./gradlew testDebugUnitTest --tests 'fully.qualified.TestClassName'
```

## Documentation changes

- Keep README content focused on subscription users: links, artifact distinctions, public-credential warning, verified environment, and known limitations.
- Put implementation details, test commands, pipeline boundaries, idempotency, and lifecycle-statistics definitions in this guide or [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
- Extend [docs/TERMUX_PROBE.md](docs/TERMUX_PROBE.md) for Termux-specific operational instructions; do not move those details into README.
- If a device, Android, Termux, or sing-box version is not supported by an actual test record, write “Please author fill in” rather than guessing.
