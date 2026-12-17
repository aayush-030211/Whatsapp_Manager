<p align="center">
  <img src="docs/assets/hero-banner.gif" alt="Synapse.WA - Offline-First WhatsApp Manager" width="100%" />
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-13%2B%20(API%2033--36)-FFFFFF?style=for-the-badge&logo=android&logoColor=FFFFFF&labelColor=0D0D0D&color=1A1A1A" alt="Android 13+ API 33-36" />
  <img src="https://img.shields.io/badge/Kotlin-2.2.21-FFFFFF?style=for-the-badge&logo=kotlin&logoColor=FFFFFF&labelColor=0D0D0D&color=1A1A1A" alt="Kotlin 2.2.21" />
  <img src="https://img.shields.io/badge/Jetpack%20Compose-Monochrome-FFFFFF?style=for-the-badge&logo=jetpackcompose&logoColor=FFFFFF&labelColor=0D0D0D&color=1A1A1A" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/Network-Zero%20INTERNET-FFFFFF?style=for-the-badge&labelColor=0D0D0D&color=1A1A1A" alt="Zero Internet Default" />
  <img src="https://img.shields.io/badge/Crypto-SQLCipher%20%2B%20PQC-FFFFFF?style=for-the-badge&labelColor=0D0D0D&color=1A1A1A" alt="SQLCipher and Hybrid PQC" />
</p>

<h3 align="center">Offline-first Android companion app for WhatsApp &amp; WhatsApp Business</h3>

<p align="center">
  Auto-sorts group media with SHA-256 verification, triages spam &amp; stale chats behind a 1.2s hold gate, offers an optional local reply assistant, and secures backups with StrongBox/TEE keys and hybrid post-quantum encryption.
</p>

---

## Interface & Telemetry

<p align="center">
  <img src="docs/assets/ui-telemetry-preview.gif" alt="Synapse.WA Monochrome UI, 8x8 Dot-Matrix Fingerprint, Safety Gate, and System Budgets" width="100%" />
</p>

| Tab | Screen | Purpose |
|---|---|---|
| `DASH` | **Dashboard** | Storage saved, ads flagged, pending deletions, permission health, and quick triggers |
| `DOCK` | **Cleanup Dock** | Per-chat selection, Dry Run toggle, batch cap (`1..25`), and 1.2s dithered hold gate |
| `RULES` | **Rules** | Spam rule packs, TTL expiry policies, allowlists, and Copy vs. Move mode |
| `FILES` | **Group Files** | Organized group media browser and one-tap reassignment for `Unsorted/` items |
| `TWIN` | **Style Twin** | 9-tab reply hub (`ONBOARD`, `SOURCES`, `DNA`, `CONTACTS`, `STUDIO`, `EVAL`, `SAFETY`, `MODELS`, `LOG`) |
| `CRYPTO` | **Crypto Status** | Active cipher suites, 8x8 dot-matrix fingerprint, key rotation, pairing, `.synapsebak`, and Crypto-Shred |
| `LOGS` | **Run Log** | Read-only audit history of cleanup runs and outcomes |
| `ONBOARDING` | **Onboarding** | Guided setup for storage, Notification Listener, Android 13+ Restricted Settings, and Accessibility |

---

## System Architecture & Data Flow

<p align="center">
  <img src="docs/assets/security-flow.gif" alt="Synapse.WA Data and Security Pipelines" width="100%" />
</p>

```mermaid
flowchart LR
    WA["WhatsApp / WA Business"] -->|"MessagingStyle Header (RAM)"| NL["SynapseNotificationListener"]
    WA -->|"Media Files (Scoped / Legacy)"| MS["MediaStore Observer + Worker"]

    NL -->|"Attribution Signal (10m TTL)"| GA["GroupAttributionEngine"]
    MS -->|"Stable Check (750ms)"| PG["PartialFileGuard"]
    PG -->|"SHA-256 + Size Verify"| MC["MediaFileCopier (64 KB)"]
    GA --> MC
    MC -->|"Score >= 0.70"| GRP["Synapse.WA/Groups/[Name]/"]
    MC -->|"Muted / Ambiguous"| UNS["Synapse.WA/Unsorted/"]

    NL -->|"Headers Only (No Body Saved)"| SC["SpamClassifier + TtlRuleEngine"]
    SC -->|"PENDING Candidates"| JQ["junk_queue (SQLCipher DB)"]
    JQ -->|"User Selection + 1.2s Hold"| GATE["CleanupConfirmationGate"]
    GATE -->|"Single-Use ConfirmToken"| UIA["WhatsAppUiAutomator"]
    UIA -->|"Long-Press -> Delete -> Rescan"| WA
```

### Design Budgets & Guardrails Graph

```mermaid
xychart-beta
    title "Synapse.WA Latency & Safety Gate Budgets (ms)"
    x-axis ["Retrieval Draft", "LLM First Token", "Hold Gate", "Observer Coalesce", "LLM Total Cap"]
    y-axis "Milliseconds (ms)" 0 --> 3600
    bar [60, 700, 1200, 1500, 3500]
```

| Guardrail | Configured Target | Enforcement Mechanism |
|---|---|---|
| **Network Surface (`localOffline`)** | `0` permissions | `INTERNET` removed via `tools:node="remove"` in merged manifest |
| **Forbidden Primitives** | `0` instances | Gradle `:app:forbiddenCryptoCheck` + `ForbiddenCryptoPrimitiveTest` |
| **Hold-to-Delete Gate** | `1200 ms` hold | Continuous `DitheredHoldButton` + single-use `120s` `ConfirmToken` |
| **Retrieval Reply Draft** | `< 60 ms` | Multilingual FNV-1a 256-dim feature-hash cosine lookup |
| **Local LLM Budget** | `< 700 ms` TTFT / `3.5s` total | Hardware gate (`>= 7.5 GB` RAM, `>= 20%` battery, light thermal max) |

---

## Core Capabilities

### 1. Group Media Organizer
- Correlates incoming `MessagingStyle` notifications with new files across scoped (`Android/media/...`) and legacy (`WhatsApp/Media/...`) directories.
- Skips incomplete downloads (`IS_PENDING`, `.tmp`, `.part`, zero-byte, or changing sizes) and copies verified files with streaming `SHA-256` deduplication (`64 KB` buffer).
- Keeps original WhatsApp media intact by default (**Copy Mode**). Opt-in **Move Mode** requires an explicit confirmation dialog.

### 2. Metadata-Only Spam & Cleanup Queue
- Evaluates incoming notification headers in memory against spam rules and age/inactivity TTL timers, adding flagged items to `junk_queue` (`PENDING`).
- Message text is never written to core cleanup tables or logs (`PiiRedactingTimberTree` hashes/redacts titles and numbers).
- **Cleanup Automation Sequence**:

```mermaid
sequenceDiagram
    participant U as User (Cleanup Dock)
    participant G as CleanupConfirmationGate
    participant A as WhatsAppUiAutomator
    participant W as WhatsApp UI

    U->>G: Select chats + Hold 1200ms (DitheredHoldButton)
    G-->>A: Mint single-use ConfirmToken (120s TTL)
    A->>W: Verify foreground package & chat list
    loop Each selected chat (capped 1..25)
        A->>W: Locate row -> Long-press -> Delete -> Confirm
        A->>W: Wait settle & rescan list to verify removal
        alt Unexpected screen or lockscreen
            A-->>U: Immediate ABORT (remaining chats stay PENDING)
        end
    end
```

### 3. Smart Reply Assistant ("Style Twin", Opt-In)
Turned **off globally** (`styleTwinEnabled = false`) until opted in, with every contact defaulting to `OFF`.

```mermaid
flowchart TD
    IN["Incoming Message Notification"] --> EN{"styleTwinEnabled && not paused?"}
    EN -->|No| STOP["Ignore (Zero Processing)"]
    EN -->|Yes| CON{"Per-Contact Consent"}
    CON -->|OFF| STOP
    CON -->|LEARN_ONLY| INGEST["Extract Style Stats Only"]
    CON -->|"SUGGEST / APPROVE / AUTO"| HW{"RAM >= 7.5GB, Battery >= 20%, Thermal OK?"}

    HW -->|Yes + .litertlm imported| LLM["LiteRtLmStyleProvider (Sandboxed Prompt)"]
    HW -->|No / Fallback| RET["RetrievalOnlyStyleProvider (sub-60ms)"]

    LLM --> SG["StyleSafetyGate (12 Hard-Block Categories)"]
    RET --> SG

    SG -->|"Money, OTP, URL, PII, Legal, Medical, Injection"| ESC["Escalate to SUGGEST Notification"]
    SG -->|Clean + High Fidelity| MODE{"Delivery Mode"}
    MODE -->|SUGGEST / APPROVE| NOTIF["Notification Draft / Insert Draft"]
    MODE -->|"AUTO (Allowlisted 1:1 Only, Daily Cap)"| SEND["Delayed RemoteInput + PAUSE TWIN Alert"]
```

### 4. Security Architecture & Hybrid PQC Backups
WhatsApp's own Signal Protocol encryption and `msgstore.db.crypt*` databases are never modified or read. Within Synapse.WA's own storage and `.synapsebak` / `.synapsepair` exports, keys follow a hardware-rooted hierarchy:

```mermaid
flowchart TD
    KS["Android Keystore (StrongBox API 33+ -> TEE Fallback)"] --> K1["KEK_STORAGE (AES-256-GCM, Non-Exportable)"]
    KS --> K2["KEK_BIOMETRIC (BiometricPrompt CryptoObject)"]

    K1 -->|"Envelope v2 + AAD"| D1["DEK_DB (32B) -> SQLCipher synapse_wa.db"]
    K1 -->|"Envelope v2 + AAD"| D2["DEK_PREFS (32B) -> Encrypted DataStore & Salt"]
    K1 -->|"Envelope v2 + AAD"| D3["DEK_IDENTITY (32B) -> Device Identity Keys"]

    D3 --> ID["X25519 + ML-KEM-768/1024 and Ed25519 + ML-DSA-65"]
    ID --> EXP["Paired Export (.synapsebak) + 60-Digit Safety Number"]
    PASS["User Passphrase"] -->|"Argon2id (64 MiB, t=3, p=1)"| XCH["XChaCha20-Poly1305 Archive (.synapsebak)"]
```

- **Downgrade & Replay Guard**: `DownGuard` rejects `LEGACY_V1_UNVERSIONED` and unknown suites; `crypto_imported_archives` blocks replayed archive IDs.
- **Lifecycle & Wipe**: Supports live `PRAGMA rekey` rotation, safe recovery on `KeyPermanentlyInvalidatedException`, `FLAG_SECURE` on sensitive screens, `android:allowBackup="false"`, and hold-to-confirm **Crypto-Shred**.

---

## Project Layout

### Modules
- **`:app`**: Main Android app (`Kotlin 2.2.21`, `Jetpack Compose`, `Material 3`, `Hilt`, `Room + SQLCipher`, `WorkManager`, `DataStore`, `Bouncy Castle 1.87`, `LiteRT-LM`, `MediaPipe Tasks Text`)
- **`:fakewhatsapp`**: Deterministic test-double app mimicking WhatsApp's Accessibility tree for automation testing
- **`:baselineprofile`**: Macrobenchmark and baseline profile generator for `:app`

### Documentation (`docs/`)
| Document | Focus |
|---|---|
| [System Overview](docs/System-Overview.md) | Media attribution, spam/TTL rules, and Accessibility safety gates |
| [Smart Reply Assistant](docs/Smart-Reply-Assistant.md) | Style Twin ingestion, consent model, safety filters, and offline ML stack |
| [Security & Encryption](docs/Security-And-Encryption.md) | Threat model, key hierarchy, hybrid PQC design, and Envelope v2 wire format |
| [Security Audit Inventory](docs/Security-Audit-Inventory.md) | Complete scan of cryptographic primitives, hashes, and keystores |
| [`docs/security-specs/`](docs/security-specs/) | [Requirements](docs/security-specs/Feature-Requirements.md) · [Plan](docs/security-specs/Implementation-Plan.md) · [Data Model](docs/security-specs/Data-And-Format-Model.md) · [Contracts](docs/security-specs/Encryption-Contracts.md) · [Tech Choices](docs/security-specs/Technology-Choices.md) · [Verification](docs/security-specs/Testing-And-Verification-Guide.md) · [Checklist](docs/security-specs/Security-Rollout-Checklist.md) |

---

## Setup & Sideloading (Android 13+ / Nothing OS)

> Because the app requires `MANAGE_EXTERNAL_STORAGE` and `AccessibilityService`, it is built for personal sideloading rather than Google Play Store distribution.

<details>
<summary><strong>Step-by-step build, sideload & permission checklist</strong></summary>

### Prerequisites
- Android SDK `36` (`minSdk = 33`, `targetSdk = 36`)
- JDK `17` or `21` (Gradle `8.14` requires JDK 17/21, not JDK 25)

### Build & Install (`localOffline` default)
```bash
./gradlew :app:assembleLocalOfflineDebug
adb install -r app/build/outputs/apk/localOffline/debug/app-localOffline-debug.apk
```

### Device Permissions
1. **Allow Restricted Settings (Android 13+ sideloaded APKs)**: Open `Synapse.WA` -> **SETUP REQUIRED PERMISSIONS** -> **OPEN APP INFO** -> `⋮` menu -> **Allow restricted settings**.
2. Grant **All Files Access** (or SAF folder + media permissions as fallback).
3. Grant **Post Notifications** (for the persistent Abort and Pause Twin controls).
4. Enable **Synapse.WA Metadata Listener** in Notification Access settings.
5. Enable **Synapse.WA Cleanup Driver** in Accessibility settings (needed only for live cleanup or optional sent-message capture; Dry Run works without it).
6. On Nothing OS, set App Battery usage to **Unrestricted**.

### Optional: Importing Local Models
1. Open **TWIN -> MODELS** and check RAM, thermal, and battery status.
2. Tap **IMPORT .LITERTLM** or **IMPORT .TFLITE EMBEDDER** via the system file picker.
3. Verify the computed `SHA-256` checksum (and optional detached `.sig` signature).

</details>

---

## Development Commands

```bash
# Build offline debug & release APKs (zero INTERNET permission)
./gradlew :app:assembleLocalOfflineDebug :app:assembleLocalOfflineRelease

# Run unit tests, formatting, static analysis, Android lint, and crypto primitive check
./gradlew :app:testLocalOfflineDebugUnitTest :app:ktlintCheck :app:detekt :app:lintLocalOfflineDebug :app:forbiddenCryptoCheck

# Optional build flavor enabling INTERNET solely for a user-supplied API key
./gradlew :app:assembleCloudOptInDebug

# Build test harness & macrobenchmark modules
./gradlew :fakewhatsapp:assembleDebug :baselineprofile:assembleBenchmarkRelease
```

When a WhatsApp update changes UI resource IDs or strings, update [`WhatsAppSelectorRegistry.kt`](app/src/main/java/com/synapse/wa/service/accessibility/WhatsAppSelectorRegistry.kt) and run:

```bash
./gradlew :app:testLocalOfflineDebugUnitTest
./gradlew :app:connectedLocalOfflineDebugAndroidTest :baselineprofile:connectedBenchmarkReleaseAndroidTest
```

---

## Known Limitations

- **Muted Chats**: Chats with suppressed OS notifications do not emit `StatusBarNotification` events; their media routes safely to `Synapse.WA/Unsorted/`.
- **Move Mode**: Copy Mode is enabled by default. Enabling Move Mode deletes WhatsApp's original media file after `SHA-256` verification, causing WhatsApp chat bubbles to show *"Sorry, this media file doesn't exist on your internal storage"*.
- **WhatsApp UI Changes & ToS**: Cleanup automation depends on WhatsApp's view hierarchy and may conflict with WhatsApp's Terms of Service. Any unexpected screen or lockscreen aborts the run immediately.
- **Android 13–16 PQC Scope**: Android Keystore on API 33–36 does not expose native `ML-KEM`/`ML-DSA` hardware keys, so post-quantum primitives run in software via pinned `bcprov-jdk18on:1.87` anchored by StrongBox/TEE AES-256-GCM keys. App-layer cryptography cannot defeat rooted devices, kernel exploits, or OS-wide accessibility keyloggers.
