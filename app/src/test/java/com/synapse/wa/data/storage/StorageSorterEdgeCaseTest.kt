package com.synapse.wa.data.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.AttributionSignalEntity
import com.synapse.wa.data.db.AttributionStatus
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.MediaType
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.data.prefs.SynapsePreferences
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.domain.attribution.GroupAttributionEngine
import com.synapse.wa.domain.sanitizer.FolderNameSanitizer
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.PermissionSnapshot
import com.synapse.wa.service.permission.StorageAccessTier
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StorageSorterEdgeCaseTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: SynapseDatabase
    private lateinit var context: Context

    private fun testDispatchers(scheduler: kotlinx.coroutines.test.TestCoroutineScheduler): DispatcherProvider {
        val d: CoroutineDispatcher = UnconfinedTestDispatcher(scheduler)
        return object : DispatcherProvider {
            override val io = d
            override val default = d
            override val main = d
        }
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db =
            Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `partial file guard ignores tmp, part, zero-byte, and pending files`() =
        runTest {
            val guard = PartialFileGuard()
            val dir = tempFolder.newFolder("partial")

            val tmpFile = File(dir, "IMG-1.jpg.tmp").apply { writeBytes(ByteArray(128)) }
            val zeroFile = File(dir, "IMG-2.jpg").apply { createNewFile() }
            val validFile = File(dir, "IMG-3.jpg").apply { writeBytes(ByteArray(1024)) }

            assertThat(guard.isCandidateNameValid(tmpFile.name, 0)).isFalse()
            assertThat(guard.isCandidateNameValid("IMG-9.jpg", isPendingFlag = 1)).isFalse()
            assertThat(guard.isStableFile(tmpFile, stabilityDelayMs = 10L)).isFalse()
            assertThat(guard.isStableFile(zeroFile, stabilityDelayMs = 10L)).isFalse()
            assertThat(guard.isStableFile(validFile, stabilityDelayMs = 10L)).isTrue()
        }

    @Test
    fun `copy-then-verify preserves source, deduplicates by sha256, and handles move mode`() =
        runTest {
            val externalRoot = tempFolder.newFolder("ext")
            val waImages =
                File(externalRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images").apply {
                    mkdirs()
                }
            val payload = ByteArray(4096) { (it % 251).toByte() }
            val img1 = File(waImages, "IMG-20261201-WA0001.jpg").apply { writeBytes(payload) }
            val img2Dup = File(waImages, "IMG-20261201-WA0002.jpg").apply { writeBytes(payload) }
            File(waImages, "in_progress.part").apply { writeBytes(ByteArray(50)) }

            val nowMs = 1_700_000_000_000L
            img1.setLastModified(nowMs)
            img2Dup.setLastModified(nowMs + 1000L)

            val timeProvider =
                object : TimeProvider {
                    override val clock: Clock = Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)
                }
            db.chatDao().upsert(
                ChatEntity(
                    chatKey = "grp1",
                    sourcePackage = "com.whatsapp",
                    displayTitle = "Engineering Ops",
                    normalizedTitle = "engineering ops",
                    isGroup = true,
                    lastActiveAtMs = nowMs,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            )
            db.attributionSignalDao().insertSignal(
                AttributionSignalEntity(
                    chatKey = "grp1",
                    chatTitle = "Engineering Ops",
                    sourcePackage = "com.whatsapp",
                    isGroup = true,
                    mediaTypeHint = MediaType.IMAGE,
                    postedAtMs = nowMs - 2_000L,
                    expiresAtMs = nowMs + 600_000L,
                ),
            )

            val prefsMock = mockk<SynapsePreferencesDataStore>()
            every { prefsMock.preferencesFlow } returns flowOf(SynapsePreferences(moveModeEnabled = false))

            val permMock = mockk<PermissionManager>()
            every { permMock.snapshot } returns
                MutableStateFlow(
                    PermissionSnapshot(
                        storageTier = StorageAccessTier.MANAGE_EXTERNAL_STORAGE,
                        hasAllFilesAccess = true,
                    ),
                )
            coEvery { permMock.refresh() } returns Unit

            val mediaPipeline =
                StorageMediaPipeline(
                    rootResolver = StorageRootResolver(context),
                    mediaStoreScanner = MediaStoreScanner(context, PartialFileGuard()),
                    partialFileGuard = PartialFileGuard(),
                    hashVerifier = FileHashVerifier(),
                    fileCopier = MediaFileCopier(context, FolderNameSanitizer(), FileHashVerifier()),
                )
            val sorterRepos =
                StorageSorterRepositories(
                    sortedFileDao = db.sortedFileDao(),
                    chatDao = db.chatDao(),
                    attributionSignalDao = db.attributionSignalDao(),
                )
            val sorter =
                StorageSorter(
                    dispatchers = testDispatchers(testScheduler),
                    timeProvider = timeProvider,
                    media = mediaPipeline,
                    sanitizer = FolderNameSanitizer(),
                    attributionEngine = GroupAttributionEngine(),
                    permissionManager = permMock,
                    preferencesDataStore = prefsMock,
                    repos = sorterRepos,
                )

            val summary1 = (sorter.reconcileAll(externalRootOverride = externalRoot) as AppResult.Success).value
            assertThat(summary1.scannedCount).isEqualTo(2)
            assertThat(summary1.sortedCount).isEqualTo(2)
            assertThat(summary1.dedupedCount).isEqualTo(1)
            // Copy mode MUST NOT delete originals
            assertThat(img1.exists()).isTrue()
            assertThat(img2Dup.exists()).isTrue()

            val savedStats = db.sortedFileDao().observeStorageSavedStats().first()
            assertThat(savedStats.dedupedBytes).isEqualTo(4096L)
            assertThat(savedStats.totalVerifiedFiles).isEqualTo(2)

            // Idempotent second pass skips both already-verified files
            val summary2 = (sorter.reconcileAll(externalRootOverride = externalRoot) as AppResult.Success).value
            assertThat(summary2.skippedPartialOrExisting).isEqualTo(2)
            assertThat(summary2.sortedCount).isEqualTo(0)

            // Opt-in Move Mode test on a distinct new file
            val img3Move =
                File(waImages, "IMG-20261201-WA0003.jpg").apply {
                    writeBytes(ByteArray(2048) { 42 })
                    setLastModified(nowMs + 200_000L) // outside signal window -> Unsorted
                }
            every { prefsMock.preferencesFlow } returns flowOf(SynapsePreferences(moveModeEnabled = true))
            val summary3 = (sorter.reconcileAll(externalRootOverride = externalRoot) as AppResult.Success).value
            assertThat(summary3.unsortedCount).isEqualTo(1)
            assertThat(img3Move.exists()).isFalse()

            val unsortedList = db.sortedFileDao().observeFilesInFolder("Unsorted").first()
            assertThat(unsortedList).hasSize(1)
            assertThat(unsortedList.first().attributionStatus).isEqualTo(AttributionStatus.UNSORTED)
            assertThat(File(unsortedList.first().destPath).exists()).isTrue()
        }

    @Test
    fun `streaming copy handles multi-MB video file within constant buffer bounds`() {
        val dir = tempFolder.newFolder("large")
        val bigFile = File(dir, "VID-large.mp4")
        val block = ByteArray(64 * 1024) { 7 }
        bigFile.outputStream().use { out ->
            repeat(96) { out.write(block) } // 6 MB file
        }
        val destRoot = tempFolder.newFolder("dest")
        val copier = MediaFileCopier(context, FolderNameSanitizer(), FileHashVerifier())
        val result = copier.copyAndVerifyFile(bigFile, destRoot, "VideoGroup", moveMode = false)
        assertThat(result).isInstanceOf(AppResult.Success::class.java)
        val res = (result as AppResult.Success).value
        assertThat(res.sizeBytes).isEqualTo(6L * 1024L * 1024L)
        assertThat(File(res.destPath).exists()).isTrue()
        assertThat(bigFile.exists()).isTrue()
    }
}
