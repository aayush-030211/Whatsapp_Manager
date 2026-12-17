package com.synapse.wa.data.storage

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.domain.sanitizer.FolderNameSanitizer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of copying or moving a verified media file into `Synapse.WA`. */
data class VerifiedTransferResult(
    val destPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val movedSourceDeleted: Boolean,
)

/**
 * Executes crash-safe Copy-Then-Verify (`64 KB` streaming SHA-256 + byte length check
 * + atomic `.synapse.tmp` rename) and opt-in Move Mode. Never deletes source in Copy mode.
 */
@Singleton
class MediaFileCopier
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val sanitizer: FolderNameSanitizer,
        private val hashVerifier: FileHashVerifier,
    ) {
        /**
         * Copies [sourceFile] into `[categoryRoot]/[sanitizedFolder]/[safeFileName]`, verifies
         * SHA-256 + size, renames atomically, and optionally deletes [sourceFile] ONLY when
         * [moveMode] is true AND verification succeeded.
         */
        fun copyAndVerifyFile(
            sourceFile: File,
            categoryRoot: File,
            sanitizedFolder: String,
            moveMode: Boolean,
        ): AppResult<VerifiedTransferResult> {
            val targetPrep = prepareTargetFile(sourceFile, categoryRoot, sanitizedFolder)
            if (targetPrep is AppResult.Failure) return targetPrep
            val finalTarget = (targetPrep as AppResult.Success).value
            val parentDir =
                finalTarget.parentFile
                    ?: return AppResult.Failure(AppError.StorageIo("Missing parent folder"))

            return runCatching {
                val sourceHash = hashVerifier.hashFile(sourceFile)
                val tempFile = File(parentDir, "${finalTarget.name}.synapse.tmp")
                val (written, streamedHex) = streamCopyAndDigest(sourceFile, tempFile)
                if (written != sourceHash.byteCount || streamedHex != sourceHash.sha256Hex) {
                    tempFile.delete()
                    return AppResult.Failure(AppError.StorageIo("SHA-256 verification mismatch after copy"))
                }
                promoteVerifiedTempFile(tempFile, finalTarget, sourceFile, sourceHash, moveMode)
            }.getOrElse { err ->
                AppResult.Failure(AppError.StorageIo("Failed verified transfer", err))
            }
        }

        private fun prepareTargetFile(
            sourceFile: File,
            categoryRoot: File,
            sanitizedFolder: String,
        ): AppResult<File> {
            if (!sourceFile.exists() || !sourceFile.canRead()) {
                return AppResult.Failure(AppError.StorageIo("Source file unreadable: ${sourceFile.name}"))
            }
            val destResult = sanitizer.ensureSafeChild(categoryRoot, sanitizedFolder, sourceFile.name)
            if (destResult is AppResult.Failure) return destResult
            val finalTarget = resolveNonCollidingDestination((destResult as AppResult.Success).value, sourceFile)
            val parentDir =
                finalTarget.parentFile
                    ?: return AppResult.Failure(AppError.StorageIo("Missing parent folder"))
            if (!parentDir.exists() && !parentDir.mkdirs()) {
                return AppResult.Failure(AppError.StorageIo("Unable to create folder: ${parentDir.name}"))
            }
            return AppResult.Success(finalTarget)
        }

        private fun streamCopyAndDigest(
            sourceFile: File,
            tempFile: File,
        ): Pair<Long, String> {
            if (tempFile.exists()) tempFile.delete()
            val destDigest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tempFile).use { output ->
                    written = pumpStream(input, output, destDigest)
                    output.fd.sync()
                }
            }
            val destHex = destDigest.digest().joinToString("") { "%02x".format(it) }
            return written to destHex
        }

        private fun pumpStream(
            input: FileInputStream,
            output: FileOutputStream,
            digest: MessageDigest?,
        ): Long {
            val buffer = ByteArray(FileHashVerifier.STREAM_BUFFER_BYTES)
            var written = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                digest?.update(buffer, 0, read)
                written += read
            }
            return written
        }

        private fun promoteVerifiedTempFile(
            tempFile: File,
            finalTarget: File,
            sourceFile: File,
            sourceHash: FileHashResult,
            moveMode: Boolean,
        ): AppResult<VerifiedTransferResult> {
            val onDiskVerify = hashVerifier.hashFile(tempFile)
            if (onDiskVerify.sha256Hex != sourceHash.sha256Hex || onDiskVerify.byteCount != sourceHash.byteCount) {
                tempFile.delete()
                return AppResult.Failure(AppError.StorageIo("On-disk re-verification mismatch"))
            }
            if (finalTarget.exists()) finalTarget.delete()
            if (!tempFile.renameTo(finalTarget)) {
                tempFile.delete()
                return AppResult.Failure(AppError.StorageIo("Atomic rename failed for ${finalTarget.name}"))
            }
            // Hard safety rule: NEVER delete source in copy mode.
            val sourceDeleted = if (moveMode) runCatching { sourceFile.delete() }.getOrDefault(false) else false
            return AppResult.Success(
                VerifiedTransferResult(
                    destPath = finalTarget.absolutePath,
                    sha256 = sourceHash.sha256Hex,
                    sizeBytes = sourceHash.byteCount,
                    movedSourceDeleted = sourceDeleted,
                ),
            )
        }

        /**
         * SAF fallback transfer writing into a persisted [DocumentFile] tree root.
         * Copy mode only unless source [DocumentFile] delete is explicitly requested.
         */
        fun copyToSafTree(
            sourceFile: File,
            safRoot: DocumentFile,
            categoryFolderName: String,
            groupFolderName: String,
        ): AppResult<VerifiedTransferResult> {
            return runCatching {
                val docResult = createSafTargetDocument(safRoot, categoryFolderName, groupFolderName, sourceFile.name)
                if (docResult is AppResult.Failure) return docResult
                val doc = (docResult as AppResult.Success).value
                val sourceHash = hashVerifier.hashFile(sourceFile)

                val wrote = writeSourceToSafUri(sourceFile, doc)
                if (!wrote) {
                    return AppResult.Failure(AppError.StorageIo("SAF output stream unavailable"))
                }
                val verified =
                    context.contentResolver.openInputStream(doc.uri)?.use { input ->
                        hashVerifier.hashStream(input)
                    }
                if (verified == null || verified.sha256Hex != sourceHash.sha256Hex ||
                    verified.byteCount != sourceHash.byteCount
                ) {
                    doc.delete()
                    return AppResult.Failure(AppError.StorageIo("SAF SHA-256 verification failed"))
                }

                AppResult.Success(
                    VerifiedTransferResult(
                        destPath = doc.uri.toString(),
                        sha256 = sourceHash.sha256Hex,
                        sizeBytes = sourceHash.byteCount,
                        movedSourceDeleted = false,
                    ),
                )
            }.getOrElse { err ->
                AppResult.Failure(AppError.StorageIo("SAF copy failed", err))
            }
        }

        private fun createSafTargetDocument(
            safRoot: DocumentFile,
            categoryFolderName: String,
            groupFolderName: String,
            sourceName: String,
        ): AppResult<DocumentFile> {
            val categoryDir =
                safRoot.findFile(categoryFolderName)
                    ?: safRoot.createDirectory(categoryFolderName)
                    ?: return AppResult.Failure(AppError.StorageIo("Unable to create SAF category dir"))
            val safeGroup = sanitizer.sanitize(groupFolderName)
            val groupDir =
                categoryDir.findFile(safeGroup)
                    ?: categoryDir.createDirectory(safeGroup)
                    ?: return AppResult.Failure(AppError.StorageIo("Unable to create SAF group dir"))
            val doc =
                groupDir.createFile("application/octet-stream", sanitizer.sanitizeFileName(sourceName))
                    ?: return AppResult.Failure(AppError.StorageIo("Unable to create SAF target file"))
            return AppResult.Success(doc)
        }

        private fun writeSourceToSafUri(
            sourceFile: File,
            doc: DocumentFile,
        ): Boolean {
            val outStream = context.contentResolver.openOutputStream(doc.uri) ?: return false
            outStream.use { out ->
                FileInputStream(sourceFile).use { input ->
                    copyRawStream(input, out)
                    out.flush()
                }
            }
            return true
        }

        private fun copyRawStream(
            input: FileInputStream,
            output: java.io.OutputStream,
        ) {
            val buffer = ByteArray(FileHashVerifier.STREAM_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
            }
        }

        /** Relocates an already-sorted File copy from Unsorted/ to Groups/<NewGroup>/. */
        fun relocateSortedFile(
            existingFile: File,
            newCategoryRoot: File,
            newFolderName: String,
        ): AppResult<File> {
            if (!existingFile.exists()) {
                return AppResult.Failure(AppError.StorageIo("Sorted file missing on disk"))
            }
            val destResult = sanitizer.ensureSafeChild(newCategoryRoot, newFolderName, existingFile.name)
            if (destResult is AppResult.Failure) return destResult
            val target = resolveNonCollidingDestination((destResult as AppResult.Success).value, existingFile)
            target.parentFile?.mkdirs()

            if (existingFile.renameTo(target)) {
                return AppResult.Success(target)
            }
            // Cross-volume fallback: copy + SHA-256 verify + delete old copy
            return when (
                val copied =
                    copyAndVerifyFile(
                        existingFile,
                        newCategoryRoot,
                        newFolderName,
                        moveMode = true,
                    )
            ) {
                is AppResult.Success -> AppResult.Success(File(copied.value.destPath))
                is AppResult.Failure -> copied
            }
        }

        private fun resolveNonCollidingDestination(
            candidate: File,
            sourceFile: File,
        ): File {
            if (!candidate.exists()) return candidate
            val stem = candidate.nameWithoutExtension
            val ext = candidate.extension
            val tag =
                runCatching {
                    hashVerifier.hashFile(sourceFile).sha256Hex.take(6)
                }.getOrDefault(System.nanoTime().toString().takeLast(6))
            val suffixName = if (ext.isNotEmpty()) "${stem}_$tag.$ext" else "${stem}_$tag"
            return File(candidate.parentFile, suffixName)
        }
    }
