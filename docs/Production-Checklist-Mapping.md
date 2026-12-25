# Synapse.WA — Production Hardening Checklist Mapping (32 Items)

> **Architecture**: Offline-first Android application (`localOffline` default flavor has **zero `INTERNET` permission** via `tools:node="remove"`; `cloudOptIn` is an explicit BYO-key flavor).  
> **Constitution Constraints**: Zero `INTERNET` in `localOffline`, strict monochrome `R == G == B` UI, zero forbidden crypto (`RSA`/`ECB`/`MD5`/`SHA-1`/`DES`/`java.util.Random`), zero destructive Room migrations, honest `N/A` reporting for server-only concerns.

---

## Status Legend

- **Implemented**: Added during this production-hardening pass.
- **Existing**: Already implemented and verified in the codebase.
- **Audited — Pass**: Verified by static inspection in this pass.
- **N/A (Server-Only)**: Not applicable to an offline-first, single-device Android application with no backend server.

---

## Complete 32-Item Mapping

### A. UI/UX & Responsiveness

| # | Checklist Item | Status | Android-Native Implementation / Path | Notes |
|---|---|---|---|---|
| 1 | Debounced search input | Implemented | `app/src/main/java/com/synapse/wa/ui/screen/files/` & `cleanup/` | 300ms coroutine `Flow.debounce` search filtering (owned by `ui-ux-dev`). |
| 2 | Lazy image/thumbnail loading & bounded cache | Implemented | `app/src/main/java/com/synapse/wa/ui/screen/files/GroupFilesScreen.kt` | Async bounded in-memory `LruCache<Bitmap>` with monochrome placeholder (owned by `ui-ux-dev`). |
| 3 | Skeleton loading states | Implemented | `app/src/main/java/com/synapse/wa/ui/components/` | Monochrome `SkeletonLoader` composable respecting `ANIMATOR_DURATION_SCALE == 0` (owned by `ui-ux-dev`). |
| 4 | Optimistic UI updates with rollback | Implemented | `app/src/main/java/com/synapse/wa/ui/screen/` ViewModels | Local state updates immediately and reverts on repository error (owned by `ui-ux-dev`). |
| 5 | Layout shift prevention (CLS-equivalent) | Implemented | `app/src/main/java/com/synapse/wa/ui/screen/` | Fixed `minHeight`/`aspectRatio` constraints and stable `LazyColumn` keys (owned by `ui-ux-dev`). |
| 6 | Responsive layouts (phone vs tablet/foldable) | Implemented | `app/src/main/java/com/synapse/wa/ui/screen/` | `BoxWithConstraints` compact vs expanded layout adaptation (owned by `ui-ux-dev`). |
| 7 | Actionable empty states | Implemented | `app/src/main/java/com/synapse/wa/ui/components/` | Reusable `MonochromeEmptyState` with CTA wired into empty lists (owned by `ui-ux-dev`). |
| 8 | Smooth page transitions (reduced-motion safe) | Implemented | `app/src/main/java/com/synapse/wa/ui/navigation/SynapseNavHost.kt` | Monochrome fade + slide transitions respecting reduced motion (owned by `ui-ux-dev`). |

### B. Data, Caching, Media & Backup

| # | Checklist Item | Status | Android-Native Implementation / Path | Notes |
|---|---|---|---|---|
| 9 | Caching layer (Redis-equivalent) | Implemented | `app/src/main/java/com/synapse/wa/core/cache/LocalLruCache.kt` | Thread-safe in-memory TTL + LRU cache with hit/miss/eviction metrics. See #26 for external Redis server (`N/A`). |
| 10 | Query pagination | Implemented | `app/src/main/java/com/synapse/wa/data/db/` & `data/repository/` | `PageRequest`/`PageResult` LIMIT/OFFSET pagination for `chats`, `sorted_files`, `junk_queue`, `cleanup_runs` with no schema version bump (owned by `data-perf-dev`). |
| 11 | N+1 query elimination | Implemented | `app/src/main/java/com/synapse/wa/data/db/` | Audited DAOs and added batched `IN`/JOIN methods (owned by `data-perf-dev`). |
| 12 | Image optimization (WebP) | Implemented | `app/src/main/java/com/synapse/wa/core/media/WebpPhotoConverter.kt` | Opt-in `WEBP_LOSSY`/`WEBP_LOSSLESS` converter with SHA-256 verification and atomic temp rename; never modifies WhatsApp originals unless explicitly called (owned by `data-perf-dev`). |
| 13 | Idempotency keys for mutating runs | Implemented | `app/src/main/java/com/synapse/wa/core/cache/IdempotencyStore.kt` | Bounded thread-safe registry preventing duplicate cleanup/backup/ingest runs (owned by `data-perf-dev`). |
| 14 | Payload/archive compression | Implemented | `app/src/main/java/com/synapse/wa/core/media/ArchiveCompression.kt` | Stream compression using built-in Deflate/GZIP behind pluggable `CompressionCodec` interface; avoids heavy native Brotli dependency (owned by `data-perf-dev`). |
| 15 | Automated encrypted backups | Implemented | `app/src/main/java/com/synapse/wa/service/backup/AutomatedBackupWorker.kt` | WorkManager `CoroutineWorker` scheduling periodic `.synapsebak` checks with BatteryNotLow/Charging constraints via `ArchiveManager` (owned by `data-perf-dev`). |

### C. Resilience & Fault Tolerance

| # | Checklist Item | Status | Android-Native Implementation / Path | Notes |
|---|---|---|---|---|
| 16 | Rate limiting | Implemented | `app/src/main/java/com/synapse/wa/core/resilience/SlidingWindowRateLimiter.kt` | Thread-safe local per-key sliding-window rate limiter (`draft_generation`, `retry`, `cloud_opt_in`), LRU-bounded key map, fake-clock testable via `TimeProvider`. |
| 17 | Circuit breaker | Implemented | `app/src/main/java/com/synapse/wa/core/resilience/CircuitBreaker.kt` | Thread-safe `CLOSED` / `OPEN` / `HALF_OPEN` breaker with failure threshold, cooldown, half-open success threshold, and optional fallback value. Rethrows `CancellationException`. |
| 18 | Operation timeouts | Implemented | `app/src/main/java/com/synapse/wa/core/resilience/OperationTimeout.kt` | Coroutine `withOperationTimeout` wrapper throwing typed `OperationTimeoutException`, integrating directly with `CircuitBreaker` and fallback. |
| 19 | Automated rollback / transactional recovery | Implemented | `app/src/main/java/com/synapse/wa/core/resilience/RollbackManager.kt` | Snapshot/restore coordinator (`Committed` / `RolledBack` / `RollbackFailed`) for config, rule, and backup mutations. Rethrows `CancellationException`. |

### D. Observability & Diagnostics

| # | Checklist Item | Status | Android-Native Implementation / Path | Notes |
|---|---|---|---|---|
| 20 | Structured PII-redacted logging | Implemented | `app/src/main/java/com/synapse/wa/core/logging/StructuredLogEvent.kt` + `PiiRedactingTimberTree.kt` | Single-line JSON serializer with automatic escaping, sensitive-key masking, and `PiiRedactingTimberTree.redact(...)` scrubbing of phone numbers, chat titles, and quoted snippets. |
| 21 | Distributed-style tracing (OpenTelemetry-compatible) | Implemented | `app/src/main/java/com/synapse/wa/core/observability/LocalTracer.kt` | Local-only spans with `SecureRandom` 128-bit `traceId`, 64-bit `spanId`, `parentSpanId`, duration, status, and redacted attributes in a bounded ring buffer. **Zero network export.** |
| 22 | Latency percentile monitoring (p50/p95/p99/max) | Implemented | `app/src/main/java/com/synapse/wa/core/observability/LatencyTracker.kt` | Bounded per-operation ring buffer computing `count`, `p50Ms`, `p95Ms`, `p99Ms`, and `maxMs` locally in memory. **Zero network export.** |

### E. Security, Cryptography & Compliance

| # | Checklist Item | Status | Android-Native Implementation / Path | Notes |
|---|---|---|---|---|
| 23 | Password/passphrase hashing (Argon2id) | Audited — Pass | `app/src/main/java/com/synapse/wa/crypto/KdfService.kt`, `ArchiveManager.kt` | Bouncy Castle `Argon2BytesGenerator` (`ARGON2_id`, v1.3), 16B `SecureRandom` salt, `m=64 MiB`, `t=3`, `p=1`, strict cost-bounds enforcement on deserialize, `argon2Params.clear()` in `finally`. See Audit Summary below. |
| 24 | SQL injection prevention | Audited — Pass | All 8 `@Dao` files (12 interfaces) | 100% Room compile-time-verified parameterized `@Query` bindings (`:param`). Zero `@RawQuery`, zero string interpolation or concatenation in DAOs. See Audit Summary below. |
| 25 | Encryption at rest & post-quantum hybrid backups | Existing | `app/src/main/java/com/synapse/wa/crypto/` | SQLCipher 4 (`AES-256-CBC` + `HMAC-SHA512`), Android Keystore StrongBox/TEE (`AES-256-GCM`), Envelope v2 AAD, `X25519 + ML-KEM-768/1024`, `Ed25519 + ML-DSA-65`, `XChaCha20-Poly1305`. Verified by `:app:forbiddenCryptoCheck`. |

### F. Server-Only / Distributed Items — Explicitly `N/A`

| # | Checklist Item | Status | Explanation |
|---|---|---|---|
| 26 | External Redis server / cluster | N/A (Server-Only) | Offline-first single-device app with zero `INTERNET` permission in `localOffline`. Replaced locally by `LocalLruCache` (#9) and `SlidingWindowRateLimiter` (#16). |
| 27 | Server-side API key management & rotation | N/A (Server-Only) | App has no backend API or server-side keys. Only the optional `cloudOptIn` flavor supports a user-supplied BYO Gemini key sealed locally in Android Keystore (`FlavorCloudStyleProvider.kt`). |
| 28 | Server-side RBAC (Role-Based Access Control) | N/A (Server-Only) | Single-user personal Android device; no multi-tenant roles or server auth. Local access control uses `BiometricPrompt` + `KEK_BIOMETRIC` and `CleanupConfirmationGate` / `ReplyConsentToken`. |
| 29 | HTTP secure cookies (`HttpOnly`, `Secure`, `SameSite`) | N/A (Server-Only) | App is a native Android client with no HTTP server, browser sessions, or cookie jar (`localOffline` removes `INTERNET`). |
| 30 | Horizontal scaling (multi-node replicas) | N/A (Server-Only) | Runs locally on one user device with an encrypted local SQLite/SQLCipher database; there are no server pods/replicas to scale horizontally. |
| 31 | Stateless server architecture | N/A (Server-Only) | Persistent local state (encrypted Room DB + DataStore + Keystore) is the core requirement of an offline-first Android app. |
| 32 | Load balancing (L4/L7 reverse proxy / ingress) | N/A (Server-Only) | No inbound network listeners or server fleet exist; all processing occurs on-device via coroutines and WorkManager. |

---

## Security Audit Summary (Read-Only)

### 1. Argon2id Audit (`KdfService.kt` & `ArchiveManager.kt`)
- **Algorithm**: Bouncy Castle `Argon2BytesGenerator` with `Argon2Parameters.ARGON2_id`, `ARGON2_VERSION_13`.
- **Salt**: Fresh 16-byte CSPRNG salt per derivation via `java.security.SecureRandom`.
- **Defaults**: `memoryKiB = 65_536` (64 MiB), `iterations = 3`, `parallelism = 1` (meets OWASP recommendations for mobile/offline derivation).
- **Bounds Enforcement**: `Argon2idParams.fromByteArray` enforces `memoryKiB in 32_768..131_072`, `iterations in 2..10`, `parallelism in 1..4` and returns `CryptoError.DowngradeRejected` for out-of-bounds archives.
- **Input Validation**: Rejects empty passphrases and output lengths `< 16` bytes.
- **Zeroization**: `argon2Params.clear()` runs in a `finally` block inside `DefaultKdfService.deriveArgon2id`. Caller (`ArchiveManager.kt:354-355,452-455`) remains responsible for clearing `mode.passphrase` after use.
- **Verdict**: **PASS** (no vulnerabilities found).

### 2. Room DAO SQL Injection Audit
Scanned all **8 `@Dao` files** (12 `@Dao` interfaces):
- `data/db/ChatDao.kt`
- `data/db/CleanupAuditDao.kt`
- `data/db/JunkQueueDao.kt`
- `data/db/RulesDao.kt`
- `data/db/SortedFileDao.kt`
- `data/db/AttributionSignalDao.kt`
- `crypto/CryptoDbEntities.kt` (`CryptoAuditDao`, `TrustedPeerDao`, `ImportedArchiveReplayDao`, `CryptoArchiveDao`)
- `styletwin/data/db/StyleTwinDaos.kt` (`ConsentDao`, `StyleSampleDao`, `StyleProfileDao`, `ExchangePairDao`, `DraftAuditDao`)

Findings:
- **Zero** `@RawQuery` methods.
- **Zero** string concatenation (`+`) or Kotlin interpolation (`$var`) inside `@Query` annotations.
- **100%** of dynamic query values use Room compile-time-verified bind parameters (`:paramName`).
- **Non-DAO SQL checked**:
  - `StyleTwinMigrations.kt`: static DDL strings only (zero user input).
  - `ConsentRepository.kt:295,324-325`: static `PRAGMA secure_delete = ON` and `VACUUM` literals only.
  - `DatabaseCipherMigrator.kt:177`: `ATTACH DATABASE '$escapedPath' AS encrypted KEY "x'$keyLiteral'"` operates exclusively on internal app file paths (single-quote escaped) and hex-encoded random key bytes — no untrusted user input. Short-lived `keyLiteral` `String` is already tracked in `docs/Security-Audit-Inventory.md` #2.
- **Verdict**: **PASS** (zero SQL injection vectors found).
