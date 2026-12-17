package com.synapse.wa.data.storage

import android.os.Environment
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.AttributionSignalDao
import com.synapse.wa.data.db.AttributionStatus
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.SortedFileDao
import com.synapse.wa.data.db.SortedFileEntity
import com.synapse.wa.data.db.VerifyStatus
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.domain.attribution.GroupAttributionEngine
import com.synapse.wa.domain.attribution.MediaCandidate
import com.synapse.wa.domain.sanitizer.FolderNameSanitizer
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.StorageAccessTier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** Summary metrics emitted by a single storage reconciliation batch. */
data class ReconcileSummary(
    val scannedCount: Int,
    val sortedCount: Int,
    val dedupedCount: Int,
    val unsortedCount: Int,
    val skippedPartialOrExisting: Int,
)

/** Bundled I/O helpers injected into [StorageSorter] to keep constructor arity bounded. */
@Singleton
class StorageMediaPipeline
    @Inject
    constructor(
        val rootResolver: StorageRootResolver,
        val mediaStoreScanner: MediaStoreScanner,
        val partialFileGuard: PartialFileGuard,
        val hashVerifier: FileHashVerifier,
        val fileCopier: MediaFileCopier,
    )

/** Bundled Room DAOs consumed by [StorageSorter]. */
@Singleton
class StorageSorterRepositories
    @Inject
    constructor(
        val sortedFileDao: SortedFileDao,
        val chatDao: ChatDao,
        val attributionSignalDao: AttributionSignalDao,
    )

/**
 * Coordinates scanning, partial-file checking, notification attribution,
 * SHA-256 deduplication, and crash-safe Copy-Then-Verify (or opt-in Move) sorting.
 */
@Singleton
class StorageSorter
    @Inject
    constructor(
        private val dispatchers: DispatcherProvider,
        private val timeProvider: TimeProvider,
        private val media: StorageMediaPipeline,
        private val sanitizer: FolderNameSanitizer,
        private val attributionEngine: GroupAttributionEngine,
        private val permissionManager: PermissionManager,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val repos: StorageSorterRepositories,
    ) {
        private val rootResolver get() = media.rootResolver
        private val mediaStoreScanner get() = media.mediaStoreScanner
        private val partialFileGuard get() = media.partialFileGuard
        private val hashVerifier get() = media.hashVerifier
        private val fileCopier get() = media.fileCopier
        private val sortedFileDao get() = repos.sortedFileDao
        private val chatDao get() = repos.chatDao
        private val attributionSignalDao get() = repos.attributionSignalDao

        /**
         * Reconciles all readable WhatsApp media items idempotently. Safe across process death.
         */
        suspend fun reconcileAll(externalRootOverride: File? = null): AppResult<ReconcileSummary> =
            withContext(dispatchers.io) {
                permissionManager.refresh()
                val perm = permissionManager.snapshot.value
                val prefs = preferencesDataStore.preferencesFlow.first()

                if (externalRootOverride == null && !perm.isStorageReady) {
                    return@withContext AppResult.Failure(
                        AppError.PermissionDenied("Storage permission not granted"),
                    )
                }

                val nowMs = timeProvider.nowMs()
                attributionSignalDao.pruneExpired(nowMs - SIGNAL_RETENTION_BUFFER_MS)

                val candidates = collectCandidates(externalRootOverride)
                val groupMap = chatDao.observeKnownGroups().first().associate { it.chatKey to it.displayTitle }
                val existingFoldersByChat = buildSanitizedFolderMap(groupMap)

                var sorted = 0
                var deduped = 0
                var unsorted = 0
                var skipped = 0

                for (file in candidates) {
                    if (shouldSkipCandidate(file)) {
                        skipped++
                        continue
                    }

                    val candidate = partialFileGuard.toCandidate(file)
                    val outcome =
                        processCandidate(
                            candidate = candidate,
                            sourceFile = file,
                            moveMode =
                                prefs.moveModeEnabled &&
                                    perm.storageTier == StorageAccessTier.MANAGE_EXTERNAL_STORAGE,
                            safTreeUri = prefs.safTreeUri,
                            useSafFallback =
                                externalRootOverride == null &&
                                    perm.storageTier == StorageAccessTier.SAF_WITH_READ_MEDIA,
                            externalRoot = externalRootOverride ?: Environment.getExternalStorageDirectory(),
                            groupMap = groupMap,
                            folderMap = existingFoldersByChat,
                            nowMs = timeProvider.nowMs(),
                        )
                    when (outcome) {
                        is AppResult.Success -> {
                            val entity = outcome.value
                            if (entity.isDuplicateSkipped) deduped++
                            if (entity.attributionStatus == AttributionStatus.UNSORTED) unsorted++ else sorted++
                        }
                        is AppResult.Failure -> {
                            Timber.w("Sort failure code=%s", outcome.error.code)
                            skipped++
                        }
                    }
                }

                AppResult.Success(
                    ReconcileSummary(
                        scannedCount = candidates.size,
                        sortedCount = sorted,
                        dedupedCount = deduped,
                        unsortedCount = unsorted,
                        skippedPartialOrExisting = skipped,
                    ),
                )
            }

        /** Manually reassigns an unsorted or misattributed sorted file to [targetGroup]. */
        suspend fun reassignFile(
            fileId: Long,
            targetGroup: ChatEntity,
        ): AppResult<SortedFileEntity> =
            withContext(dispatchers.io) {
                val current =
                    sortedFileDao.findById(fileId)
                        ?: return@withContext AppResult.Failure(AppError.DataConflict("Sorted file $fileId not found"))
                val allGroups = chatDao.observeKnownGroups().first().associate { it.chatKey to it.displayTitle }
                val folderName =
                    buildSanitizedFolderMap(allGroups)[targetGroup.chatKey]
                        ?: sanitizer.sanitize(targetGroup.displayTitle)

                val synapseRoot = rootResolver.resolveSynapseFileRoot()
                val groupsRoot = rootResolver.resolveCategoryRoot(synapseRoot, isUnsorted = false)

                val newDestPath =
                    if (!current.isDuplicateSkipped && File(current.destPath).exists()) {
                        when (
                            val moved =
                                fileCopier.relocateSortedFile(
                                    File(current.destPath),
                                    groupsRoot,
                                    folderName,
                                )
                        ) {
                            is AppResult.Success -> moved.value.absolutePath
                            is AppResult.Failure -> return@withContext moved
                        }
                    } else {
                        current.destPath
                    }

                sortedFileDao.updateReassignment(
                    fileId = fileId,
                    groupChatKey = targetGroup.chatKey,
                    groupTitle = targetGroup.displayTitle,
                    folderName = folderName,
                    newDestPath = newDestPath,
                )

                val hourBucket =
                    Instant.ofEpochMilli(current.sourceModifiedAtMs)
                        .atZone(ZoneId.systemDefault())
                        .hour
                attributionSignalDao.recordLearnedHint(
                    sourceSubdir = partialFileGuard.extractSubdirLabel(current.sourcePath),
                    mediaType = current.mediaType,
                    hourBucket = hourBucket,
                    targetChatKey = targetGroup.chatKey,
                    nowMs = timeProvider.nowMs(),
                )

                val updated = sortedFileDao.findById(fileId)!!
                AppResult.Success(updated)
            }

        private suspend fun processCandidate(
            candidate: MediaCandidate,
            sourceFile: File,
            moveMode: Boolean,
            safTreeUri: String?,
            useSafFallback: Boolean,
            externalRoot: File,
            groupMap: Map<String, String>,
            folderMap: Map<String, String>,
            nowMs: Long,
        ): AppResult<SortedFileEntity> {
            val signals =
                attributionSignalDao.findSignalsInWindow(
                    windowStartMs = candidate.modifiedAtMs - GroupAttributionEngine.LOOKBACK_WINDOW_MS,
                    windowEndMs = candidate.modifiedAtMs + GroupAttributionEngine.LOOKAHEAD_WINDOW_MS,
                    sourcePackage = candidate.sourcePackageHint,
                )
            val hints = attributionSignalDao.findLearnedHints(candidate.sourceSubdir, candidate.mediaType)
            val decision = attributionEngine.attribute(candidate, signals, hints, groupMap)

            val isUnsorted = decision.status == AttributionStatus.UNSORTED
            val sanitizedFolder =
                if (isUnsorted) {
                    StorageRootResolver.UNSORTED_DIR_NAME
                } else {
                    folderMap[decision.groupChatKey] ?: sanitizer.sanitize(decision.assignedGroupTitle)
                }

            val sourceHash =
                runCatching { hashVerifier.hashFile(sourceFile) }.getOrElse { err ->
                    return AppResult.Failure(AppError.StorageIo("Unable to hash source file", err))
                }

            // Content-addressed SHA-256 deduplication check
            val existingHashMatch = sortedFileDao.findVerifiedOriginalBySha256(sourceHash.sha256Hex)
            if (existingHashMatch != null && (File(existingHashMatch.destPath).exists() || useSafFallback)) {
                val sourceDeleted =
                    if (moveMode && !useSafFallback) {
                        runCatching { sourceFile.delete() }.getOrDefault(false)
                    } else {
                        false
                    }
                val entity =
                    SortedFileEntity(
                        sourceUri = candidate.sourceUri,
                        sourcePath = candidate.sourcePath,
                        destPath = existingHashMatch.destPath,
                        groupChatKey = decision.groupChatKey,
                        assignedGroupTitle = decision.assignedGroupTitle,
                        sanitizedFolderName = sanitizedFolder,
                        mediaType = candidate.mediaType,
                        sizeBytes = sourceHash.byteCount,
                        sha256 = sourceHash.sha256Hex,
                        isDuplicateSkipped = true,
                        isMovedSourceDeleted = sourceDeleted,
                        attributionStatus = decision.status,
                        attributionConfidence = decision.confidence,
                        attributionReason = decision.reason,
                        sourceModifiedAtMs = candidate.modifiedAtMs,
                        sortedAtMs = nowMs,
                        verifyStatus = VerifyStatus.VERIFIED,
                    )
                val id = sortedFileDao.insertOrReplace(entity)
                return AppResult.Success(entity.copy(id = id))
            }

            val transfer =
                if (useSafFallback) {
                    val safRoot =
                        rootResolver.resolveSafRootDocument(safTreeUri)
                            ?: return AppResult.Failure(AppError.PermissionDenied("SAF tree URI unavailable"))
                    val category =
                        if (isUnsorted) {
                            StorageRootResolver.UNSORTED_DIR_NAME
                        } else {
                            StorageRootResolver.GROUPS_DIR_NAME
                        }
                    fileCopier.copyToSafTree(sourceFile, safRoot, category, sanitizedFolder)
                } else {
                    val synapseRoot = rootResolver.resolveSynapseFileRoot(externalRoot)
                    val categoryRoot = rootResolver.resolveCategoryRoot(synapseRoot, isUnsorted)
                    fileCopier.copyAndVerifyFile(sourceFile, categoryRoot, sanitizedFolder, moveMode)
                }

            return when (transfer) {
                is AppResult.Failure -> transfer
                is AppResult.Success -> {
                    val res = transfer.value
                    val entity =
                        SortedFileEntity(
                            sourceUri = candidate.sourceUri,
                            sourcePath = candidate.sourcePath,
                            destPath = res.destPath,
                            groupChatKey = decision.groupChatKey,
                            assignedGroupTitle = decision.assignedGroupTitle,
                            sanitizedFolderName = sanitizedFolder,
                            mediaType = candidate.mediaType,
                            sizeBytes = res.sizeBytes,
                            sha256 = res.sha256,
                            isDuplicateSkipped = false,
                            isMovedSourceDeleted = res.movedSourceDeleted,
                            attributionStatus = decision.status,
                            attributionConfidence = decision.confidence,
                            attributionReason = decision.reason,
                            sourceModifiedAtMs = candidate.modifiedAtMs,
                            sortedAtMs = nowMs,
                            verifyStatus = VerifyStatus.VERIFIED,
                        )
                    val id = sortedFileDao.insertOrReplace(entity)
                    AppResult.Success(entity.copy(id = id))
                }
            }
        }

        private suspend fun shouldSkipCandidate(file: File): Boolean {
            val existing = sortedFileDao.findBySourceUri(file.toURI().toString())
            val alreadyVerified =
                existing != null &&
                    existing.verifyStatus == VerifyStatus.VERIFIED &&
                    (existing.isDuplicateSkipped || File(existing.destPath).exists())
            return alreadyVerified || !partialFileGuard.isStableFile(file)
        }

        private fun collectCandidates(externalRootOverride: File?): List<File> {
            val seenPaths = LinkedHashSet<String>()
            val results = mutableListOf<File>()

            val roots =
                if (externalRootOverride != null) {
                    rootResolver.resolveWhatsAppMediaDirs(externalRootOverride)
                } else {
                    rootResolver.resolveWhatsAppMediaDirs()
                }

            for (mediaRoot in roots) {
                collectFromMediaRoot(mediaRoot, seenPaths, results)
            }

            if (externalRootOverride == null) {
                for (msFile in mediaStoreScanner.queryWhatsAppMediaFiles()) {
                    if (seenPaths.add(msFile.absolutePath)) {
                        results += msFile
                    }
                }
            }
            return results
        }

        private fun collectFromMediaRoot(
            mediaRoot: File,
            seenPaths: MutableSet<String>,
            results: MutableList<File>,
        ) {
            StorageRootResolver.RELEVANT_MEDIA_SUBDIRS
                .asSequence()
                .map { File(mediaRoot, it) }
                .filter { it.exists() && it.isDirectory }
                .flatMap { it.listFiles().orEmpty().asSequence() }
                .filter { child ->
                    child.isFile &&
                        partialFileGuard.isCandidateNameValid(child.name) &&
                        seenPaths.add(child.absolutePath)
                }
                .forEach { results += it }
        }

        /** Ensures distinct group chats with identical titles map to distinct non-colliding folder names. */
        private fun buildSanitizedFolderMap(groupMap: Map<String, String>): Map<String, String> {
            val byBase = groupMap.entries.groupBy { (_, title) -> sanitizer.sanitize(title) }
            val result = HashMap<String, String>(groupMap.size)
            for ((base, entries) in byBase) {
                if (entries.size == 1) {
                    result[entries.first().key] = base
                } else {
                    for ((chatKey, title) in entries) {
                        result[chatKey] = sanitizer.sanitize(title, collisionKey = chatKey)
                    }
                }
            }
            return result
        }

        companion object {
            private const val SIGNAL_RETENTION_BUFFER_MS = 10 * 60 * 1000L
        }
    }
