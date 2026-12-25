package com.synapse.wa.styletwin.data.security

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.synapse.wa.crypto.CryptoMigrationCoordinator
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.DefaultKeyManager
import com.synapse.wa.data.db.SynapseDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Provides a [SupportSQLiteOpenHelper.Factory] for Room (encrypted in prod, overridable in tests). */
interface DatabaseOpenHelperFactoryProvider {
    fun create(context: Context): SupportSQLiteOpenHelper.Factory
}

/**
 * Production SQLCipher [SupportOpenHelperFactory] provider that loads `libsqlcipher.so`,
 * runs crash-safe v1 -> v2 key migration ONLY when legacy files exist on disk, converts any
 * plaintext v1 SQLite DB before Room opens, and supplies the Envelope v2 protected 32-byte `DEK_DB`.
 */
@Singleton
class ProductionCipherOpenHelperFactoryProvider
    @Inject
    constructor(
        private val keyProvider: DatabaseKeyProvider,
        private val cipherMigrator: DatabaseCipherMigrator,
        private val migrationCoordinator: dagger.Lazy<CryptoMigrationCoordinator>,
    ) : DatabaseOpenHelperFactoryProvider {
        override fun create(context: Context): SupportSQLiteOpenHelper.Factory {
            cipherMigrator.loadSqlCipherNativeLib()
            val dbFile = context.getDatabasePath(SynapseDatabase.DB_NAME)
            val dekStoreFile =
                File(
                    File(context.filesDir, DefaultKeyManager.CRYPTO_DIR_NAME),
                    DefaultKeyManager.DEK_STORE_FILENAME,
                )
            val datastoreDir = File(context.filesDir, "datastore")
            val hasLegacyState =
                !dekStoreFile.exists() &&
                    (
                        dbFile.exists() ||
                            File(datastoreDir, "style_twin_prefs.preferences_pb").exists() ||
                            File(datastoreDir, "synapse_prefs.preferences_pb").exists()
                    )
            if (hasLegacyState) {
                val migrationResult =
                    runBlocking {
                        withTimeoutOrNull(STARTUP_MIGRATION_TIMEOUT_MS) {
                            migrationCoordinator.get().runMigrationIfNeeded()
                        }
                    }
                when (migrationResult) {
                    null -> Timber.e("Startup crypto migration timed out; continuing safely")
                    is CryptoResult.Failure ->
                        Timber.e("Startup crypto migration failed: %s", migrationResult.error)
                    is CryptoResult.Success -> Unit
                }
            }
            val keyBytes = keyProvider.getOrCreateDatabaseKey()
            cipherMigrator.ensureEncryptedIfPlaintext(dbFile, keyBytes)
            return SupportOpenHelperFactory(keyBytes)
        }

        private companion object {
            const val STARTUP_MIGRATION_TIMEOUT_MS = 10_000L
        }
    }

/**
 * Atomic pre-open SQLCipher migration and live `PRAGMA rekey` (`changePassword(ByteArray)`) utility.
 */
@Singleton
class DatabaseCipherMigrator
    @Inject
    constructor() {
        @Volatile
        private var nativeLoaded = false

        fun loadSqlCipherNativeLib() {
            if (!nativeLoaded) {
                synchronized(this) {
                    if (!nativeLoaded) {
                        System.loadLibrary("sqlcipher")
                        nativeLoaded = true
                    }
                }
            }
        }

        /** Checks the 16-byte SQLite plaintext header magic string without opening via SQLite. */
        fun isPlaintextSqliteFile(dbFile: File): Boolean {
            if (!dbFile.exists() || !dbFile.isFile || dbFile.length() < SQLITE_HEADER_BYTES.size) {
                return false
            }
            val header = ByteArray(SQLITE_HEADER_BYTES.size)
            FileInputStream(dbFile).use { stream ->
                var offset = 0
                while (offset < header.size) {
                    val read = stream.read(header, offset, header.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < header.size) return false
            }
            return header.contentEquals(SQLITE_HEADER_BYTES)
        }

        /**
         * Live-rekeys an already-open SQLCipher [SupportSQLiteDatabase] using raw `byte[]`
         * (`SQLiteDatabase.changePassword(ByteArray)` -> `PRAGMA rekey`) without string allocation,
         * and verifies `PRAGMA quick_check == "ok"`. Returns `false` if [db] is not SQLCipher-backed.
         */
        fun rekeyOpenDatabase(
            db: SupportSQLiteDatabase,
            newKeyBytes: ByteArray,
        ): Boolean {
            require(newKeyBytes.size == KeystoreMasterKeyManager.DB_KEY_BYTES) {
                "Invalid database key length: ${newKeyBytes.size}"
            }
            val sqlCipherDb = db as? SQLiteDatabase ?: return false
            return try {
                sqlCipherDb.changePassword(newKeyBytes)
                sqlCipherDb.rawQuery("PRAGMA quick_check;", null).use { cursor ->
                    check(cursor.moveToFirst() && cursor.getString(0) == "ok") {
                        "SQLCipher quick_check failed after live rekey"
                    }
                }
                true
            } finally {
                newKeyBytes.fill(0)
            }
        }

        /**
         * Runs `PRAGMA quick_check` on an encrypted [dbFile] opened with [keyBytes].
         */
        fun verifySqlCipherIntegrity(
            dbFile: File,
            keyBytes: ByteArray,
        ): Boolean {
            if (!dbFile.exists() || isPlaintextSqliteFile(dbFile)) return false
            loadSqlCipherNativeLib()
            val encDb =
                SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    keyBytes,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                    null,
                )
            return try {
                encDb.rawQuery("PRAGMA quick_check;", null).use { cursor ->
                    cursor.moveToFirst() && cursor.getString(0) == "ok"
                }
            } finally {
                encDb.close()
            }
        }

        /**
         * If [dbFile] is an existing unencrypted SQLite file, atomically converts it into a
         * SQLCipher-encrypted DB using `sqlcipher_export`, verifies integrity & `chats` row count,
         * and replaces [dbFile] alongside stale `-wal` / `-shm` files.
         */
        fun ensureEncryptedIfPlaintext(
            dbFile: File,
            keyBytes: ByteArray,
        ) {
            if (!isPlaintextSqliteFile(dbFile)) return
            require(keyBytes.size == KeystoreMasterKeyManager.DB_KEY_BYTES) {
                "Invalid database key length: ${keyBytes.size}"
            }
            loadSqlCipherNativeLib()
            val tempEncFile = File(dbFile.parentFile, "${dbFile.name}.enc_tmp")
            val backupPlainFile = File(dbFile.parentFile, "${dbFile.name}.plain_bak")
            tempEncFile.delete()
            backupPlainFile.delete()

            var origVersion = 0
            var origChatsCount = -1L

            val plainDb =
                SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    "",
                    null,
                    SQLiteDatabase.OPEN_READWRITE,
                    null,
                )
            try {
                origVersion = queryScalarInt(plainDb, "PRAGMA user_version")
                origChatsCount = countChatsIfExists(plainDb)
                val escapedPath = tempEncFile.absolutePath.replace("'", "''")
                val hexChars = toHexCharArray(keyBytes)
                try {
                    val keyLiteral = String(hexChars)
                    plainDb.rawExecSQL("ATTACH DATABASE '$escapedPath' AS encrypted KEY \"x'$keyLiteral'\";")
                } finally {
                    hexChars.fill('\u0000')
                }
                plainDb.rawExecSQL("SELECT sqlcipher_export('encrypted');")
                plainDb.rawExecSQL("DETACH DATABASE encrypted;")
            } finally {
                plainDb.close()
            }

            verifyEncryptedDatabase(tempEncFile, keyBytes, origVersion, origChatsCount)

            val walFile = File("${dbFile.absolutePath}-wal")
            val shmFile = File("${dbFile.absolutePath}-shm")
            walFile.delete()
            shmFile.delete()

            if (!dbFile.renameTo(backupPlainFile)) {
                tempEncFile.delete()
                error("Unable to stage plaintext DB backup before atomic cipher swap")
            }
            if (!tempEncFile.renameTo(dbFile)) {
                backupPlainFile.renameTo(dbFile)
                error("Unable to promote encrypted DB; restored original plaintext DB")
            }
            backupPlainFile.delete()
            Timber.i("Migrated plaintext DB to SQLCipher (user_version=%d)", origVersion)
        }

        private fun verifyEncryptedDatabase(
            encFile: File,
            keyBytes: ByteArray,
            expectedVersion: Int,
            expectedChatsCount: Long,
        ) {
            check(!isPlaintextSqliteFile(encFile)) {
                "Encrypted DB staging file still exposes plaintext SQLite header"
            }
            val encDb =
                SQLiteDatabase.openDatabase(
                    encFile.absolutePath,
                    keyBytes,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                    null,
                )
            try {
                encDb.rawQuery("PRAGMA quick_check;", null).use { cursor ->
                    check(cursor.moveToFirst() && cursor.getString(0) == "ok") {
                        "SQLCipher quick_check failed after migration"
                    }
                }
                val newVersion = queryScalarInt(encDb, "PRAGMA user_version")
                check(newVersion == expectedVersion) {
                    "SQLCipher user_version mismatch: expected=$expectedVersion actual=$newVersion"
                }
                if (expectedChatsCount >= 0L) {
                    val newCount = countChatsIfExists(encDb)
                    check(newCount == expectedChatsCount) {
                        "SQLCipher chats row count mismatch: expected=$expectedChatsCount actual=$newCount"
                    }
                }
            } finally {
                encDb.close()
            }
        }

        private fun queryScalarInt(
            db: SQLiteDatabase,
            sql: String,
        ): Int =
            db.rawQuery(sql, null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }

        private fun countChatsIfExists(db: SQLiteDatabase): Long {
            val tableExists =
                db.rawQuery(
                    "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='chats'",
                    null,
                ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
            if (!tableExists) return -1L
            return db.rawQuery("SELECT count(*) FROM chats", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }

        private fun toHexCharArray(bytes: ByteArray): CharArray {
            val hexDigits = "0123456789abcdef"
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = hexDigits[v ushr 4]
                out[i * 2 + 1] = hexDigits[v and 0x0F]
            }
            return out
        }

        companion object {
            private val SQLITE_HEADER_BYTES = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        }
    }
