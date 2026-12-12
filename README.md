<div align="center">

<img src="docs/assets/readme/hermex-icon.png" alt="Hermex app icon" width="96" />

# Hermex for Android (`cdrxyz/hermex-android`)

**A native Android client for controlling your self-hosted Direct Hermes / Hermes Webapp agent — with Bot Mode, Group Bot Rooms, Bot Screen, and legacy `hermes-webui` support.**

Your server. Your phone. No middleman.

[![Latest release](https://img.shields.io/github/v/release/cdrxyz/hermex-android?include_prereleases&label=release&color=2F6B4F)](https://github.com/cdrxyz/hermex-android/releases)
[![Android 8+](https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&logoColor=white)](android/README.md)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack-Compose-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![License: MIT](https://img.shields.io/badge/License-MIT-brightgreen.svg)](LICENSE)

[![Obtainium](https://img.shields.io/badge/Install%20with-Obtainium-7C3AED?style=for-the-badge&logo=android&logoColor=white)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22xyz.cdr.hermex%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fcdrxyz%2Fhermex-android%22%2C%22author%22%3A%22cdrxyz%22%2C%22name%22%3A%22Hermex%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5C%5C%5C%5C.apk%24%5C%22%7D%22%2C%22overrideSource%22%3Anull%7D)
[![Download APK](https://img.shields.io/badge/Download-APK-2F6B4F?style=for-the-badge&logo=android&logoColor=white)](https://github.com/cdrxyz/hermex-android/releases)

[Releases](https://github.com/cdrxyz/hermex-android/releases) · [Android source](android/) · [Report a bug](https://github.com/cdrxyz/hermex-android/issues) · [Contributing](CONTRIBUTING.md)

</div>

Hermex (`xyz.cdr.hermex`) is a native Kotlin and Jetpack Compose Android client maintained by `cdrxyz`, bringing full parity with upstream iOS Hermex (v1.6–v2.6):

- **Direct Hermes & Hermes Webapp native protocol.** Connects directly to `hermes serve`, `hermes dashboard`, or gateway-hosted Hermes Webapp over WebSocket JSON-RPC 2.0 — no `hermes-webui` required (while keeping legacy `hermes-webui` compatibility).
- **Bot Mode, Group Bot Rooms & Bot Screen.** Multi-profile Bot Inbox with Desktop sections, canonical Bot Chats with `@` teammate mentions, multi-bot Group Rooms, and a native RFB 3.8 Bot Screen remote desktop viewer/takeover canvas.
- **Private & native.** No analytics, tracking, or third-party relay; Compose UI, Android App Lock (`FLAG_SECURE` + screen lock), encrypted storage, shortcuts, widgets, and offline Room cache.

## Install Hermex

Hermex requires Android 8.0 (API 26) or newer and uses `applicationId = "xyz.cdr.hermex"` so it installs side-by-side without conflicting with upstream builds.

### Option 1: Obtainium (Recommended — automatic updates)

Tap the button or open the Obtainium import URL on your Android device with [Obtainium](https://github.com/ImranR98/Obtainium) installed:

- **One-tap Import Link (GitHub / Browser):**  
  `https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22xyz.cdr.hermex%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fcdrxyz%2Fhermex-android%22%2C%22author%22%3A%22cdrxyz%22%2C%22name%22%3A%22Hermex%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5C%5C%5C%5C.apk%24%5C%22%7D%22%2C%22overrideSource%22%3Anull%7D`
- **Direct Obtainium URI:**  
  `obtainium://app/%7B%22id%22%3A%22xyz.cdr.hermex%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fcdrxyz%2Fhermex-android%22%2C%22author%22%3A%22cdrxyz%22%2C%22name%22%3A%22Hermex%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5C%5C%5C%5C.apk%24%5C%22%7D%22%2C%22overrideSource%22%3Anull%7D`
- **Manual Obtainium App Source URL:**  
  Add `https://github.com/cdrxyz/hermex-android` in Obtainium and enable **Include prereleases**.

### Option 2: Direct APK download

1. Download the latest APK from [GitHub Releases](https://github.com/cdrxyz/hermex-android/releases) on your Android device.
2. If prompted, allow your browser or file manager to install apps from that source.
3. Open the APK and install Hermex (`xyz.cdr.hermex`).
4. Enter your Direct Hermes (`hermes serve` / Gateway Webapp) or legacy `hermes-webui` server address during onboarding.

## Android features

### Chat and sessions

- Stream responses over SSE with thinking, tool-call, approval, and clarification detail.
- Send text, images, files, voice notes, model choices, profiles, reasoning effort, and workspace context.
- Stop, steer, interrupt, retry, undo, compress context, and use supported slash commands during a run.
- Browse, search, pin, archive, restore, rename, delete, move, and branch server sessions.
- Organize sessions with projects and keep recent transcripts readable offline.

### Agent controls

- Browse workspace directories and preview text, images, and binary file metadata.
- Inspect Git status and diffs; stage, unstage, commit, fetch, pull, push, and switch branches with confirmations around destructive actions.
- Create, edit, run, pause, inspect, and delete scheduled tasks.
- Browse and toggle skills, edit memory sections, and review usage insights.
- Switch models, providers, profiles, reasoning levels, and the server's default model.

### Android integration

- Receive active-stream status notifications, including Android 13+ notification permission handling.
- Share text and files into a new Hermex session from other Android apps.
- Record voice notes, transcribe them through the server, and send the result with its audio attachment.
- Launch sessions, new chats, and voice sessions from static or dynamic app shortcuts.
- Add the Hermex home-screen widget for quick access to sessions and new chats.
- Play assistant responses using server TTS with Android TextToSpeech as a fallback.
- Store server profiles, cookies, headers, and credentials using Android encrypted storage and Keystore-backed protection.
- Use system, light, or dark appearance and any of the app's 18 bundled locales.

## Connect to your server

Hermex is a client only. It does not include, host, or provision a backend. You need a working [hermes-webui](https://github.com/nesquena/hermes-webui) server on macOS, Linux, or Windows/WSL2 with `HERMES_WEBUI_PASSWORD` set.

1. Start `hermes-webui` and confirm that `http://localhost:8787/health` works on the server machine.
2. Make the server reachable from your Android device with HTTPS, Tailscale, or a trusted private network.
3. Enter the reachable server URL and password in Hermex.

Self-hosting, securing, updating, and keeping the server online remain your responsibility.

### HTTPS tunnel or reverse proxy

This is the recommended option when you need access away from home. Expose `hermes-webui` through Cloudflare Tunnel or another reverse proxy that terminates real TLS at a hostname you control, then connect Hermex to a URL such as:

```text
https://hermes.yourdomain.com
```

Because the hostname is publicly reachable, use a strong `HERMES_WEBUI_PASSWORD`. Consider an additional access policy if your proxy supports one.

### Tailscale

Tailscale Serve provides private HTTPS without exposing `hermes-webui` on every network interface.

1. Install Tailscale on the server and Android device and sign both into the same tailnet.
2. Keep the authenticated server bound to `127.0.0.1:8787` and verify `http://127.0.0.1:8787/health` locally.
3. Inspect `tailscale serve status` and `tailscale funnel status`. Preserve every existing route and never enable Funnel for this setup.
4. Only when HTTPS port 443 at the root path is unused, run `tailscale serve --bg 8787`.
5. Read back `tailscale serve status`, verify `https://<actual-ts.net-hostname>/health`, and enter that exact HTTPS URL in Hermex.

Do not reset or overwrite an occupied Serve route. Binding to `0.0.0.0` or connecting to a Tailscale IP over plain HTTP is an explicit manual fallback with broader exposure, not the default setup.

### Connection troubleshooting

If onboarding cannot reach the server, verify that:

1. The server machine is awake and `hermes-webui` is running.
2. `/health` responds from another device on the same route.
3. The tunnel, reverse proxy, local network, or Tailscale connection is active.
4. The URL includes the correct scheme and port, and the password matches `HERMES_WEBUI_PASSWORD`.

## Build the Android app

The Android project lives in [`android/`](android/README.md) and pins JDK 17, Gradle 9.6.1, and Android Command-Line Tools via [Hermit](https://cashapp.github.io/hermit/):

```bash
./scripts/setup-android-sdk.sh
./bin/gradle -p android testDebugUnitTest assembleDebug
```

For broader validation:

```powershell
./gradlew.bat connectedDebugAndroidTest
./gradlew.bat lintDebug
./gradlew.bat lintRelease
./gradlew.bat assembleRelease
./gradlew.bat bundleRelease
```

Build outputs:

- Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`
- Unsigned local release APK: `android/app/build/outputs/apk/release/app-release-unsigned.apk`
- Release bundle: `android/app/build/outputs/bundle/release/app-release.aab`

Local release builds are unsigned unless the signing environment variables described in [`android/RELEASE.md`](android/RELEASE.md) are configured. A signed build uses `app-release.apk`. Maintainers use the `Android CI` workflow for validation and `Android Named Release` to publish production-signed APK and AAB artifacts. See [`android/PLAY_RELEASE_CHECKLIST.md`](android/PLAY_RELEASE_CHECKLIST.md) for the release gate.

## iOS version

Hermex began as a native SwiftUI iPhone app and remains available on the [App Store](https://apps.apple.com/app/hermex/id6767006319). Its source is under [`HermesMobile/`](HermesMobile/), with Xcode target and scheme `HermesMobile`.

The Android port uses the same server contract and product model, but it is an independent native implementation rather than a cross-platform wrapper. iOS development and TestFlight instructions remain in [`DEVELOPMENT.md`](DEVELOPMENT.md) and [`TESTFLIGHT.md`](TESTFLIGHT.md).

## Server compatibility

Hermex is developed and tested against the `hermes-webui` commit pinned in [`UPSTREAM_TESTED_SHA`](UPSTREAM_TESTED_SHA). Upstream does not yet guarantee API stability, so newer or older server versions can break individual features. Include your server version when reporting a bug.

The Android client uses tolerant JSON decoding and verifies endpoint shapes against upstream source instead of inventing API contracts. See [`CONTRACT_TESTS.md`](CONTRACT_TESTS.md) for the compatibility and pin-advance process.

## Project map

- [`android/`](android/README.md): native Android source, tests, Gradle configuration, Fastlane metadata, and release docs.
- [`.github/workflows/android-ci.yml`](.github/workflows/android-ci.yml): Android build, test, and lint validation.
- [`.github/workflows/android-named-release.yml`](.github/workflows/android-named-release.yml): signed APK/AAB GitHub release workflow.
- [`PROJECT_SPEC.md`](PROJECT_SPEC.md): original product and API source of truth.
- [`DEVELOPMENT.md`](DEVELOPMENT.md): local development and maintainer workflows.
- [`CONTRACT_TESTS.md`](CONTRACT_TESTS.md): upstream contract-test readiness and pin policy.
- [`SECURITY.md`](SECURITY.md): vulnerability reporting.

## Contributing

Contributions are welcome. Read [`CONTRIBUTING.md`](CONTRIBUTING.md), the repository working agreement in [`AGENTS.md`](AGENTS.md), and the [Code of Conduct](CODE_OF_CONDUCT.md) before opening a pull request.

- Never invent API endpoints or JSON shapes; verify them against a running server, the official API docs, or pinned upstream source.
- Decode upstream responses tolerantly and ignore unknown fields safely.
- Do not add third-party dependencies without approval.
- Do not modify the upstream `hermes-webui` server from this repository.

## License

MIT — see [LICENSE](LICENSE).

Hermex is an independent client and is not affiliated with the upstream [hermes-webui](https://github.com/nesquena/hermes-webui) project. Android, Jetpack, and Google Play are trademarks of Google LLC. Apple and App Store are trademarks of Apple Inc.

---

[Support me on Ko-fi](https://ko-fi.com/hungchayqua)
