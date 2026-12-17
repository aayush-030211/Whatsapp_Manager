# Quickstart Validation Guide: Post-Quantum Hybrid Crypto Upgrade

## Prerequisites
- JDK 17, Android SDK 36 (`compileSdk = 36`, `minSdk = 33`), Gradle wrapper (`./gradlew`)
- Optional connected Nothing OS / Android 13+ device (`adb devices`) for StrongBox/TEE & BiometricPrompt hardware checks

## 1. Automated Verification Commands
```powershell
# Run full localOffline unit test suite (includes ACVP KATs, Envelope v2 tamper/downgrade, migration crash tests, MonochromeDesignLintTest, ForbiddenCryptoPrimitiveTest)
.\gradlew :app:testLocalOfflineDebugUnitTest

# Run formatting, static analysis, Android Lint, and forbidden-primitive CI task
.\gradlew :app:ktlintCheck :app:detekt :app:lintLocalOfflineDebug :app:forbiddenCryptoCheck

# Verify both build flavors compile and release R8 shrinking keeps Bouncy Castle PQC classes
.\gradlew :app:assembleLocalOfflineDebug :app:assembleLocalOfflineRelease :app:assembleCloudOptInDebug
```

## 2. End-to-End Validation Scenarios
1. **v1 -> v2 Migration**: Populate a v1 SQLCipher DB (`KeystoreMasterKeyManager` AES-GCM blob + plaintext `synapse_prefs` `local_hash_salt`), run startup `CryptoMigrationCoordinator`, verify `MigrationJournal.phase == COMPLETED`, all rows & preferences match byte-for-byte, and legacy Keystore alias is deleted.
2. **Envelope v2 Tamper & Downgrade**: Flip 1 bit in every header/tag field and pass `LEGACY_V1_UNVERSIONED` or unknown `suiteId` to `AeadService.open()` / `DownGuard`; confirm `CryptoResult.Failure` without partial state changes.
3. **Offline Device Pairing & `.synapsebak` Transfer**: Generate two `DeviceIdentity` instances, verify 60-digit Safety Number + 8x8 dot-matrix grid match, export an archive using `X25519 + ML-KEM-768` + `Ed25519 + ML-DSA-65`, verify import succeeds once and second import fails with `ReplayDetected`.
4. **Crypto-Shredding**: Trigger `DitheredHoldButton` (`>= 1200ms`) on `CryptoStatusScreen`, confirm Keystore aliases deleted, DB/DataStore/caches/models wiped, and app resets cleanly.
