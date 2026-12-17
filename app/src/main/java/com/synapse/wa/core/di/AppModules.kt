package com.synapse.wa.core.di

import android.content.Context
import androidx.room.Room
import com.synapse.wa.core.coroutines.DefaultDispatcher
import com.synapse.wa.core.coroutines.DefaultDispatcherProvider
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.coroutines.IoDispatcher
import com.synapse.wa.core.coroutines.MainDispatcher
import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.CryptoArchiveDao
import com.synapse.wa.crypto.CryptoAuditDao
import com.synapse.wa.crypto.DefaultKeyManager
import com.synapse.wa.crypto.ImportedArchiveReplayDao
import com.synapse.wa.crypto.TrustedPeerDao
import com.synapse.wa.data.db.AttributionSignalDao
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.CleanupAuditDao
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.RulesDao
import com.synapse.wa.data.db.SortedFileDao
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.db.StyleTwinMigrations
import com.synapse.wa.styletwin.data.security.DatabaseCipherMigrator
import com.synapse.wa.styletwin.data.security.DatabaseOpenHelperFactoryProvider
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import java.time.Clock
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class CoreBindingsModule {
    @Binds
    @Singleton
    abstract fun bindDispatcherProvider(impl: DefaultDispatcherProvider): DispatcherProvider

    @Binds
    @Singleton
    abstract fun bindTimeProvider(impl: SystemTimeProvider): TimeProvider
}

@Module
@InstallIn(SingletonComponent::class)
object CoreProvidesModule {
    @Provides
    fun provideClock(): Clock = Clock.systemDefaultZone()

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(provider: DispatcherProvider): CoroutineDispatcher = provider.io

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(provider: DispatcherProvider): CoroutineDispatcher = provider.default

    @Provides
    @MainDispatcher
    fun provideMainDispatcher(provider: DispatcherProvider): CoroutineDispatcher = provider.main

    @Provides
    @Singleton
    fun provideAppContext(
        @ApplicationContext context: Context,
    ): Context = context
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context,
        openHelperFactoryProvider: DatabaseOpenHelperFactoryProvider,
        keyManager: DefaultKeyManager,
        cipherMigrator: DatabaseCipherMigrator,
    ): SynapseDatabase {
        var dbRef: SynapseDatabase? = null
        val db =
            Room.databaseBuilder(
                context,
                SynapseDatabase::class.java,
                SynapseDatabase.DB_NAME,
            )
                .openHelperFactory(openHelperFactoryProvider.create(context))
                .addMigrations(
                    StyleTwinMigrations.MIGRATION_1_2,
                    StyleTwinMigrations.MIGRATION_2_3,
                )
                // Destructive migrations are deliberately NOT enabled; add explicit Migration(v, v+1) objects.
                .build()
        dbRef = db
        keyManager.registerDatabaseRekeyHook { newKeyBytes ->
            val currentDb = dbRef ?: return@registerDatabaseRekeyHook false
            if (!currentDb.isOpen) return@registerDatabaseRekeyHook false
            cipherMigrator.rekeyOpenDatabase(currentDb.openHelper.writableDatabase, newKeyBytes)
        }
        return db
    }

    @Provides
    fun provideChatDao(db: SynapseDatabase): ChatDao = db.chatDao()

    @Provides
    fun provideSortedFileDao(db: SynapseDatabase): SortedFileDao = db.sortedFileDao()

    @Provides
    fun provideJunkQueueDao(db: SynapseDatabase): JunkQueueDao = db.junkQueueDao()

    @Provides
    fun provideRulesDao(db: SynapseDatabase): RulesDao = db.rulesDao()

    @Provides
    fun provideAttributionSignalDao(db: SynapseDatabase): AttributionSignalDao = db.attributionSignalDao()

    @Provides
    fun provideCleanupAuditDao(db: SynapseDatabase): CleanupAuditDao = db.cleanupAuditDao()

    @Provides
    fun provideCryptoAuditDao(db: SynapseDatabase): CryptoAuditDao = db.cryptoAuditDao()

    @Provides
    fun provideTrustedPeerDao(db: SynapseDatabase): TrustedPeerDao = db.trustedPeerDao()

    @Provides
    fun provideImportedArchiveReplayDao(db: SynapseDatabase): ImportedArchiveReplayDao = db.importedArchiveReplayDao()

    @Provides
    fun provideCryptoArchiveDao(db: SynapseDatabase): CryptoArchiveDao = db.cryptoArchiveDao()
}
