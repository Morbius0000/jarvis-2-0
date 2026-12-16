# JARVIS 2.0 — baseline checkpoint

Upstream: https://github.com/yorulmazsinan/couchsubs
Pinned upstream commit: `1eb4feb87d490fd6001b40d91ec9bde065d1c0a5`.
Upstream Android CI evidence: https://github.com/yorulmazsinan/couchsubs/actions/runs/49776932946 (JVM tests and native debug APK succeeded).
License: retain upstream AGPL-3.0 and all notices; honor third-party licenses.

## Gate 1: unchanged application baseline

Only this checkpoint document is added. No application code or upstream build configuration is changed. Run upstream `android-app` CI (JDK 17, Gradle 8.11.1, NDK 27.0.12077973, CMake 3.22.1) and record job results, APK checksum and ABI. The upstream workflow includes native Chiaki submodules and tests before APK packaging. Do not bypass failed tests or use a skip-native APK as Remote Play evidence.

The upstream private game-pack store is unavailable to this fork; do not supply, seek or copy private credentials. A debug build without those assets is acceptable only if explicitly documented. TV assets are fetched from upstream releases with checksum checks. No paid API calls, account tokens, private data, or personal voice samples belong in this public repository.

## Subsequent gates (not started)

- Independent Android application ID/signing identity before installing any modified APK alongside the official app. Never uninstall the existing official or private app to test this fork.
- Actual device test: PS5 connection, native video and sound, OCR, subtitle stability, and Turkish passthrough. Keep screen translation and dubbing separate. Collect local redacted timing and rejection diagnostics.
- Test translation against fixed reference cases; compare speed, meaning, OCR errors and duplication.
- Integrate professional dubbing only with explicit credit limits, approved voices, offline WAV reuse, and no automatic duplicate charges. Test with a mock provider first.
- Document all source changes and comply with AGPL distribution/source obligations.

No existing private project is modified by this branch. No secrets are included. Do not mark any gate complete from a successful build alone.

## CI activation

Fork Android workflow verified active on 2026-12-17. Trigger the first baseline run with this documentation-only commit on the existing Android feature branch. Keep the upstream application and workflow unchanged. Record the run result before any implementation changes.
