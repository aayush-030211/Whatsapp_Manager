package com.synapse.wa.styletwin.di

import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.service.accessibility.CleanupExecutionBridge
import com.synapse.wa.styletwin.data.db.ConsentDao
import com.synapse.wa.styletwin.data.db.DraftAuditDao
import com.synapse.wa.styletwin.data.db.ExchangePairDao
import com.synapse.wa.styletwin.data.db.StyleProfileDao
import com.synapse.wa.styletwin.data.db.StyleSampleDao
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.data.security.BiometricGateController
import com.synapse.wa.styletwin.data.security.DatabaseKeyProvider
import com.synapse.wa.styletwin.data.security.DatabaseOpenHelperFactoryProvider
import com.synapse.wa.styletwin.data.security.KeystoreMasterKeyManager
import com.synapse.wa.styletwin.data.security.ProductionCipherOpenHelperFactoryProvider
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.eval.StyleTwinEvaluator
import com.synapse.wa.styletwin.domain.ml.AndroidDeviceMetricsSource
import com.synapse.wa.styletwin.domain.ml.CloudOptInProviderHook
import com.synapse.wa.styletwin.domain.ml.DeviceMetricsSource
import com.synapse.wa.styletwin.domain.ml.DraftGenerator
import com.synapse.wa.styletwin.domain.ml.FlavorCloudStyleProvider
import com.synapse.wa.styletwin.domain.ml.ModelManager
import com.synapse.wa.styletwin.domain.ml.RetrievalOnlyStyleProvider
import com.synapse.wa.styletwin.domain.ml.StyleModelProvider
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.StyleProfileBuilder
import com.synapse.wa.styletwin.ingest.ChatExportImporter
import com.synapse.wa.styletwin.ingest.PendingSharedExportHolder
import com.synapse.wa.styletwin.service.AndroidRemoteInputReplySender
import com.synapse.wa.styletwin.service.NotificationReplyCache
import com.synapse.wa.styletwin.service.RemoteInputReplySender
import com.synapse.wa.styletwin.service.ReplyDeliveryCoordinator
import com.synapse.wa.styletwin.service.StyleTwinNotificationHelper
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/** Grouped Style Twin DAOs for clean injection across ingestion, delivery, and UI coordinators. */
@Singleton
class StyleTwinDaoBundle
    @Inject
    constructor(
        val sampleDao: StyleSampleDao,
        val exchangePairDao: ExchangePairDao,
        val profileDao: StyleProfileDao,
        val draftAuditDao: DraftAuditDao,
    )

/** Grouped live WhatsApp reply transport services used by [ReplyDeliveryCoordinator]. */
@Singleton
class ReplyTransportBundle
    @Inject
    constructor(
        val replyCache: NotificationReplyCache,
        val notificationHelper: StyleTwinNotificationHelper,
        val remoteInputSender: RemoteInputReplySender,
        val bridge: CleanupExecutionBridge,
    )

/**
 * Grouped Style Twin storage, consent, and ingestion collaborators for
 * [com.synapse.wa.styletwin.ui.screen.StyleTwinHubViewModel].
 */
@Singleton
class StyleTwinHubDataServices
    @Inject
    constructor(
        val prefs: StyleTwinPreferences,
        val consentRepository: ConsentRepository,
        val biometricGate: BiometricGateController,
        val exportImporter: ChatExportImporter,
        val sharedExportHolder: PendingSharedExportHolder,
        val profileBuilder: StyleProfileBuilder,
        val daos: StyleTwinDaoBundle,
    )

/**
 * Grouped Style Twin inference, safety, delivery, and evaluation services for
 * [com.synapse.wa.styletwin.ui.screen.StyleTwinHubViewModel].
 */
@Singleton
class StyleTwinHubEngineServices
    @Inject
    constructor(
        val draftGenerator: DraftGenerator,
        val deliveryCoordinator: ReplyDeliveryCoordinator,
        val safetyGate: StyleSafetyGate,
        val modelManager: ModelManager,
        val evaluator: StyleTwinEvaluator,
        val cloudHook: CloudOptInProviderHook,
        val timeProvider: TimeProvider,
    )

@Module
@InstallIn(SingletonComponent::class)
abstract class StyleTwinSecurityBindingsModule {
    @Binds
    @Singleton
    abstract fun bindDatabaseKeyProvider(impl: KeystoreMasterKeyManager): DatabaseKeyProvider

    @Binds
    @Singleton
    abstract fun bindOpenHelperFactoryProvider(
        impl: ProductionCipherOpenHelperFactoryProvider,
    ): DatabaseOpenHelperFactoryProvider

    @Binds
    @Singleton
    abstract fun bindDeviceMetricsSource(impl: AndroidDeviceMetricsSource): DeviceMetricsSource

    @Binds
    @Singleton
    abstract fun bindCloudOptInProviderHook(impl: FlavorCloudStyleProvider): CloudOptInProviderHook

    @Binds
    @Singleton
    abstract fun bindDefaultStyleModelProvider(impl: RetrievalOnlyStyleProvider): StyleModelProvider

    @Binds
    @Singleton
    abstract fun bindRemoteInputReplySender(impl: AndroidRemoteInputReplySender): RemoteInputReplySender
}

@Module
@InstallIn(SingletonComponent::class)
object StyleTwinDaoModule {
    @Provides
    fun provideConsentDao(db: SynapseDatabase): ConsentDao = db.consentDao()

    @Provides
    fun provideStyleSampleDao(db: SynapseDatabase): StyleSampleDao = db.styleSampleDao()

    @Provides
    fun provideStyleProfileDao(db: SynapseDatabase): StyleProfileDao = db.styleProfileDao()

    @Provides
    fun provideExchangePairDao(db: SynapseDatabase): ExchangePairDao = db.exchangePairDao()

    @Provides
    fun provideDraftAuditDao(db: SynapseDatabase): DraftAuditDao = db.draftAuditDao()
}
