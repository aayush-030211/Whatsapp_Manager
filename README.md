# WhatsApp Manager (Synapse.WA)

An offline-first Android companion app for **WhatsApp** and **WhatsApp Business** built with Jetpack Compose and a monochrome UI tailored for **Android 13+ / Nothing OS** devices (`minSdk 33`, `targetSdk 36`).

It organizes group media into folders automatically, flags spam and stale chats for review, optionally drafts style-matched replies on device, and supports encrypted offline backups without root access or internet permissions in the default `localOffline` flavor.

---

## Features

### 1. Group Media Organizer
- Matches incoming WhatsApp `MessagingStyle` media notifications with newly saved files across scoped (`Android/media/...`) and legacy (`WhatsApp/Media/...`) directories.
- Skips incomplete downloads (`IS_PENDING`, `.tmp`, `.part`, zero-byte, or changing file sizes) and verifies files with streaming `SHA-256` + byte-length checks to avoid duplicates.
- Saves organized files under `Synapse.WA/Groups/<Group Name>/` (or `Synapse.WA/Unsorted/` when a chat is muted so you can assign it in one tap).
- **Copy Mode by default**: Original WhatsApp media stays untouched unless you explicitly opt into Move Mode after confirming the warning prompt.

### 2. Spam & Cleanup Queue
- Scans incoming notification metadata in memory against customizable spam rules and age/inactivity TTL timers, adding candidates to `junk_queue` (`PENDING`).
- Core cleanup tables and logs never store message bodies (`PiiRedactingTimberTree` redacts chat titles and phone numbers).
- **Confirmation Gate**: Deletion never runs silently. You select individual chats, optionally test with **Dry Run**, cap the batch (`1..25`), and hold the confirmation button (~1.2s) before the app walks through WhatsApp's delete dialog (`long-press -> Delete -> Confirm`) and aborts if anything unexpected appears on screen.

### 3. Smart Reply Assistant ("Style Twin", Opt-In)
- **Disabled by default**: Turned off globally until enabled, with every contact starting at `OFF`. Per-contact levels are `OFF`, `LEARN_ONLY`, `SUGGEST`, `APPROVE`, and `AUTO`. Group chats are capped at `SUGGEST`, and `AUTO` only works for allowlisted 1-on-1 contacts after hold confirmation (with a daily send limit and a persistent pause notification).
- **Local Style Learning**: Learns phrasing, message length, casing, punctuation, slang, and emoji usage from exported `.txt`/`.zip` chats, manual samples, or edits you make to drafts.
- **Safety Filters**: Blocks auto-replies on money/UPI requests, OTPs or verification codes, URLs, personal addresses/IDs, medical or legal topics, scheduling commitments, conflict, or prompt-injection text, escalating blocked drafts back to `SUGGEST`.
- **Offline Inference**: Includes a lightweight multilingual feature-hash embedder and retrieval responder (`<60ms`) out of the box, plus optional SAF import for offline `.litertlm` (LiteRT-LM) and `.tflite` (MediaPipe TextEmbedder) models with no in-app downloads.

### 4. Security & Encrypted Backups
- **WhatsApp Protocol Untouched**: Synapse.WA does not alter or intercept WhatsApp's Signal Protocol encryption or read WhatsApp's encrypted message databases.
- **Encrypted Local Storage**: Uses `SQLCipher` (`synapse_wa.db`) and Android Keystore hardware-backed keys (StrongBox with TEE fallback) to wrap per-store DEKs (`Envelope v2`), plus `BiometricPrompt` (`CryptoObject`) gating on Style DNA inspection, pairing, and private exports.
- **Encrypted Offline Backups (`.synapsebak` / `.synapsepair`)**: Supports passphrase backups (`Argon2id` + `XChaCha20-Poly1305`) and paired-device backups (`X25519 + ML-KEM-768` / `ML-KEM-1024`, signed with `Ed25519 + ML-DSA-65`, verified offline via 60-digit Safety Number and 8x8 dot-matrix fingerprint).
- **Key Rotation & Wipe**: Supports live database rekeying (`PRAGMA rekey`) and a hold-to-confirm **Crypto-Shred** action that deletes Keystore keys, databases, preferences, models, and staged archives.

---

## Screens

| Tab | Screen | Purpose |
|---|---|---|
| `DASH` | **Dashboard** | Shows storage saved, ads flagged, pending deletions, permission status, and quick actions |
| `DOCK` | **Cleanup Dock** | Pick flagged chats, toggle Dry Run, set per-run limits, and hold to start cleanup |
| `RULES` | **Rules** | Configure spam rule packs, TTL expiry rules, allowlists, and Copy/Move mode |
| `FILES` | **Group Files** | Browse sorted media folders and reassign `Unsorted/` items to groups |
| `TWIN` | **Style Twin** | 9-tab hub (`ONBOARD`, `SOURCES`, `DNA`, `CONTACTS`, `STUDIO`, `EVAL`, `SAFETY`, `MODELS`, `LOG`) |
| `CRYPTO` | **Crypto Status** | Security tier, Safety Number & dot-matrix fingerprint, key rotation, pairing, `.synapsebak` export/import, and Crypto-Shred |
| `LOGS` | **Run Log** | Read-only audit history of cleanup runs and results |
| `ONBOARDING` | **Onboarding** | Guided setup for storage access, Notification Listener, Android 13+ Restricted Settings, and Accessibility |

---

## Project Layout

### Modules
- **`:app`**: Main Android app (`Kotlin 2.2.21`, `Jetpack Compose`, `Material 3`, `Hilt`, `Room + SQLCipher`, `WorkManager`, `DataStore`, `Bouncy Castle 1.87`, `LiteRT-LM`, `MediaPipe Tasks Text`)
- **`:fakewhatsapp`**: Local test-double app mimicking WhatsApp's Accessibility view tree for safe UI automation testing
- **`:baselineprofile`**: Macrobenchmark and baseline profile module for `:app`

### Documentation (`docs/`)
- [System Overview](docs/System-Overview.md): Core architecture, media attribution, spam/TTL rules, and cleanup safety gates
- [Smart Reply Assistant](docs/Smart-Reply-Assistant.md): Opt-in Style Twin design, ingestion, safety rules, and offline ML stack
- [Security & Encryption](docs/Security-And-Encryption.md): Threat model, key hierarchy, hybrid PQC design, and Envelope v2 format
- [Security Audit Inventory](docs/Security-Audit-Inventory.md): Codebase inventory of cryptographic primitives, hashes, and keystores
- Detailed specs in [`docs/security-specs/`](docs/security-specs/):
  - [Feature Requirements](docs/security-specs/Feature-Requirements.md)
  - [Implementation Plan](docs/security-specs/Implementation-Plan.md)
  - [Data & Format Model](docs/security-specs/Data-And-Format-Model.md)
  - [Encryption Contracts](docs/security-specs/Encryption-Contracts.md)
  - [Technology Choices](docs/security-specs/Technology-Choices.md)
  - [Testing & Verification Guide](docs/security-specs/Testing-And-Verification-Guide.md)
  - [Security Rollout Checklist](docs/security-specs/Security-Rollout-Checklist.md)

---

## Setup & Sideloading (Android 13+ / Nothing OS)

> Because the app relies on `MANAGE_EXTERNAL_STORAGE` for organizing WhatsApp media and `AccessibilityService` for chat cleanup, it is intended for personal builds and sideloading rather than Google Play Store distribution.

### Prerequisites
- Android SDK `36` (`minSdk = 33`, `targetSdk = 36`)
- JDK `17` or `21` (Gradle `8.14` requires JDK 17 or 21, not JDK 25)

### Build & Install
The default **`localOffline`** flavor removes `INTERNET` via `tools:node="remove"`:

```bash
./gradlew :app:assembleLocalOfflineDebug
adb install -r app/build/outputs/apk/localOffline/debug/app-localOffline-debug.apk
```

### Required Permissions
1. **Allow Restricted Settings (Android 13+ sideloaded APKs)**: Open `Synapse.WA` -> **SETUP REQUIRED PERMISSIONS** -> **OPEN APP INFO** -> tap the top-right `⋮` menu -> **Allow restricted settings**.
2. Grant **All Files Access** (or SAF folder + media permissions as fallback).
3. Grant **Post Notifications** (used for the persistent Cleanup Abort and Pause Twin controls).
4. Enable **Synapse.WA Metadata Listener** in Notification Access settings.
5. Enable **Synapse.WA Cleanup Driver** in Accessibility settings (only needed for live chat cleanup or optional sent-message capture; Dry Run works without it).
6. On Nothing OS, set Battery usage to **Unrestricted** so background sorting continues reliably when idle.

### Importing Offline Models (Optional)
1. Open **TWIN -> MODELS** and check memory, battery, and thermal status.
2. Tap **IMPORT .LITERTLM** or **IMPORT .TFLITE EMBEDDER** and select a local model file via the system file picker.
3. Verify the computed `SHA-256` checksum (and optional detached `.sig` signature) shown on screen.

---

## Development Commands

```bash
# Build offline debug & release APKs (zero INTERNET permission)
./gradlew :app:assembleLocalOfflineDebug :app:assembleLocalOfflineRelease

# Run unit tests, formatting, static analysis, Android lint, and crypto primitive check
./gradlew :app:testLocalOfflineDebugUnitTest :app:ktlintCheck :app:detekt :app:lintLocalOfflineDebug :app:forbiddenCryptoCheck

# Optional build flavor that enables INTERNET solely for a user-supplied API key
./gradlew :app:assembleCloudOptInDebug

# Build test harness & macrobenchmark modules
./gradlew :fakewhatsapp:assembleDebug :baselineprofile:assembleBenchmarkRelease
```

### Updating WhatsApp UI Selectors
When a WhatsApp update changes view IDs or button text, update [`WhatsAppSelectorRegistry.kt`](app/src/main/java/com/synapse/wa/service/accessibility/WhatsAppSelectorRegistry.kt) and verify:

```bash
./gradlew :app:testLocalOfflineDebugUnitTest
./gradlew :app:connectedLocalOfflineDebugAndroidTest :baselineprofile:connectedBenchmarkReleaseAndroidTest
```

---

## Known Limitations

- **Muted Chats**: Muted WhatsApp chats with suppressed notifications do not emit `StatusBarNotification` events, so their media routes to `Synapse.WA/Unsorted/` for manual assignment.
- **Move Mode**: Copy Mode is enabled by default. Enabling Move Mode deletes WhatsApp's original media file after `SHA-256` verification, causing WhatsApp chat bubbles to show *"Sorry, this media file doesn't exist on your internal storage"*.
- **WhatsApp UI Changes & ToS**: Cleanup automation depends on WhatsApp's UI hierarchy and may conflict with WhatsApp's Terms of Service. Any unexpected screen or lockscreen immediately aborts the run and leaves remaining chats `PENDING`.
- **Android 13–16 PQC Scope**: Android Keystore on API 33–36 does not expose native `ML-KEM`/`ML-DSA` hardware keys, so post-quantum primitives run in software via pinned `bcprov-jdk18on:1.87` anchored by StrongBox/TEE AES-256-GCM keys. App-level encryption cannot defend against rooted devices, kernel exploits, or OS-wide accessibility keyloggers.
