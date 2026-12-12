# Hermex Android (`cdrxyz/hermex-android`)

Native Android (Kotlin + Jetpack Compose) fork of Hermex maintained by `cdrxyz`
(`applicationId = "xyz.cdr.hermex"`, installable side-by-side with upstream).
This fork brings Android up to parity with upstream iOS Hermex (`uzairansaruzi/hermex`
v1.6–v2.6), including Direct Hermes / Hermes Webapp integration, Bot Mode, Group Bot
Rooms, Bot Screen, and full chat/workspace/panel/appearance parity.

## Install via Obtainium

- **One-tap Obtainium Redirect URL:**  
  `https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22xyz.cdr.hermex%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fcdrxyz%2Fhermex-android%22%2C%22author%22%3A%22cdrxyz%22%2C%22name%22%3A%22Hermex%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5C%5C%5C%5C.apk%24%5C%22%7D%22%2C%22overrideSource%22%3Anull%7D`
- **Direct Obtainium URI:**  
  `obtainium://app/%7B%22id%22%3A%22xyz.cdr.hermex%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fcdrxyz%2Fhermex-android%22%2C%22author%22%3A%22cdrxyz%22%2C%22name%22%3A%22Hermex%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5C%5C%5C%5C.apk%24%5C%22%7D%22%2C%22overrideSource%22%3Anull%7D`

## Build (Hermit)

JDK 17, Gradle 9.6.1, and Android Command-Line Tools are pinned in the repository
via [Hermit](https://cashapp.github.io/hermit/). From the repository root:

```bash
source bin/activate-hermit
./scripts/setup-android-sdk.sh
./bin/gradle -p android testDebugUnitTest lintDebug assembleDebug
```

Or without activating Hermit:

```bash
./scripts/setup-android-sdk.sh
./bin/gradle -p android testDebugUnitTest assembleDebug
./bin/gradle -p android assembleDebugAndroidTest
./bin/gradle -p android bundleRelease
```

On Windows, a malformed quoted entry in `PATH` can break Gradle's forked test
JVM with an error like `Could not find or load main class Files\nodejs`. If that
happens, rerun with a sanitized process PATH:

```powershell
$env:Path=(($env:Path -split ';') | Where-Object { $_ -and $_ -notmatch '"' } | Select-Object -Unique) -join ';'
```

## Current Scope

Implemented foundation:

- Kotlin + Jetpack Compose Android app under `android/`.
- Endpoint matrix and API client for the existing Hermex/Hermes WebUI contract.
- OkHttp cookies, SSE, multipart upload, and sanitized custom headers.
- Android encrypted storage for server registry/custom headers/cookies.
- Room offline cache for sessions/messages.
- Compose onboarding, session list, chat, panels, and settings routes.
- Session list search, archived-session view, project filters, project
  create/rename/delete, and session pin/archive/restore/rename/delete/move/
  branch actions.
- Session-scoped workspace browser with directory navigation and text preview.
- Session-scoped git screen with status, diff, stage/unstage, fetch/pull/push,
  branch checkout/create, generated commit-message, destructive confirmations,
  and commit flows.
- Composer model/profile/reasoning chips plus Android document-picker uploads.
- Chat-time approval and clarification prompt cards wired to the upstream
  pending/respond endpoints.
- Chat slash commands and action controls for help/clear/stop/steer/interrupt,
  goals, context compression, undo, retry, model/profile/reasoning switches,
  and local status.
- Message copy actions and assistant response playback through server TTS audio,
  with Android TextToSpeech as a fallback.
- Active chat stream status notifications with Android 13 notification
  permission handling.
- Markdown transcript rendering through Markwon, including tables, task lists,
  strikethrough, inline HTML, linkified text, themed code blocks, and Prism4j
  syntax highlighting for common fenced-code languages plus LaTeX math rendering.
- Static Android launcher shortcuts for sessions, new session, and new voice
  session, backed by Compose deep links. Profile shortcuts are published
  dynamically when the launcher has capacity.
- Android home-screen widget with quick actions for sessions and new session.
- Android share target intake for text and shared files: incoming files are
  copied into app cache, a fresh session is opened, shared text lands in the
  composer, and shared files upload as pending attachments.
- Voice-note recording to a local cache file, server transcription through
  `POST /api/transcribe`, attachment upload, and immediate send. If another
  response starts first, the transcript and upload remain safely in the composer.
- Workspace text, raw image, and binary metadata previews.
- Panels for insights, scheduled task create/edit/run/pause/output/delete,
  skill detail/toggle, and editable memory sections.
- Settings default-model picker backed by `/api/models` and `/api/default-model`.
- Local app appearance setting for system/light/dark theme, stored in DataStore.
- Starter Fastlane-compatible Play metadata for internal testing under
  `fastlane/metadata/android/en-US`.
- Optional environment-based release signing config plus Fastlane lanes for
  local release-bundle validation and draft Play internal-track upload.
- Unit tests for endpoint shape, tolerant JSON decoding, SSE mapping, and header sanitization.
  Additional tests cover approval/clarification respond request keys, git
  checkout/TTS bodies, goal/compress bodies, panel/session mutation bodies, and
  rich git/cron/goal decoding, shortcut/share action contracts, and shared-draft
  serialization.
- Compose instrumentation tests for app launch/root-surface rendering, onboarding
  connection flow against MockWebServer, and session-list rendering from
  MockWebServer sessions/projects. Additional chat instrumentation coverage
  drives composer send through `POST /api/chat/start` and an SSE response stream.

Known follow-up:

- Migrate Room and Prism4j annotation processing from AGP's temporary
  `com.android.legacy-kapt` bridge to KSP before the bridge is removed.
- Remove the read-only `androidx.security.crypto` migration bridge after the
  Android Keystore v2 storage format has shipped long enough to cover upgrades.
- Run physical-device or emulator coverage on API 26-34, resolve Play
  pre-launch findings, and capture final Play screenshots.
