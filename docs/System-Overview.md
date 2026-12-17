# Synapse.WA — System Overview & Architecture

> **Package**: `com.synapse.wa`  
> **Target Devices**: Nothing OS / Android 13+ (`minSdk = 33`, `targetSdk = 36`, `compileSdk = 36`)  
> **Distribution Scope**: Personal / Direct Sideload APK (non-Play Store; see §A.4 & §G.3)  
> **Hard Constraints**: Zero unofficial WhatsApp network APIs, zero root, zero reading WhatsApp encrypted DBs, zero `INTERNET` permission, zero message-body persistence, zero deletion without a UI-issued `ConfirmToken`.

---

## Threat Model & Safety Mitigations

### High-Stakes Failure Vectors & Mitigations

| Attack / Failure Vector | Consequence if Unmitigated | Architectural Defense |
|---|---|---|
| Non-UI caller (WorkManager / SpamClassifier / TTL rule) triggers `WhatsAppUiAutomator` | Silent, unapproved deletion of user chats | `ConfirmToken` has an `internal` constructor mintable exclusively by `CleanupConfirmationGate` requiring a UI `HoldConfirmationProof` (1200ms continuous press-and-hold) + explicit selected IDs + 120s expiry + single-use `AtomicBoolean`. |
| WhatsApp UI shifts during execution (A/B test, app update, incoming call, lockscreen, dialog change) | Automator taps wrong chat or wrong button (archives/mutes/deletes wrong conversation) | Every step validates foreground `packageName`, screen class/structure, and target title before acting. Any unexpected screen or mismatch triggers immediate `ABORTED_UNEXPECTED_SCREEN`, stops the loop, and marks remaining items `PENDING`. |
| Crash or process kill mid-file-copy or mid-move | Truncated/corrupt media in `Synapse.WA/Groups/` or deleted source without verified copy | Copy writes to `<dest>.synapse.tmp`, computes streaming SHA-256 + byte length, compares against source, atomically renames to final filename, writes `SortedFile(verifyStatus=VERIFIED)`, and *only then* deletes source if opt-in Move Mode is active. |
| Path traversal or invalid filesystem chars in group title (`../`, `/`, `:`, RTL override, Windows/FAT32 reserved names) | Escaping `Synapse.WA/Groups/` directory or `IOException` on FUSE/exFAT | `FolderNameSanitizer` strips control/bidirectionals/reserved chars, collapses `..`, enforces UTF-8 <= 80 bytes, appends short hash on distinct-chat collisions, and verifies `destFile.canonicalPath.startsWith(rootDir.canonicalPath)`. |
| Notification body or PII leaks via Room DB, cloud backup, or Timber logs | Private chat messages exposed in backups or logcat | Notification listener extracts metadata only (`chatKey`, title, timestamp, `isGroup`, transient classification flags); `EXTRA_TEXT` / `EXTRA_MESSAGES` text is evaluated in RAM and discarded without ever reaching Room, DataStore, or logs. `allowBackup="false"` + `data-extraction-rules`. |

---

## A. Requirements, Assumptions, Feasibility Decisions & Open Questions

### A.1 Functional Requirements

| ID | Requirement | Priority | Verification Target |
|---|---|---|---|
| `FR-1` | Observe and reconcile WhatsApp (`com.whatsapp`) and WhatsApp Business (`com.whatsapp.w4b`) media folders (`Images`, `Video`, `Documents`, `Audio`, `Voice Notes`, `Animated Gifs`) across both scoped (`Android/media/...`) and legacy (`WhatsApp/Media/...`) roots. | P0 | `StorageReconcileWorkerTest` |
| `FR-2` | Skip incomplete/in-flight downloads (`IS_PENDING == 1`, `.tmp`/`.part`/`~`, `size == 0`, or size delta across 2 checks 750ms apart). | P0 | `PartialFileGuardTest` |
| `FR-3` | Correlate incoming media-bearing `MessagingStyle` notifications against newly added files via `GroupAttributionEngine`; route `confidence >= 0.70` to `Synapse.WA/Groups/<SanitizedGroup>/` and `< 0.70` (or muted/silent/ambiguous) to `Synapse.WA/Unsorted/`. | P0 | `GroupAttributionEngineTest` |
| `FR-4` | Execute SHA-256 copy-then-verify by default with content-addressed deduplication; support opt-in Move Mode with explicit warning modal that moving removes WhatsApp's local file reference. | P0 | `StorageSorterTest` |
| `FR-5` | Support manual reassignment of `Unsorted` or misattributed items to any known group chat and persist a `LearnedAttributionHint`. | P1 | `GroupFilesViewModelTest` |
| `FR-6` | Ingest `com.whatsapp` / `com.whatsapp.w4b` notifications via `NotificationListenerService`, deduplicate updates, update `Chat.lastActiveAtMs`, and feed transient attribution cache without storing message bodies. | P0 | `NotificationIngestorTest` |
| `FR-7` | Classify spam/advertising chats via `SpamClassifier` (precompiled regex/keyword rule packs, unknown-sender + URL signal, allowlist override, user-editable rules) and enqueue `PENDING` items into `junk_queue`. | P0 | `SpamClassifierTest` |
| `FR-8` | Evaluate `TtlRuleEngine` with injectable `Clock` (promotional items > N days, inactive DMs > M days, respecting allowlist/pinned exemptions) to populate `junk_queue` `PENDING` candidates without ever triggering deletion. | P0 | `TtlRuleEngineTest` |
| `FR-9` | Enforce the Cleanup Safety Gate: per-chat checkboxes, dry-run toggle, `maxChatsPerRun` cap (default 10, max 25), ~1.2s `DitheredHoldButton` confirmation producing a single-use `ConfirmToken`. | P0 | `SafetyGateProofTest`, `CleanupDockUiTest` |
| `FR-10` | Drive official WhatsApp chat deletion via event-driven `WhatsAppUiAutomator` state machine using 3-tier selector ladder, post-delete chat list rescan verification, Abort HUD/notification, and fail-closed stop on any unexpected state. | P0 | `FakeWhatsAppAutomationTest` |
| `FR-11` | Record immutable `CleanupRun` + `CleanupItem` audit logs with per-chat status, selector tier used, dry-run flag, and abort diagnostics. | P0 | `CleanupDaoTest` |
| `FR-12` | Provide guided `PermissionOnboarding` for `MANAGE_EXTERNAL_STORAGE` (with SAF + `READ_MEDIA_*` fallback), `POST_NOTIFICATIONS`, Android 13+ "Allow restricted settings", `NotificationListenerService` (`requestRebind`), and `AccessibilityService`. | P0 | `PermissionManagerTest` |

### A.2 Non-Functional Requirements

| ID | Constraint | Measurable Target |
|---|---|---|
| `NFR-1` | Zero network surface | No `INTERNET` permission in final merged APK manifest (`tools:node="remove"` guard). |
| `NFR-2` | Zero message-body retention | Zero columns/keys storing message body text; `PiiRedactingTimberTree` strips/hashes chat titles and numbers in all logs. |
| `NFR-3` | Backup isolation | `android:allowBackup="false"`, `fullBackupContent` and `dataExtractionRules` exclude DB, DataStore, and cache. |
| `NFR-4` | Battery discipline | Zero polling loops, zero manual wakelocks; `ContentObserver` debounced 1500ms; `WorkManager` periodic reconcile (6h) requires `batteryNotLow = true`. |
| `NFR-5` | Main-thread & memory hygiene | StrictMode clean (`ThreadPolicy` + `VmPolicy` in debug); 64 KB streaming I/O buffer (`O(1)` heap for multi-GB video). |
| `NFR-6` | Monochrome visual fidelity | Strict palette `#000000`, `#FFFFFF`, `#1A1A1A`, neutral gray ramp only (every RGB channel equal `R == G == B`); AGSL shader pass < 8ms or auto-fallback to `Canvas`; honor `ANIMATOR_DURATION_SCALE == 0`. |
| `NFR-7` | Accessibility | All interactive controls >= 48dp touch target, meaningful TalkBack `contentDescription` and `stateDescription`, contrast >= 7:1 primary / >= 4.5:1 secondary. |

### A.3 Resolution of Feasibility Issues (Decisions, Trade-Offs, Fallbacks & On-Device Checks)

1. **Group Attribution Without Embedded File Metadata**
   - **Decision**: Real-time `MessagingStyle` notification correlation engine (`GroupAttributionEngine`) using a short-lived metadata ring buffer (`AttributionSignalEntity`, 10-minute TTL) + `MediaStore.Files` `DATE_ADDED` / file `lastModified` matching within window **`[-5_000 ms, +90_000 ms]`**.
   - **Confidence Scoring (`0.0f..1.0f`)**:
     - Time proximity: `<= 10s` (+0.55), `<= 30s` (+0.40), `<= 90s` (+0.25).
     - Media-type alignment (`"Photo"`/`"Image"` -> `IMAGE`, `"Video"` -> `VIDEO`, `"Document"` -> `DOCUMENT`, `"GIF"` -> `GIF`, `"Audio"`/`"Voice message"` -> `AUDIO`/`VOICE_NOTE`): +0.25.
     - Window uniqueness: +0.20 if exactly 1 candidate group notification in window; **-0.25 ambiguity penalty** if `>= 2` distinct groups posted matching media inside the window.
     - Learned hint boost: +0.15 (capped at `1.0f`) when matching `(sourceSubdir, mediaType, hourBucket)` from user manual reassignments.
     - **Decision Threshold**: `>= 0.70f` -> `AUTO_ATTRIBUTED` to `Groups/<GroupName>/`; `< 0.70f` -> `UNSORTED` (`Unsorted/`).
   - **Muted Chats & Disabled Notifications**: Muted chats with disabled notifications or suppressed OS alerts emit zero `StatusBarNotification` events. Those files deterministically land in `UNSORTED` with `attributionReason = NO_NOTIFICATION_SIGNAL` and are surfaced in the Group Files Browser for one-tap manual assignment (which relocates the file and optionally records a `LearnedAttributionHint`).
   - **Trade-offs**: Avoids root/encrypted DB hacks; sacrifices automatic attribution when notifications are off in exchange for zero false-positive folder pollution.

2. **No Symlinks on Shared Storage**
   - **Decision**: Default to **Copy-Then-Verify** (`64 KB` buffered stream -> `<dest>.synapse.tmp` -> streaming SHA-256 + byte-size verify -> atomic rename -> Room `VERIFIED` record). Deduplicate identical SHA-256 files before copying (unless destination file is missing on disk).
   - **Opt-In Move Mode**: Disabled by default (`moveModeEnabled = false`). Enabling requires explicit modal confirmation warning that **Move deletes WhatsApp's original file after SHA-256 verification, causing WhatsApp chat bubbles to show *"Sorry, this media file doesn't exist on your internal storage"*** (WhatsApp loses its local reference). Copy mode never deletes any source file.
   - **Fallback**: Under SAF fallback (when `MANAGE_EXTERNAL_STORAGE` is denied), Move mode is disabled unless SAF delete permission succeeds on the source `DocumentFile`, defaulting back to Copy mode on any failure.

3. **WhatsApp Swipe Archives Instead of Deleting**
   - **Decision**: Drive the real WhatsApp deletion flow via `WhatsAppUiAutomator`:
     1. Launch target package (`com.whatsapp` or `com.whatsapp.w4b`) and confirm `Chats` list is active (navigate up if inside a conversation thread).
     2. Locate chat row by exact normalized title inside the chat `RecyclerView` (scroll down bounded by max 15 pages; check `Pinned` header awareness; check `Archived` only if `includeArchived = true`). If 2+ rows have identical titles in the scanned view, mark `FAILED` (`AMBIGUOUS_DUPLICATE_TITLE`) rather than guessing.
     3. Dispatch `AccessibilityNodeInfo.ACTION_LONG_CLICK` on the row container; assert contextual ActionMode selection toolbar appears.
     4. Tap **Delete** action icon on ActionMode bar OR open **Overflow (`More options`)** -> tap **Delete chat**.
     5. Validate confirmation `AlertDialog`, enforce `"Also delete media"` checkbox state (`false` by default unless explicitly opted in), tap confirm button (`Delete chat` / `Delete`).
     6. **Post-Delete Verification**: Wait for dialog dismissal and `TYPE_WINDOW_CONTENT_CHANGED` settle; rescan visible chat list to verify the chat row no longer appears.
   - **3-Tier Selector Resolution Ladder** (`WhatsAppSelectorRegistry`):
     - Tier 1: `viewIdResourceName` (versioned per package, e.g. `com.whatsapp:id/conversations_row_contact_name`, `com.whatsapp:id/menuitem_conversations_delete`, `android:id/button1`).
     - Tier 2: Localized string & `contentDescription` map (`WhatsAppStringsMap`: `en`, `hi`, `es`, `de`, `fr`, `pt`, `ar`).
     - Tier 3: Validated structural position (clickable list item containing matched title text; rightmost/positive button inside `AlertDialog` button bar; toolbar overflow `ImageButton` at top-end).

4. **`FileObserver` vs `MediaStore ContentObserver` + `WorkManager` Reconcile**
   - **Comparison**: `FileObserver` is non-recursive (breaks across `Sent/`, `Private/`, nested WhatsApp subdirs), fails silently if directories are recreated, and drops events under FUSE/Scoped Storage.
   - **Decision**: **`MediaStore.Files` `ContentObserver`** (`notifyForDescendants = true`, active whenever process/listener is running, coalesced with a `1500ms` debounce) **+** periodic **`WorkManager` `StorageReconcileWorker`** (every `6 hours`, `requiresBatteryNotLow = true`, plus debounced `OneTimeWorkRequest` enqueued on observer triggers with `ExistingWorkPolicy.REPLACE`).
   - **Trade-off**: Zero battery drain from polling or wakelocks; guaranteed catch-up after Doze or process kill via directory walk (which also catches `.nomedia`-hidden folders when `MANAGE_EXTERNAL_STORAGE` is granted).

5. **Storage Access Strategy & On-Device Verification Flags**
   - **Primary**: `MANAGE_EXTERNAL_STORAGE` (`Environment.isExternalStorageManager()`) for direct high-throughput `File` I/O across `Android/media/com.whatsapp/WhatsApp/Media` and `/storage/emulated/0/Synapse.WA/`.
   - **Fallback**: Persisted **SAF tree grant** (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`) paired with `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (and Android 14+ partial-access awareness).
   - **On-Device Verification Flags (Nothing OS / Android 13–16)**:
     1. Verify Nothing OS `DocumentsUI` behavior when requesting `ACTION_OPEN_DOCUMENT_TREE` on `Android/media/com.whatsapp` (some OEM builds hide `Android/` in SAF picker, reinforcing `MANAGE_EXTERNAL_STORAGE` as primary).
     2. Verify exact WhatsApp media root on device (`/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media` vs legacy `/storage/emulated/0/WhatsApp/Media` and `com.whatsapp.w4b`).
     3. Verify `.nomedia` coverage in `Sent/` and `Private/` folders — direct `File` enumeration in `StorageReconcileWorker` handles `.nomedia` folders missed by `MediaStore`.

6. **Service-Level Permissions, Restricted Settings (Android 13+), & Listener Rebind**
   - `BIND_NOTIFICATION_LISTENER_SERVICE` and `BIND_ACCESSIBILITY_SERVICE` are declared strictly as `android:permission="..."` attributes on their respective `<service>` elements in `AndroidManifest.xml`, **never** as `<uses-permission>`.
   - **Sideload Restricted Settings Onboarding**: Android 13+ locks Accessibility and Notification Listener toggles for sideloaded APKs until the user opens App Info (`ACTION_APPLICATION_DETAILS_SETTINGS`) -> `⋮` overflow -> **Allow restricted settings**. Onboarding surfaces a dedicated guided step linking directly to App Info before launching Notification/Accessibility settings.
   - **Listener Rebind**: `SynapseNotificationListener.onListenerDisconnected()` invokes `NotificationListenerService.requestRebind(ComponentName(this, SynapseNotificationListener::class.java))`, backed by `PermissionManager` checking `NotificationManagerCompat.getEnabledListenerPackages()` on `ON_RESUME`.

7. **Distribution & Policy Risk**
   - **Decision**: Scoped exclusively as **personal / sideload distribution** (signed release APK). Google Play Store disallows general `MANAGE_EXTERNAL_STORAGE` file organizers and `AccessibilityService` automation of third-party apps. Documented in §G.3 and `README.md`.

8. **Privacy & Zero Message Body Retention**
   - **Decision**: Never persist message bodies, snippets, or attachment captions anywhere. Store only `chatKey` (deterministic salted/prefixed key), `displayTitle` (required for UI display and WhatsApp row matching), `timestampMs`, `matchedRuleId`, `spamScore`, and `isGroup`. Database and DataStore are excluded from backups (`allowBackup="false"` + `data-extraction-rules.xml`), and `PiiRedactingTimberTree` redacts phone numbers, titles, and paths in logs.

### A.4 Assumed Defaults for Open Questions

| Open Question | Assumed Default | Configurable? |
|---|---|---|
| Destination root folder | `/storage/emulated/0/Synapse.WA/` (`Groups/` and `Unsorted/`) when All-Files granted; user SAF tree root otherwise | Yes (via Settings / SAF) |
| Attribution window & threshold | `[-5s, +90s]`, min confidence `0.70f` | Constant tuned in engine |
| `Storage Saved` metric formula | `duplicateCopiesAvoidedBytes + movedSourceBytesFreed` (shown with breakdown; copy mode adds 0 freed bytes unless duplicates are skipped) | Fixed transparent formula |
| `maxChatsPerRun` | Default `10`, hard ceiling `25` | Yes (`1..25`) |
| Delete WhatsApp chat media checkbox | Leave unchecked (`false`) so `Synapse.WA/Groups/` remains intact | Yes (per-run option, default off) |
| Duplicate chat title handling | Never guess; skip item as `FAILED` (`AMBIGUOUS_DUPLICATE_TITLE`) | Hard safety rule |

---

## B. Layered Architecture, Module Map, DI, Threading & Lifecycles

### B.1 Unidirectional Data Flow & Layer Boundaries

```text
+-------------------------------------------------------------------+
| UI Layer (Jetpack Compose + Material3 Monochrome + AGSL/Canvas)   |
|  Screens <-> ViewModels (StateFlow<UiState>, Channel<Effect>)     |
|     ^                         | (User Hold Gesture Proof ONLY)    |
|     |                         v                                   |
|  Domain Layer (UseCases, Engines, CleanupConfirmationGate)        |
|     |  - GroupAttributionEngine  - SpamClassifier                 |
|     |  - TtlRuleEngine           - FolderNameSanitizer            |
|     |  - CleanupConfirmationGate (mints single-use ConfirmToken)  |
|     v                                                             |
|  Data Layer (Room DB, DataStore, MediaStore/SAF, SHA-256 Copier)  |
|     ^                                                             |
|     |  Events / Tokens                                            |
|  Service Layer (System-Bound & Background Execution)              |
|   - SynapseNotificationListener (Metadata + Rebind)               |
|   - MediaStoreObserver + StorageReconcileWorker (WorkManager)     |
|   - CleanupOrchestrator -> SynapseAccessibilityService / Automator  |
+-------------------------------------------------------------------+
```

### B.2 Package & Module Map (`com.synapse.wa`)

- **Gradle Modules**:
  - `:app` — Main application (`com.synapse.wa`).
  - `:baselineprofile` — Macrobenchmark & Baseline Profile generator (`androidx.baselineprofile` + `MacrobenchmarkRule`).
  - `:fakewhatsapp` (test/debug companion APK or instrumented harness) — Reproduces WhatsApp chat list, long-press ActionMode, overflow menu, and delete confirmation dialogs (including missing-ID and localized variants) for deterministic `WhatsAppUiAutomator` E2E verification.
- **Package Structure (`:app`)**:
  - `com.synapse.wa.core.coroutines` — `@IoDispatcher`, `@DefaultDispatcher`, `@MainDispatcher`, `DispatcherProvider`.
  - `com.synapse.wa.core.time` — Injectable `Clock` (`SystemClockProvider`).
  - `com.synapse.wa.core.result` — `AppResult<T>` (`Success`, `Failure(AppError)`).
  - `com.synapse.wa.core.logging` — `PiiRedactingTimberTree`.
  - `com.synapse.wa.core.di` — `DatabaseModule`, `DataStoreModule`, `DispatcherModule`, `DomainModule`, `SystemModule`.
  - `com.synapse.wa.data.db` — `SynapseDatabase`, entities, DAOs, migrations, converters.
  - `com.synapse.wa.data.prefs` — `SynapsePreferencesDataStore` (Move mode, Dry-run default, Max chats, Reduced motion override, SAF root URI, Attribution salt).
  - `com.synapse.wa.data.storage` — `MediaStoreScanner`, `DirectFileWalker`, `FileHashVerifier` (SHA-256), `MediaFileCopier`, `StorageRootResolver`.
  - `com.synapse.wa.data.repository` — `ChatRepository`, `SortedFileRepository`, `JunkQueueRepository`, `RulesRepository`, `CleanupAuditRepository`.
  - `com.synapse.wa.domain.sanitizer` — `FolderNameSanitizer`.
  - `com.synapse.wa.domain.attribution` — `GroupAttributionEngine`, `AttributionCandidate`.
  - `com.synapse.wa.domain.spam` — `SpamClassifier`, `DefaultSpamRulePack`.
  - `com.synapse.wa.domain.ttl` — `TtlRuleEngine`.
  - `com.synapse.wa.domain.safety` — `ConfirmToken`, `HoldConfirmationProof`, `CleanupConfirmationGate`.
  - `com.synapse.wa.domain.metrics` — `DashboardMetricsUseCase`.
  - `com.synapse.wa.service.permission` — `PermissionManager`, `PermissionSnapshot`.
  - `com.synapse.wa.service.storage` — `MediaStoreContentObserver`, `StorageReconcileWorker`, `WorkScheduler`.
  - `com.synapse.wa.service.notification` — `SynapseNotificationListener`, `NotificationMetadataParser`.
  - `com.synapse.wa.service.accessibility` — `SynapseAccessibilityService`, `WhatsAppUiAutomator`, `WhatsAppSelectorRegistry`, `WhatsAppStringsMap`, `CleanupOrchestrator`, `CleanupAbortOverlayController`, `CleanupNotificationHelper`.
  - `com.synapse.wa.ui.theme` — `SynapseColor`, `SynapseType`, `SynapseShape`, `SynapseMotion`, `SynapseTheme`.
  - `com.synapse.wa.ui.shaders` — `DotLatticeShader`, `DitheredHoldShader`, `ShaderCapabilities`, `FrameBudgetMonitor`.
  - `com.synapse.wa.ui.components` — `DotMatrixMetricTile`, `DitheredHoldButton`, `LightSwitchToggle`, `DarkGlassButton`, `DotBorderButton`, `SpinningBorderButton`, `SlidingTextButton`, `TerminalBootLog`, `TopUtilityStrip`.
  - `com.synapse.wa.ui.navigation` — `SynapseNavHost`, `SynapseDestination`.
  - `com.synapse.wa.ui.screen.*` — `dashboard`, `cleanup`, `rules`, `files`, `onboarding`, `runlog`.

### B.3 Threading Model & Service Lifecycles

- **Database & File I/O**: Strictly `@IoDispatcher` (`Dispatchers.IO`); Room queries suspend or return `Flow` off main thread.
- **Regex / Attribution / Hashing**: `@DefaultDispatcher` (`Dispatchers.Default`) or `@IoDispatcher` for streaming I/O + `MessageDigest.getInstance("SHA-256")`.
- **UI State & Accessibility Actions**: `@MainDispatcher` only for Compose UI state collection and `AccessibilityService` root/node inspection handoff (`performAction` calls dispatched swiftly without blocking main thread).
- **`SynapseNotificationListener`**: OS-bound lifecycle; delegates immediately via `SupervisorJob() + defaultDispatcher` (`CoroutineScope` cancelled in `onDestroy()`); zero `GlobalScope`. Calls `requestRebind` on `onListenerDisconnected()`.
- **`SynapseAccessibilityService`**: OS-bound lifecycle; remains passive (minimal event cost: inspects `windowStateChanged` / `windowContentChanged` only while `CleanupOrchestrator.isRunning == true`, immediately returning on `IDLE`).
- **`StorageReconcileWorker`**: `HiltWorker` (`@AssistedInject`); `PeriodicWorkRequest` every 6h (`BatteryNotLow`) + debounced `OneTimeWorkRequest` from `MediaStoreContentObserver`. Resumable/idempotent via Room unique path & SHA-256 checks.

---

## C. Room Schema (`SynapseDatabase`, v1)

- `exportSchema = true` (JSON schemas exported to `app/schemas/com.synapse.wa.data.db.SynapseDatabase/`).
- **Migration Strategy**: `fallbackToDestructiveMigration()` is **strictly prohibited**. Every schema bump requires an explicit `Migration(v, v+1)` registered on `Room.databaseBuilder` and verified by `MigrationTestHelper`.

### C.1 Tables & Indexes

1. **`chats`** (`ChatEntity`)
   - `chat_key: String` (PK — `"$sourcePackage:${if (isGroup) "G" else "D"}:${sha256Prefix(normalizedTitle)}"`)
   - `source_package: String` (`com.whatsapp` | `com.whatsapp.w4b`)
   - `display_title: String` (exact WhatsApp UI title, NFC-normalized)
   - `normalized_title: String` (lowercase trimmed NFC for matching)
   - `is_group: Boolean`
   - `is_allowlisted: Boolean` (default `false`)
   - `is_pinned_exempt: Boolean` (default `false`)
   - `last_active_at_ms: Long`
   - `created_at_ms: Long`
   - `updated_at_ms: Long`
   - *Indexes*: `(source_package, normalized_title)`, `(is_group)`, `(is_allowlisted)`, `(last_active_at_ms)`.

2. **`sorted_files`** (`SortedFileEntity`)
   - `id: Long` (PK autoGenerate)
   - `source_uri: String` (unique canonical URI/path key)
   - `source_path: String`
   - `dest_path: String`
   - `group_chat_key: String?` (FK -> `chats.chat_key`, `ON DELETE SET NULL`)
   - `assigned_group_title: String` (`"Unsorted"` or group display title)
   - `sanitized_folder_name: String`
   - `media_type: MediaType` (`IMAGE|VIDEO|DOCUMENT|AUDIO|VOICE_NOTE|GIF`)
   - `size_bytes: Long`
   - `sha256: String`
   - `is_duplicate_skipped: Boolean`
   - `is_moved_source_deleted: Boolean`
   - `attribution_status: AttributionStatus` (`AUTO_ATTRIBUTED|MANUAL_ASSIGNED|UNSORTED`)
   - `attribution_confidence: Float`
   - `attribution_reason: String`
   - `source_modified_at_ms: Long`
   - `sorted_at_ms: Long`
   - `verify_status: VerifyStatus` (`PENDING|VERIFIED|FAILED`)
   - *Indexes*: `UNIQUE(source_uri)`, `(sha256)`, `(group_chat_key)`, `(attribution_status)`, `(verify_status)`.

3. **`junk_queue`** (`JunkQueueEntity`)
   - `id: Long` (PK autoGenerate)
   - `chat_key: String` (FK -> `chats.chat_key`, `ON DELETE CASCADE`)
   - `source_package: String`
   - `chat_title_snapshot: String`
   - `is_group: Boolean`
   - `status: JunkStatus` (`PENDING|SELECTED|DELETED|FAILED|SKIPPED`)
   - `matched_rule_id: String`
   - `matched_rule_label: String`
   - `spam_score: Float`
   - `trigger_source: TriggerSource` (`SPAM_CLASSIFIER|TTL_PROMO|TTL_INACTIVE_DM`)
   - `last_message_timestamp_ms: Long`
   - `queued_at_ms: Long`
   - `updated_at_ms: Long`
   - *Indexes*: `(chat_key, status)`, `(status, queued_at_ms)`. Enforces max 1 active (`PENDING`/`SELECTED`) entry per `chat_key` in DAO `@Transaction`.

4. **`spam_rules`** (`SpamRuleEntity`)
   - `rule_id: String` (PK)
   - `name: String`
   - `pattern: String`
   - `is_regex: Boolean`
   - `weight: Float` (`0.0f..1.0f`)
   - `is_enabled: Boolean`
   - `is_built_in: Boolean`
   - `match_count: Long`
   - `updated_at_ms: Long`

5. **`ttl_rules`** (`TtlRuleEntity`)
   - `rule_id: String` (PK)
   - `name: String`
   - `target_type: TtlTargetType` (`PROMO_FLAGGED|INACTIVE_DM`)
   - `retention_days: Int`
   - `is_enabled: Boolean`
   - `exclude_allowlisted: Boolean`
   - `exclude_pinned: Boolean`
   - `updated_at_ms: Long`

6. **`learned_attribution_hints`** (`LearnedAttributionHintEntity`)
   - `id: Long` (PK autoGenerate)
   - `source_subdir: String`
   - `media_type: MediaType`
   - `hour_bucket: Int` (`0..23`)
   - `target_chat_key: String` (FK -> `chats.chat_key`, `ON DELETE CASCADE`)
   - `hit_count: Int`
   - `last_used_at_ms: Long`
   - *Indexes*: `UNIQUE(source_subdir, media_type, hour_bucket, target_chat_key)`.

7. **`attribution_signals`** (`AttributionSignalEntity`)
   - Metadata-only transient buffer (no message body): `id: Long`, `chat_key: String`, `chat_title: String`, `source_package: String`, `is_group: Boolean`, `media_type_hint: MediaType?`, `posted_at_ms: Long`, `expires_at_ms: Long`.
   - *Indexes*: `(posted_at_ms)`, `(expires_at_ms)`.

8. **`cleanup_runs`** (`CleanupRunEntity`)
   - `run_id: String` (PK UUID)
   - `started_at_ms: Long`
   - `finished_at_ms: Long?`
   - `is_dry_run: Boolean`
   - `confirm_token_digest: String`
   - `requested_count: Int`
   - `deleted_count: Int`
   - `failed_count: Int`
   - `skipped_count: Int`
   - `status: CleanupRunStatus` (`RUNNING|COMPLETED|ABORTED_USER|ABORTED_UNEXPECTED_SCREEN|ABORTED_SYSTEM_INTERRUPT|FAILED`)
   - `abort_reason: String?`

9. **`cleanup_items`** (`CleanupItemEntity`)
   - `id: Long` (PK autoGenerate)
   - `run_id: String` (FK -> `cleanup_runs.run_id`, `ON DELETE CASCADE`)
   - `queue_item_id: Long?` (FK -> `junk_queue.id`, `ON DELETE SET NULL`)
   - `chat_key: String`
   - `chat_title_snapshot: String`
   - `source_package: String`
   - `outcome: CleanupItemOutcome` (`PENDING|DELETED|DRY_RUN_VERIFIED|FAILED|SKIPPED|ABORTED`)
   - `selector_tier_used: SelectorTier` (`VIEW_ID|LOCALIZED_TEXT|STRUCTURAL|NONE`)
   - `failure_reason: String?`
   - `attempted_at_ms: Long`
   - `duration_ms: Long`
   - *Indexes*: `(run_id)`, `(queue_item_id)`.

### C.2 Core DAO Query Surface

- `ChatDao`: `upsertChat`, `observeKnownGroups()`, `observeAllowlisted()`, `setAllowlisted(chatKey, allow)`, `setPinnedExempt(chatKey, exempt)`, `findInactiveDms(cutoffMs)`, `getByKey(chatKey)`.
- `SortedFileDao`: `findBySourceUri(uri)`, `findVerifiedBySha256(sha256)`, `insertOrReplace(file)`, `observeByFolder()`, `observeUnsorted()`, `observeStorageSavedBytes()`, `reassignFile(fileId, chatKey, title, folder, destPath, status)`.
- `JunkQueueDao`: `enqueueIfAbsent(item)` (`@Transaction` checking active `PENDING`/`SELECTED`), `observeQueue()`, `observePendingCount()`, `observeAdsFlaggedCount()`, `setSelection(id, selected)`, `selectAllPending(selected)`, `updateStatusBatch(ids, status, nowMs)`, `markSkippedAndAllowlist(id, chatKey)` (`@Transaction`).
- `RulesDao`: `observeSpamRules()`, `getEnabledSpamRules()`, `upsertSpamRule()`, `toggleSpamRule()`, `incrementRuleMatch(ruleId)`, `observeTtlRules()`, `getEnabledTtlRules()`, `upsertTtlRule()`.
- `AttributionSignalDao`: `insertSignal()`, `findCandidatesInWindow(startMs, endMs, pkg)`, `pruneExpired(nowMs)`, `findLearnedHints(subdir, mediaType, hourBucket)`, `upsertLearnedHint()`.
- `CleanupAuditDao`: `insertRun()`, `finalizeRun()`, `insertItem()`, `observeRunsWithItems()`, `getRunDetails(runId)`.

---

## D. Component Specifications & Signatures

### D.1 `FolderNameSanitizer`

```kotlin
interface FolderNameSanitizer {
    fun sanitize(rawTitle: String, disambiguatorKey: String? = null): String
    fun ensureSafeChild(rootDir: File, folderName: String, fileName: String): AppResult<File>
}
```

- Strips `/ \ : * ? " < > |`, ASCII control characters (`0x00..0x1F`, `0x7F`), and Unicode Bidi/override characters (`U+202A..U+202E`, `U+2066..U+2069`).
- Collapses repeated dots (`..` -> `.`), trims leading/trailing dots and whitespace, maps Windows/exFAT reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`) to `"_Chat"`.
- Truncates safely to 64 UTF-8 code-unit budget before optional collision suffix ` [xxxx]` (4 hex chars of SHA-256 of `chatKey` when distinct groups collide on the same sanitized folder name).
- Defaults blank result to `"Unnamed_Group"`.
- Path traversal guard: `ensureSafeChild` verifies `candidate.canonicalPath.startsWith(rootDir.canonicalPath + File.separator)`.

### D.2 `StorageWatcher`, `StorageReconcileWorker` & `MediaFileCopier`

```kotlin
interface MediaSorter {
    suspend fun reconcileAll(trigger: ReconcileTrigger): AppResult<ReconcileSummary>
    suspend fun sortSingleCandidate(candidate: MediaCandidate): AppResult<SortedFileEntity>
    suspend fun reassignFile(fileId: Long, targetGroup: ChatEntity): AppResult<SortedFileEntity>
}
```

- **Partial-File Guard**: Before hashing or copying, confirm `(isPending == 0)`, `!name.endsWith(".tmp") && !name.endsWith(".part")`, `sizeBytes > 0`, and `sizeCheck1 == sizeCheck2` across a `750ms` delay.
- **Deduplication & Copy-Then-Verify**:
  1. Skip if `SortedFileDao.findBySourceUri(uri)` already has `verifyStatus == VERIFIED` and destination file exists.
  2. Stream source via `64 KB` buffer computing SHA-256 (`sourceSha256`).
  3. Query `SortedFileDao.findVerifiedBySha256(sourceSha256)`. If an identical verified file already exists on disk in the target group folder, record `isDuplicateSkipped = true` (`duplicateCopiesAvoidedBytes += sizeBytes`) without duplicating bytes.
  4. Otherwise stream-copy to `<dest>.synapse.tmp`, compute destination SHA-256 + byte count, verify `destSha256 == sourceSha256 && destBytes == sourceBytes`, atomically rename to `<dest>`, persist `SortedFileEntity(verifyStatus = VERIFIED)`.
  5. Only if `moveModeEnabled == true` AND `verifyStatus == VERIFIED`: delete source file and set `isMovedSourceDeleted = true`.
- **Storage Saved Metric**:
  `storageSavedBytes = SUM(CASE WHEN is_duplicate_skipped = 1 OR is_moved_source_deleted = 1 THEN size_bytes ELSE 0 END) WHERE verify_status = 'VERIFIED'`.

### D.3 `GroupAttributionEngine`

```kotlin
interface GroupAttributionEngine {
    suspend fun attribute(
        candidate: MediaCandidate,
        recentSignals: List<AttributionSignalEntity>,
        learnedHints: List<LearnedAttributionHintEntity>,
    ): AttributionDecision
}

data class AttributionDecision(
    val chatKey: String?,
    val groupTitle: String,
    val status: AttributionStatus,
    val confidence: Float,
    val reason: String,
)
```

- Window: `[candidateTimeMs - 90_000L, candidateTimeMs + 5_000L]`.
- Filters `recentSignals` to `isGroup == true` (DMs default to `"Unsorted"` or opt-in DM sorting disabled by spec since spec sorts *incoming group media*).
- Computes deterministic score per candidate group; subtracts `0.25f` if `distinctGroupsInWindow >= 2`; selects max-score candidate if `>= 0.70f`, else returns `AttributionDecision(null, "Unsorted", UNSORTED, bestScore, reason)`.

### D.4 `NotificationMetadataParser` & `SpamClassifier`

```kotlin
data class TransientNotificationSignal(
    val dedupeKey: String,
    val chatKey: String,
    val sourcePackage: String,
    val displayTitle: String,
    val isGroup: Boolean,
    val senderSaltedHash: String,
    val timestampMs: Long,
    val mediaTypeHint: MediaType?,
    val transientTextForClassificationOnly: String,
    val hasExternalLink: Boolean,
    val isUnknownSenderHeuristic: Boolean,
)

interface SpamClassifier {
    fun classify(
        signal: TransientNotificationSignal,
        rules: List<SpamRuleEntity>,
        isAllowlisted: Boolean,
    ): SpamClassificationResult
}
```

- **Default Rule Pack**:
  - `promo_keywords` (weight `0.45`): `\b(offer|discount|promo|promotional|sale|flat\s+\d+%|cashback|coupon|limited\s+time|deal\s+of\s+the\s+day)\b`
  - `prize_scam` (weight `0.60`): `\b(congratulations|you\s+won|claim\s+now|free\s+gift|lucky\s+winner|instant\s+loan|guaranteed\s+returns)\b`
  - `cta_urgency` (weight `0.35`): `\b(click\s+here|tap\s+link|subscribe\s+now|reply\s+stop|opt\s+out|unsubscribe)\b`
  - `unknown_sender_link` (weight `0.40`): triggered when `hasExternalLink && isUnknownSenderHeuristic` (e.g., sender title matches phone number pattern `^\+?\d[\d\s\-()]{6,}$` or unsaved business/short-code header + contains `https?://|wa\.me/|bit\.ly/|tinyurl\.com/`).
- **Allowlist & False-Positive Control**: If `isAllowlisted == true`, returns `score = 0f, isSpam = false`. Flag threshold: `totalScore >= 0.65f`. `transientTextForClassificationOnly` is never copied into any entity, state, or log.
- **Deduplication**: `SynapseNotificationListener` keeps a bounded LRU cache (`LinkedHashMap` size 256) of `(sbn.key, postTime, contentDigest)` to ignore WhatsApp summary re-posts and identical updates.

### D.5 `TtlRuleEngine`

```kotlin
interface TtlRuleEngine {
    suspend fun evaluate(nowMs: Long = clock.millis()): AppResult<Int>
}
```

- Uses injected `java.time.Clock` (deterministic testing).
- Rejects clock regressions cleanly (`if (chat.lastActiveAtMs > nowMs) skip`).
- Rules:
  - `PROMO_FLAGGED`: chats previously flagged by `SpamClassifier` or matching promotional tags whose `lastActiveAtMs < nowMs - retentionDays * 86_400_000L` (re-queues as `PENDING` if previously `SKIPPED` past TTL or bumps priority).
  - `INACTIVE_DM`: non-group (`isGroup == false`), non-allowlisted, non-pinned chats with `lastActiveAtMs < nowMs - retentionDays * 86_400_000L`.
- Output: Inserts `JunkQueueEntity(status = PENDING)` ONLY. Zero coupling to `CleanupOrchestrator` or `ConfirmToken`.

---

## E. Cleanup Safety Gate & Accessibility Execution

### E.1 Safety Gate Proof Architecture

```text
[Rules / SpamClassifier / TtlRuleEngine] ──(ONLY writes)──> [junk_queue (PENDING)]
                                                                   │
                                                                   ▼
[CleanupDockScreen] (User checks items + holds 1200ms DitheredHoldButton)
        │
        │  produces HoldConfirmationProof (UI-only package/method boundary)
        ▼
[CleanupConfirmationGate.mintToken(proof, selectedIds, isDryRun, maxChats)]
        │
        │  mints single-use ConfirmToken (UUID, expiry=+120s, SHA-256 digest)
        ▼
[CleanupOrchestrator.execute(token: ConfirmToken)]
        │
        │  consumes token once -> drives WhatsAppUiAutomator
        ▼
[WhatsAppUiAutomator] (event-driven state machine, per-chat verification, Abort HUD)
```

- **Hard Guarantee**:
  - `ConfirmToken` constructor is `internal` inside `domain.safety`, with `CleanupConfirmationGate` requiring a `HoldConfirmationProof` whose factory enforces `holdDurationMs >= 1_200L` and `heldOnUiThreadMarker`.
  - No `Worker`, `NotificationListenerService`, `TtlRuleEngine`, or `SpamClassifier` imports `CleanupConfirmationGate` or `ConfirmToken`.
  - `CleanupOrchestrator.execute(token)` validates:
    1. `!token.isConsumed()` (atomic compare-and-set to `true`).
    2. `clock.millis() <= token.expiresAtMs`.
    3. `token.targetQueueIds.size in 1..maxChatsPerRun` (hard max `25`).
    4. All target IDs currently exist in `junk_queue` in `SELECTED` (or `PENDING`) state.

### E.2 `WhatsAppUiAutomator` State Machine & Failure Matrix

```text
IDLE ─(Valid Token)─> LAUNCHING_WHATSAPP
  │                      │
  │                      ▼ (App foregrounded & Chats tab confirmed)
  │                 SCAN_CHAT_LIST
  │                      │
  ├─(More items)─────────┼─(Match unique row)──> LONG_PRESS_SELECT
  │                      │                            │
  │                      │                            ▼ (ActionMode verified)
  │                      │                       OPEN_DELETE_ACTION
  │                      │                            │
  │                      │                            ▼ (Confirm dialog verified)
  │                      │                       CONFIRM_DELETE (skipped if dry-run!)
  │                      │                            │
  │                      │                            ▼ (Rescan chat list: row absent)
  │                      └─────────────────────── VERIFY_REMOVED -> NEXT_ITEM
  │
  └─(Unexpected screen / Lockscreen / Foreign package / Abort tap / Timeout)
       └─> ABORT_RUN (mark remaining PENDING, finalize CleanupRun audit log, release HUD)
```

**Failure Handling Matrix**:

| Condition | Detection | Behavior |
|---|---|---|
| Unexpected foreground app (phone call, launcher, notification shade) | `rootInActiveWindow?.packageName !in setOf(targetPkg, "android")` | Immediate `ABORTED_SYSTEM_INTERRUPT`, stop loop, remaining items stay `PENDING`. |
| Unexpected WhatsApp screen (Status/Calls/Settings/Inside Chat) | Screen detector checks chat list container + tab indicators | Attempt max 1 `GLOBAL_ACTION_BACK` ONLY if inside chat during initial nav; if still unexpected, immediate `ABORTED_UNEXPECTED_SCREEN`. |
| Screen off / Keyguard locked | `KeyguardManager.isKeyguardLocked` or `!PowerManager.isInteractive` | Immediate `ABORTED_SYSTEM_INTERRUPT`. |
| View IDs changed (WhatsApp update) | Tier 1 `viewId` returns empty | Seamless fallback to Tier 2 (`WhatsAppStringsMap` text/contentDescription) -> Tier 3 (structural `RecyclerView`/ActionMode/`android:id/button1`). If Tier 3 fails, fail item/abort safely. |
| Locale mismatch | Tier 2 finds no localized label | Falls back to Tier 3 structural heuristic (`AlertDialog` positive button, toolbar action icon). |
| Chat not found after max scroll (15 swipes) | End of list reached or 2 identical scroll frames | Mark chat `FAILED` (`CHAT_NOT_FOUND`), proceed safely to next selected item. |
| Duplicate visible chat titles | `matches.size > 1` | Mark chat `FAILED` (`AMBIGUOUS_DUPLICATE_TITLE`), never guess. |
| Persistent Abort tapped (HUD or Notification) | `abortFlag.compareAndSet(false, true)` | Cancel active step immediately, mark remaining `PENDING`, finalize `ABORTED_USER`. |

---

## F. UI/UX Spec — Cyber-Tactical Monochrome for Nothing OS & ThreeUI Mapping

### F.1 Design Tokens (Strict Monochrome — Zero Hues)

| Token Name | Hex | Role |
|---|---|---|
| `PitchBlack` | `#000000` | Primary scaffold background |
| `Obsidian` | `#0D0D0D` | Recessed terminal/log well |
| `CarbonCard` | `#1A1A1A` | Primary card & dock surface |
| `GraphiteBorder` | `#262626` | Hairline 1dp card borders |
| `SlateMuted` | `#333333` | Inactive tracks, lattice rest dots |
| `AshDivider` | `#525252` | Technical tick marks, secondary borders |
| `SteelSecondary` | `#737373` | Muted telemetry metadata |
| `SilverLabel` | `#A3A3A3` | Secondary labels (>= 4.5:1 on `#1A1A1A`) |
| `BoneAccent` | `#D4D4D4` | High-contrast secondary text |
| `PureWhite` | `#FFFFFF` | Primary ink, inverted emphasis fills, active pulses |

- **Typography**:
  - `DisplayDot` (`Doto` OFL, fallback `DotGothic16` OFL -> `FontFamily.Monospace`): Dashboard metric numerals (`36.sp`–`44.sp`), screen headers (`20.sp`–`24.sp`, uppercase tracked `1.5.sp`).
  - `PixelLabel` (`DotGothic16` OFL -> `FontFamily.Monospace`): Badges, rule tags, status readouts (`11.sp`–`12.sp`).
  - `TelemetryMono` (`Space Mono` OFL -> `FontFamily.Monospace`): Body text, timestamps, run logs, button labels (`12.sp`–`14.sp`).
- **Shapes**: Sharp tactical corners (`2.dp`–`4.dp` for cards/buttons, `0.dp` for terminal wells, `999.dp` only for Halvorsen pill chips & dot pulses).

### F.2 Screens

1. **Dashboard (`dashboard`)**:
   - Full-bleed **Tideform / Predictive Arc** dot-lattice AGSL `RuntimeShader` reacting to touch coordinates & ripple ignitions (`Canvas` fallback if jank/unsupported).
   - **Top OS Utility Strip** (`sublevel.studio` / `Pixel Terminal` style): Status dot-pulse (`LISTENER: ACTIVE`, `ACCESSIBILITY: ARMED`), quick navigation cells.
   - **3 Hero Metric Tiles** (and ONLY 3 metrics per spec):
     1. `STORAGE SAVED` (formatted MB/GB with dot-matrix count-up + dedup/moved subtitle)
     2. `ADS FLAGGED` (total flagged in queue + today delta)
     3. `CHATS PENDING DELETION` (current `PENDING`/`SELECTED` count + quick jump to Cleanup Dock)
   - **Terminal Boot / Diagnostic Readout**: 4–6 line live `CRT Terminal` telemetry log (zero PII) + quick launch bar.
2. **Cleanup Dock (`cleanup`)**:
   - Header bar: Dry-Run `LightSwitch` rocker toggle, `Select All`, `Max/Run: 10` indicator, `Selected X / 10`.
   - Scrollable `JunkQueue` checklist: 48dp+ touch rows with custom square tactical checkbox, chat title, trigger rule badge (inverted white chip on high-score spam), age (`N days`), score, and `"ALLOWLIST / SKIP"` action.
   - Anchored bottom **Dithered Hold Dock**: `EXECUTE CLEANUP [N]` (or `DRY RUN SIMULATION [N]`) `DitheredHoldButton` (~1200ms continuous hold with 4x4 Bayer ordered dither shader fill; releasing early snaps back with spring rebound).
3. **Rules (`rules`)**:
   - Two tabs (`SPAM RULES` | `TTL RULES`): toggle switches (`LightSwitch`), regex/keyword editor dialog, unknown-sender link weight slider, TTL day selectors (`7d / 14d / 30d / 60d / 90d`) + `"EVALUATE TTL NOW"` `SpinningBorderButton` + Allowlist manager.
4. **Group Files Browser (`files`)**:
   - Modular cell grid (`sublevel.studio` / `Foldwork` grid) of `Groups/[Name]` folders + `Unsorted` pinned top cell with badge count.
   - Folder drill-down with SHA-256 verified badge, size, attribution confidence %, and one-tap **Reassign to Group** sheet for `Unsorted` files.
   - Opt-in Move Mode toggle inside top utility drawer with high-stakes warning modal.
5. **Permissions Onboarding (`onboarding`)**:
   - Step-by-step tactical checklist:
     1. Storage Access (`MANAGE_EXTERNAL_STORAGE` -> All Files fallback -> SAF Tree Picker)
     2. Post Notifications (`POST_NOTIFICATIONS`)
     3. Sideloaded Restricted Settings (`ACTION_APPLICATION_DETAILS_SETTINGS` + visual 3-step guide)
     4. Notification Listener (`ACTION_NOTIFICATION_LISTENER_SETTINGS` + rebind check)
     5. Accessibility Service (`ACTION_ACCESSIBILITY_SETTINGS`)
   - Auto-refreshes via `LifecycleEventEffect(Lifecycle.Event.ON_RESUME)`.
6. **Run Log (`runlog`)**:
   - Expandable `CleanupRun` timeline (`Halvorsen Proof` inset cards) showing run ID, dry-run/live badge, counts, selector tiers used, and per-chat item outcomes.

### F.3 Motion Specification & Reduced Motion

- **Standard Dock & Card Spring**: `spring(dampingRatio = 0.7f, stiffness = 500f)` (for menu expand, item check transition, and item removal/collapse).
- **Tactile Rocker (`LightSwitch`)**: `spring(dampingRatio = 0.65f, stiffness = 420f)`.
- **Metric Count-Up**: `tween(durationMillis = 650, easing = FastOutSlowInEasing)` on numeric deltas.
- **Dithered Hold**: Linear `1200ms` charge while pressed; `spring(0.75f, 600f)` snap-back on early release.
- **Reduced Motion**: Query `Settings.Global.ANIMATOR_DURATION_SCALE == 0f` (and user preference). When active: disable AGSL continuous time animation (render static lattice), replace springs with `snap()`, replace typing/sliding animations with immediate crisp state swaps, and make `DitheredHoldButton` fill step deterministically at 1200ms without jitter/scanlines.

### F.4 ThreeUI -> Synapse.WA Native Mapping Table

| ThreeUI Reference | Synapse.WA Component | Native Implementation Technique (API 33+) | Reduced-Motion / Jank / Unsupported Fallback |
|---|---|---|---|
| **sublevel.studio** (`/landing-pages/sublevel-studio-landing-page`) | Dashboard Shell, Modular Cells & Floating Utility Dock | Sharp `1.dp` `#262626` modular cell grid, `CarbonCard` `#1A1A1A` panels, bottom/top floating dock with active inverted cell | Static flat grid with crisp `#262626` borders (zero elevation/blur cost) |
| **Foldwork** (`/hero/foldwork`) | Group Files Browser Grid & Divided Header | Compose `Canvas` perspective hairline grid (`#262626`) behind split-aligned Doto header and folder tiles | Static `#1A1A1A` flat cell grid without perspective grid lines |
| **Meridian Slow Matter** (`/hero/meridian-slow-matter`) | Storage Saved Telemetry Card & Mode Selector | Technical micro-telemetry tags (`SHA-256 VERIFIED`, `MODE: COPY`), phase selector pills (`COPY` / `MOVE`) | Static monochrome pill selector; identical layout |
| **Quadrix** (`/hero/quadrix`) | Rule Pack / Diagnostics Status Grid | Live 4x4 monochrome pixel status matrix (`Canvas` rects) reflecting active rules & queue density | Static 4x4 status dots without frame tick |
| **Halvorsen** (`/landing-pages/halvorsen-landing-page`, Proof Panel, Arrow Pill) | Neutral Grey Ramp, Run Log Inset Metrics & Navigation Pills | Single neutral gray ramp (`#000000`–`#FFFFFF`), inset `Obsidian` `#0D0D0D` metric wells, bone `#FFFFFF` capsule pills with inverted black arrow disc | Static contrast cards without pointer-lit rim |
| **Tideform Phase Field** (`/backgrounds/tideform/tideform`) | Dashboard Background Dot Lattice | **AGSL `RuntimeShader`** rendering procedural dot lattice with touch-originated radial luminance crest (`#333333` -> `#FFFFFF` greyscale only) | Compose **`Canvas` Dot Lattice** (`drawCircle` grid, static crest or disabled animation if `frameTime > 8ms` for 5 frames or `reducedMotion`) |
| **Predictive Arc** (`/backgrounds/predictive-arc/*`) | Cleanup Processing Signal Indicator & Halftone Divider | **AGSL** halftone dot-matrix wave (`6px` grid, grayscale pulse) during active scans / runs | `Canvas` static stepped dot-matrix progress bar |
| **CRT — Terminal / Cinematic** (`/backgrounds/crt/terminal`, `cinematic`) | Dashboard Boot Log & Run Log Header | Typed monospace log lines (`Space Mono`) + subtle scanline/grille `Canvas` overlay + 1px registration corner marks | Immediate full-text log lines with no scanline pass |
| **Shader Buttons — Dithered Hold** (`/buttons/star-portal/dither-hold`) | Cleanup Dock `"EXECUTE CLEANUP"` Gate | **AGSL `RuntimeShader`** 4x4 Bayer ordered dither progressive `#FFFFFF` fill over `#1A1A1A` while pressed (`1200ms`) + inverted text mask | `Canvas` stepped 4x4 dither rect matrix (guaranteed deterministic fill across API 33+ if shader fails, static progress bar under reduced motion) |
| **Shader Buttons — Light Switch** (`/buttons/star-portal/light-switch`) | Rules / Dry-Run / Move Mode Rocker Switch | Custom `Canvas` + `animateFloatAsState(spring(0.65f, 420f))` molded monochrome rocker with `#FFFFFF` active bevel | Immediate snap state (`OFF` / `ON` text + inverted fill) |
| **Rectangle Buttons — Dark Glass** (`/buttons/rectangle-buttons/dark-pill`) | Secondary Action Buttons (`Allowlist`, `Reassign`) | `#1A1A1A` fill + `1.dp` `#333333` border + subtle diagonal white highlight sweep (`Brush.linearGradient`) | Flat `#1A1A1A` rect with `1.dp` `#525252` border |
| **Rectangle Buttons — Dot Border** (`/buttons/rectangle-buttons/dot-border-button`) | Onboarding / Grant Permission CTA | `Canvas` 4 corner anchor dots (`#FFFFFF`) + animated sequential dashed perimeter stroke on focus/press | Static dashed border with 4 corner dots |
| **Rectangle Buttons — Spinning Border** (`/buttons/rectangle-buttons/spinning-border-button`) | `"RUN RECONCILE"` / `"EVALUATE TTL"` Action CTA | `Brush.sweepGradient` rotating `#FFFFFF` -> `#262626` border beam clipped to `1.5.dp` outline | Solid `1.5.dp` `#FFFFFF` border |
| **Rectangle Buttons — Sliding Text CTA** (`/buttons/rectangle-buttons/sliding-text-cta`) | `"OPEN CLEANUP DOCK"` CTA | `clipToBounds` vertical text slide + alpha crossfade (`spring(0.7f, 500f)`) on press/navigation | Instant crisp label swap |

---

## G. Roadmap, Test Strategy, Risk Register & Verification Plan

### G.1 Milestones

| Milestone | Scope | Acceptance Criteria |
|---|---|---|
| **M0 — Scaffold** | Gradle KTS, version catalog, Hilt app, OFL fonts (`Doto`, `DotGothic16`, `Space Mono`), monochrome tokens | `:app:assembleDebug` succeeds; design token list matches `#000000/#FFFFFF/#1A1A1A`/gray ramp |
| **M1 — Manifest & Onboarding** | Manifest (`MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*`, `POST_NOTIFICATIONS`, `<queries>`, service permissions, no `INTERNET`), `PermissionManager`, onboarding UI | Merged manifest audit shows zero `INTERNET` and proper `BIND_*` service protection; `ON_RESUME` re-checks all permissions |
| **M2 — Storage Sorter** | `MediaStoreContentObserver`, `StorageReconcileWorker`, `PartialFileGuard`, `FolderNameSanitizer`, `GroupAttributionEngine`, SHA-256 copy/move, `SortedFileDao` | Unit + Robolectric/WorkManager tests pass; zero source deletion in copy mode; path traversal fuzz suite 100% green |
| **M3 — Notifications, Spam & TTL** | `SynapseNotificationListener` + `requestRebind`, `SpamClassifier`, `TtlRuleEngine`, `JunkQueueDao`, `RulesDao` | Zero message body persisted in DB or logs; spam + TTL tests pass with fake `Clock`; listener rebind verified |
| **M4 — Monochrome Compose UI & Shaders** | 6 screens + ThreeUI native AGSL/Canvas components + reduced-motion + TalkBack semantics | Compose UI tests pass for Dashboard, Cleanup Dock selection, and Dithered Hold cancel/complete; Design Lint test passes |
| **M5 — Accessibility Safety Gate & Driver** | `ConfirmToken` gate, `CleanupOrchestrator`, `WhatsAppUiAutomator`, selector ladder, Abort HUD/notification, audit logs, `README.md` | Non-UI confirm-token test proves isolation; `FakeWhatsApp` E2E automation tests pass across ID, missing-ID, and localized trees |
| **M6 — Optimization & Hardening** | Lint, Detekt, ktlint, Baseline Profile, Macrobenchmark, StrictMode, AGSL frame-time benchmark, final Go/No-Go audit | Zero Blocker/High findings; all unit/UI/security/design tests green after final edit; Baseline Profile + Macrobenchmark verified |

### G.2 Test Strategy Preview

- **Unit Tests (`test/`)**: `FolderNameSanitizerFuzzTest` (50+ adversarial traversal/Bidi/emoji/Windows-name inputs), `GroupAttributionEngineTest`, `SpamClassifierTableTest`, `TtlRuleEngineClockDstTest`, `ConfirmTokenIsolationTest`, `MonochromeColorLintTest`.
- **Robolectric / Instrumented (`test/` + `androidTest/`)**: Room DAO CRUD + `MigrationTestHelper` schema validation, `StorageReconcileWorker` (`TestListenableWorkerBuilder`), `PermissionManager` state transitions, `PiiRedactingTimberTree` redaction test, `MergedManifestSecurityTest`.
- **Compose UI Tests (`test/` Robolectric + `androidTest/`)**: `DashboardScreenTest`, `CleanupDockHoldGateTest` (short release cancels, >=1200ms hold mints token), `ReducedMotionTest`, `TouchTargetAndSemanticsTest`.
- **FakeWhatsApp Automation Harness**: Dedicated `:fakewhatsapp` module/test harness rendering WhatsApp-equivalent `AccessibilityNodeInfo` hierarchies (with view IDs, without view IDs, localized non-English strings, duplicate titles, archived chats, unexpected screen interrupt) tested deterministically against `WhatsAppUiAutomator`.
- **Performance & Battery**: `Macrobenchmark` startup + Dashboard scroll + AGSL frame budget monitor (`FrameBudgetMonitor` unit & Compose draw verification) + large-file 64 KB streaming copy heap test.

### G.3 Risk Register

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| WhatsApp updates obfuscate/change `viewIdResourceName` | High | Medium | 3-tier selector ladder (`viewId` -> localized text -> structural heuristic) + externalized `WhatsAppSelectorRegistry` + fail-closed abort. |
| Play Store rejects `MANAGE_EXTERNAL_STORAGE` & `AccessibilityService` | Certain | Low (by scope) | Distribution scoped explicitly to personal sideloading (`README.md` clearly notes non-Play Store intent). |
| WhatsApp ToS restricts automated UI actions | Medium | High | Strict user-triggered confirmation, `maxChatsPerRun` cap, dry-run mode, zero background unattended runs, documented user risk disclaimer. |
| Android 13+ sideload locks Accessibility & Notification Listener | Certain | High | Guided onboarding explicitly deep-links to `ACTION_APPLICATION_DETAILS_SETTINGS` for *"Allow restricted settings"* before service screens. |
| Nothing OS `DocumentsUI` blocks SAF `Android/media/com.whatsapp` tree | Medium | Medium | `MANAGE_EXTERNAL_STORAGE` prioritized as primary; SAF fallback targets user-accessible media/Synapse root and surfaces clear diagnostic status. |
| Nothing OS aggressive background process killing (`Battery Optimization`) | Medium | Medium | `requestRebind` on disconnect, `WorkManager` periodic reconcile catch-up, onboarding battery-unrestricted tip. |
