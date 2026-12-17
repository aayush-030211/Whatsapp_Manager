package com.synapse.wa.crypto

/**
 * Enforces minimum cryptographic suite floors and rejects deprecated, unknown, or legacy suites
 * on all writes, reads, exports, and imports.
 */
object DownGuard {
    /**
     * Validates that [suiteId] resolves to a known, non-deprecated [CryptoSuite] meeting
     * [CryptoSuite.MINIMUM_WRITE_TIER] for sealing new data or exports.
     */
    fun requireAllowedForWrite(suiteId: Int): CryptoResult<CryptoSuite> {
        val suite =
            CryptoSuite.fromId(suiteId)
                ?: return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(
                        suiteId = suiteId,
                        reason = "Unknown cryptographic suite id: 0x${suiteId.toString(16)}",
                    ),
                )
        return requireAllowedForWrite(suite)
    }

    /**
     * Validates that [suite] is non-deprecated and meets [CryptoSuite.MINIMUM_WRITE_TIER].
     */
    fun requireAllowedForWrite(suite: CryptoSuite): CryptoResult<CryptoSuite> {
        if (suite.isDeprecated || suite == CryptoSuite.LEGACY_V1_UNVERSIONED) {
            return CryptoResult.Failure(
                CryptoError.DowngradeRejected(
                    suiteId = suite.id,
                    reason = "Deprecated suite ${suite.name} is forbidden for writes",
                ),
            )
        }
        if (suite.securityTier < CryptoSuite.MINIMUM_WRITE_TIER) {
            return CryptoResult.Failure(
                CryptoError.DowngradeRejected(
                    suiteId = suite.id,
                    reason =
                        "Suite ${suite.name} tier ${suite.securityTier} is below minimum " +
                            "${CryptoSuite.MINIMUM_WRITE_TIER}",
                ),
            )
        }
        return CryptoResult.Success(suite)
    }

    /**
     * Validates that an Envelope v2 [suiteId] is permitted for decryption/import.
     * Rejects `LEGACY_V1_UNVERSIONED`, unknown suite IDs, and deprecated suites.
     */
    fun requireAllowedForRead(suiteId: Int): CryptoResult<CryptoSuite> {
        val suite =
            CryptoSuite.fromId(suiteId)
                ?: return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(
                        suiteId = suiteId,
                        reason = "Unknown cryptographic suite id: 0x${suiteId.toString(16)}",
                    ),
                )
        return requireAllowedForRead(suite)
    }

    /**
     * Validates that [suite] is permitted for Envelope v2 decryption or archive import.
     */
    fun requireAllowedForRead(suite: CryptoSuite): CryptoResult<CryptoSuite> {
        if (suite.isDeprecated || suite == CryptoSuite.LEGACY_V1_UNVERSIONED) {
            return CryptoResult.Failure(
                CryptoError.DowngradeRejected(
                    suiteId = suite.id,
                    reason = "Legacy/deprecated suite ${suite.name} rejected by DownGuard",
                ),
            )
        }
        if (suite.securityTier < CryptoSuite.MINIMUM_WRITE_TIER) {
            return CryptoResult.Failure(
                CryptoError.DowngradeRejected(
                    suiteId = suite.id,
                    reason = "Suite ${suite.name} below minimum tier ${CryptoSuite.MINIMUM_WRITE_TIER}",
                ),
            )
        }
        return CryptoResult.Success(suite)
    }

    /**
     * Validates that an archive suite supports hybrid post-quantum or Argon2id protection.
     */
    fun requireAllowedForArchiveImport(suite: CryptoSuite): CryptoResult<CryptoSuite> {
        val base = requireAllowedForRead(suite)
        if (base is CryptoResult.Failure) return base
        val isArchiveSuite =
            suite == CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM ||
                suite == CryptoSuite.ARCHIVE_HYBRID_MLKEM1024_XCHACHA20 ||
                suite == CryptoSuite.ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20
        if (!isArchiveSuite) {
            return CryptoResult.Failure(
                CryptoError.DowngradeRejected(
                    suiteId = suite.id,
                    reason = "Suite ${suite.name} is not an approved archive suite",
                ),
            )
        }
        return CryptoResult.Success(suite)
    }
}
