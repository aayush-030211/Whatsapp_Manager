package com.synapse.wa.styletwin.domain.ml

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.DefaultHybridSigner
import com.synapse.wa.crypto.DefaultKdfService
import com.synapse.wa.crypto.DownGuard
import com.synapse.wa.crypto.HybridSignature
import com.synapse.wa.crypto.HybridSigningPublicKey
import com.synapse.wa.crypto.SynapseCryptoFacade
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** SAF asset type supported for offline local inference and semantic embeddings. */
enum class SafModelRole {
    LLM_LITERT,
    TEXT_EMBEDDER,
}

/** Verification state of an imported model's optional detached hybrid PQC signature. */
enum class ModelSignatureStatus {
    VERIFIED_HYBRID_PQC,
    UNSIGNED,
    SIGNATURE_INVALID,
}

/** Hardware budget snapshot governing local LLM loading vs zero-overhead retrieval fallback. */
data class DeviceBudgetSnapshot(
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val batteryPercent: Int,
    val isPowerSaveMode: Boolean,
    val thermalStatus: Int,
) {
    val meetsTotalRamFloor: Boolean
        get() = totalRamBytes >= MIN_TOTAL_RAM_BYTES

    val meetsAvailRamFloor: Boolean
        get() = availRamBytes >= MIN_AVAIL_RAM_BYTES

    val isThermalHealthy: Boolean
        get() = thermalStatus < PowerManager.THERMAL_STATUS_MODERATE

    val isBatteryHealthy: Boolean
        get() = batteryPercent >= MIN_BATTERY_PERCENT && !isPowerSaveMode

    val canRunOnDeviceLlm: Boolean
        get() = meetsTotalRamFloor && meetsAvailRamFloor && isThermalHealthy && isBatteryHealthy

    fun blockReason(): String? =
        when {
            !meetsTotalRamFloor -> "Device RAM below 7.5 GB budget"
            !meetsAvailRamFloor -> "Available RAM below 1.8 GB headroom"
            isPowerSaveMode -> "Android Battery Saver active"
            batteryPercent < MIN_BATTERY_PERCENT -> "Battery below $MIN_BATTERY_PERCENT%"
            !isThermalHealthy -> "Device thermal status >= MODERATE"
            else -> null
        }

    companion object {
        const val MIN_TOTAL_RAM_BYTES = 7_500L * 1024L * 1024L
        const val MIN_AVAIL_RAM_BYTES = 1_800L * 1024L * 1024L
        const val MIN_BATTERY_PERCENT = 20
    }
}

/** Injectable device health source for deterministic unit/Robolectric hardware-gate testing. */
interface DeviceMetricsSource {
    fun currentSnapshot(): DeviceBudgetSnapshot
}

/** Android system service implementation reading ActivityManager, BatteryManager, and PowerManager. */
@Singleton
class AndroidDeviceMetricsSource
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : DeviceMetricsSource {
        override fun currentSnapshot(): DeviceBudgetSnapshot {
            val am = context.getSystemService(ActivityManager::class.java)
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)

            val pm = context.getSystemService(PowerManager::class.java)
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
            val pct = (level * 100) / scale

            return DeviceBudgetSnapshot(
                totalRamBytes = memInfo.totalMem,
                availRamBytes = memInfo.availMem,
                batteryPercent = pct,
                isPowerSaveMode = pm?.isPowerSaveMode ?: false,
                thermalStatus = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE,
            )
        }
    }

/** Metadata about a verified offline SAF-imported `.litertlm` / `.task` / `.tflite` bundle. */
data class ImportedModelMetadata(
    val role: SafModelRole,
    val fileName: String,
    val absolutePath: String,
    val sha256Hex: String,
    val sizeBytes: Long,
    val signatureStatus: ModelSignatureStatus = ModelSignatureStatus.UNSIGNED,
)

/**
 * Handles offline SAF model imports, SHA-256 verification, optional detached
 * `Ed25519 + ML-DSA-65` `.sig`/`.synapsesig` verification, cleanup, and hardware gates.
 */
@Singleton
class ModelManager private constructor(
    private val context: Context,
    private val prefs: StyleTwinPreferences,
    private val deviceMetrics: DeviceMetricsSource,
    private val dispatchers: DispatcherProvider,
    private val cryptoFacade: SynapseCryptoFacade?,
    marker: Int,
) {
    init {
        check(marker == 0)
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        prefs: StyleTwinPreferences,
        deviceMetrics: DeviceMetricsSource,
        dispatchers: DispatcherProvider,
        cryptoFacade: SynapseCryptoFacade,
    ) : this(context, prefs, deviceMetrics, dispatchers, cryptoFacade, 0)

    /** Convenience constructor for isolated unit tests without Hilt/SynapseCryptoFacade wiring. */
    constructor(
        context: Context,
        prefs: StyleTwinPreferences,
        deviceMetrics: DeviceMetricsSource,
        dispatchers: DispatcherProvider,
    ) : this(context, prefs, deviceMetrics, dispatchers, null, 0)

    fun currentDeviceBudget(): DeviceBudgetSnapshot = deviceMetrics.currentSnapshot()

    suspend fun importModelFromUri(
        uri: Uri,
        role: SafModelRole,
        displayNameHint: String? = null,
    ): AppResult<ImportedModelMetadata> =
        importModelWithSignature(
            uri = uri,
            role = role,
            displayNameHint = displayNameHint,
            signatureUri = null,
            trustedSignerPublicKey = null,
        )

    /**
     * Imports a model from [uri] and verifies an optional detached Ed25519 + ML-DSA-65
     * signature manifest at [signatureUri] (or companion `.synapsesig`/`.sig` file if `file://`).
     */
    suspend fun importModelWithSignature(
        uri: Uri,
        role: SafModelRole,
        displayNameHint: String? = null,
        signatureUri: Uri? = null,
        trustedSignerPublicKey: HybridSigningPublicKey? = null,
    ): AppResult<ImportedModelMetadata> =
        withContext(dispatchers.io) {
            val ext =
                resolveAllowedExtension(role, displayNameHint ?: uri.lastPathSegment.orEmpty())
                    ?: return@withContext AppResult.Failure(
                        AppError.UnsafePath("Unsupported extension for $role"),
                    )

            val modelsDir = File(context.filesDir, ConsentRepository.MODELS_DIR_NAME).apply { mkdirs() }
            val tempFile = File(modelsDir, "import_tmp_${System.nanoTime()}.$ext")
            val tempSigFile = File(modelsDir, "import_tmp_${System.nanoTime()}.synapsesig")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var n = input.read(buf)
                        while (n >= 0) {
                            if (n > 0) {
                                digest.update(buf, 0, n)
                                output.write(buf, 0, n)
                                totalBytes += n
                            }
                            n = input.read(buf)
                        }
                    }
                } ?: return@withContext AppResult.Failure(AppError.StorageIo("Unable to read selected model URI"))

                if (totalBytes < MIN_MODEL_BYTES) {
                    tempFile.delete()
                    return@withContext AppResult.Failure(
                        AppError.DataConflict("Selected file is too small to be a valid model ($totalBytes bytes)"),
                    )
                }
                val shaHex = digest.digest().joinToString("") { "%02x".format(it) }

                val resolvedSigSource = resolveSignatureSource(uri, signatureUri, tempSigFile)
                val sigStatus =
                    if (resolvedSigSource != null) {
                        val status = verifyDetachedSignature(tempFile, resolvedSigSource, trustedSignerPublicKey)
                        if (status == ModelSignatureStatus.SIGNATURE_INVALID) {
                            tempFile.delete()
                            tempSigFile.delete()
                            return@withContext AppResult.Failure(
                                AppError.SafetyGateRejected(
                                    "Model detached Ed25519 + ML-DSA-65 signature verification failed",
                                ),
                            )
                        }
                        status
                    } else {
                        ModelSignatureStatus.UNSIGNED
                    }

                val prefix = if (role == SafModelRole.LLM_LITERT) "llm" else "embedder"
                val finalFile = File(modelsDir, "${prefix}_${shaHex.take(12)}.$ext")
                if (finalFile.exists()) finalFile.delete()
                check(tempFile.renameTo(finalFile)) { "Failed to commit imported model file" }
                if (resolvedSigSource != null && resolvedSigSource.exists()) {
                    val finalSig = File(modelsDir, "${finalFile.name}.synapsesig")
                    if (finalSig.exists()) finalSig.delete()
                    resolvedSigSource.copyTo(finalSig, overwrite = true)
                }
                tempSigFile.delete()

                if (role == SafModelRole.LLM_LITERT) {
                    prefs.setSelectedModel(finalFile.absolutePath, shaHex)
                } else {
                    prefs.setSelectedEmbedder(finalFile.absolutePath, shaHex)
                }
                AppResult.Success(
                    ImportedModelMetadata(
                        role = role,
                        fileName = finalFile.name,
                        absolutePath = finalFile.absolutePath,
                        sha256Hex = shaHex,
                        sizeBytes = totalBytes,
                        signatureStatus = sigStatus,
                    ),
                )
            } catch (err: Throwable) {
                tempFile.delete()
                tempSigFile.delete()
                AppResult.Failure(AppError.StorageIo("Model import failed", err))
            }
        }

    /**
     * Verifies a detached `.synapsesig` / `.sig` Ed25519 + ML-DSA-65 signature against [modelFile].
     */
    suspend fun verifyDetachedSignature(
        modelFile: File,
        sigFile: File,
        trustedSignerPublicKey: HybridSigningPublicKey? = null,
    ): ModelSignatureStatus =
        withContext(dispatchers.io) {
            if (!modelFile.exists() || !sigFile.exists()) return@withContext ModelSignatureStatus.UNSIGNED
            val facade = cryptoFacade
            if (facade != null) {
                return@withContext when (facade.verifyModelSignature(modelFile, sigFile, trustedSignerPublicKey)) {
                    is CryptoResult.Success -> ModelSignatureStatus.VERIFIED_HYBRID_PQC
                    is CryptoResult.Failure -> ModelSignatureStatus.SIGNATURE_INVALID
                }
            }
            verifyDetachedLocally(modelFile, sigFile, trustedSignerPublicKey)
        }

    suspend fun verifyImportedModelIntegrity(role: SafModelRole): Boolean =
        withContext(dispatchers.io) {
            val state = prefs.current()
            val (path, expectedSha) =
                if (role == SafModelRole.LLM_LITERT) {
                    state.selectedModelPath to state.selectedModelSha256
                } else {
                    state.selectedEmbedderPath to state.selectedEmbedderSha256
                }
            if (path.isNullOrBlank() || expectedSha.isNullOrBlank()) return@withContext false
            val file = File(path)
            if (!file.exists() || !file.isFile) return@withContext false
            val actual = computeFileSha256(file) ?: return@withContext false
            if (!actual.equals(expectedSha, ignoreCase = true)) return@withContext false

            val companionSig = File("${file.absolutePath}.synapsesig")
            if (companionSig.exists() && companionSig.isFile) {
                return@withContext verifyDetachedSignature(file, companionSig) ==
                    ModelSignatureStatus.VERIFIED_HYBRID_PQC
            }
            true
        }

    suspend fun removeImportedModel(role: SafModelRole) =
        withContext(dispatchers.io) {
            val state = prefs.current()
            val path =
                if (role == SafModelRole.LLM_LITERT) state.selectedModelPath else state.selectedEmbedderPath
            if (!path.isNullOrBlank()) {
                File(path).delete()
                File("$path.synapsesig").delete()
            }
            if (role == SafModelRole.LLM_LITERT) {
                prefs.setSelectedModel(null, null)
            } else {
                prefs.setSelectedEmbedder(null, null)
            }
        }

    fun computeFileSha256(file: File): String? =
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                var n = input.read(buf)
                while (n >= 0) {
                    if (n > 0) digest.update(buf, 0, n)
                    n = input.read(buf)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()

    private fun resolveSignatureSource(
        modelUri: Uri,
        explicitSigUri: Uri?,
        tempSigFile: File,
    ): File? {
        if (explicitSigUri != null) {
            context.contentResolver.openInputStream(explicitSigUri)?.use { input ->
                FileOutputStream(tempSigFile).use { output -> input.copyTo(output) }
            } ?: return null
            return tempSigFile
        }
        if (modelUri.scheme == "file") {
            val rawPath = modelUri.path ?: return null
            val candidates = listOf(File("$rawPath.synapsesig"), File("$rawPath.sig"))
            return candidates.firstOrNull { it.exists() && it.isFile }
        }
        return null
    }

    private fun verifyDetachedLocally(
        modelFile: File,
        sigFile: File,
        trustedSignerPublicKey: HybridSigningPublicKey?,
    ): ModelSignatureStatus =
        runCatching {
            val sigJson = JSONObject(sigFile.readText(StandardCharsets.UTF_8))
            val suiteId = sigJson.getInt("suiteId")
            if (DownGuard.requireAllowedForRead(suiteId) is CryptoResult.Failure) {
                return@runCatching ModelSignatureStatus.SIGNATURE_INVALID
            }
            val declaredSha = sigJson.getString("sha256Hex")
            val declaredSize = sigJson.getLong("modelSizeBytes")
            val actualSha = computeFileSha256(modelFile) ?: return@runCatching ModelSignatureStatus.SIGNATURE_INVALID
            if (declaredSize != modelFile.length() || !actualSha.equals(declaredSha, ignoreCase = true)) {
                return@runCatching ModelSignatureStatus.SIGNATURE_INVALID
            }
            val dec = Base64.getDecoder()
            val pubKey =
                trustedSignerPublicKey ?: HybridSigningPublicKey(
                    ed25519PublicKey = dec.decode(sigJson.getString("ed25519PublicKeyB64")),
                    mlDsa65PublicKey = dec.decode(sigJson.getString("mlDsa65PublicKeyB64")),
                )
            val signature =
                HybridSignature(
                    signatureEd25519 = dec.decode(sigJson.getString("signatureEd25519B64")),
                    signatureMlDsa65 = dec.decode(sigJson.getString("signatureMlDsa65B64")),
                )
            val signer = DefaultHybridSigner(DefaultKdfService())
            val canonicalMsg = "$declaredSha:$declaredSize:$suiteId".toByteArray(StandardCharsets.UTF_8)
            if (signer.verify(pubKey, canonicalMsg, signature, "SYNAPSE-MODEL-SIG-V2")) {
                ModelSignatureStatus.VERIFIED_HYBRID_PQC
            } else {
                ModelSignatureStatus.SIGNATURE_INVALID
            }
        }.getOrDefault(ModelSignatureStatus.SIGNATURE_INVALID)

    private fun resolveAllowedExtension(
        role: SafModelRole,
        rawName: String,
    ): String? {
        val lower = rawName.lowercase()
        return when (role) {
            SafModelRole.LLM_LITERT ->
                when {
                    lower.endsWith(".litertlm") -> "litertlm"
                    lower.endsWith(".task") -> "task"
                    else -> null
                }
            SafModelRole.TEXT_EMBEDDER ->
                if (lower.endsWith(".tflite")) "tflite" else null
        }
    }

    companion object {
        const val MIN_MODEL_BYTES = 1024L
    }
}
