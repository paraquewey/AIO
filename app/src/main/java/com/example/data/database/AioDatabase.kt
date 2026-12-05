package com.example.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.core.config.AppBuildMode
import org.json.JSONArray

@Database(
    entities = [TunnelProfileEntity::class],
    version = 8,
    exportSchema = false
)
abstract class AioDatabase : RoomDatabase() {
    abstract fun tunnelProfileDao(): TunnelProfileDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN dnsServerSecondary TEXT NOT NULL DEFAULT '1.0.0.1'")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN useCustomDns INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN httpRequestMethod TEXT NOT NULL DEFAULT 'CONNECT'")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN httpRequestPath TEXT NOT NULL DEFAULT '/'")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN upgradeWebSocket INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tunnel_profiles_new (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        protocolName TEXT NOT NULL,
                        host TEXT NOT NULL,
                        port INTEGER NOT NULL,
                        username TEXT NOT NULL,
                        authMethodName TEXT NOT NULL,
                        jumpHostEnabled INTEGER NOT NULL,
                        jumpHost TEXT NOT NULL,
                        jumpPort INTEGER NOT NULL,
                        jumpUsername TEXT NOT NULL,
                        jumpAuthMethodName TEXT NOT NULL,
                        transportName TEXT NOT NULL,
                        tlsEnabled INTEGER NOT NULL,
                        tlsServerName TEXT NOT NULL,
                        tlsAlpn TEXT NOT NULL,
                        verifyTlsCertificate INTEGER NOT NULL,
                        rawHttpPayload TEXT NOT NULL DEFAULT '',
                        dnsModeName TEXT NOT NULL,
                        useCustomDns INTEGER NOT NULL DEFAULT 0,
                        dnsServer TEXT NOT NULL,
                        dnsServerSecondary TEXT NOT NULL DEFAULT '1.0.0.1',
                        dohUrl TEXT NOT NULL,
                        enableIpv6 INTEGER NOT NULL,
                        bypassLan INTEGER NOT NULL,
                        mtu INTEGER NOT NULL,
                        splitTunnelModeName TEXT NOT NULL,
                        splitTunnelPackagesJson TEXT NOT NULL,
                        category TEXT NOT NULL,
                        colorTagHex INTEGER NOT NULL,
                        tagsJson TEXT NOT NULL,
                        isFavorite INTEGER NOT NULL,
                        lastLatencyMs INTEGER,
                        createdAtMillis INTEGER NOT NULL,
                        updatedAtMillis INTEGER NOT NULL,
                        rawNativeConfigJson TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO tunnel_profiles_new (
                        id, name, protocolName, host, port, username, authMethodName,
                        jumpHostEnabled, jumpHost, jumpPort, jumpUsername, jumpAuthMethodName,
                        transportName, tlsEnabled, tlsServerName, tlsAlpn, verifyTlsCertificate,
                        rawHttpPayload, dnsModeName, useCustomDns, dnsServer, dnsServerSecondary,
                        dohUrl, enableIpv6, bypassLan, mtu, splitTunnelModeName,
                        splitTunnelPackagesJson, category, colorTagHex, tagsJson,
                        isFavorite, lastLatencyMs, createdAtMillis, updatedAtMillis, rawNativeConfigJson
                    )
                    SELECT
                        id, name, protocolName, host, port, username, authMethodName,
                        jumpHostEnabled, jumpHost, jumpPort, jumpUsername, jumpAuthMethodName,
                        transportName, tlsEnabled, tlsServerName, tlsAlpn, verifyTlsCertificate,
                        '' AS rawHttpPayload, dnsModeName, useCustomDns, dnsServer, dnsServerSecondary,
                        dohUrl, enableIpv6, bypassLan, mtu, splitTunnelModeName,
                        splitTunnelPackagesJson, category, colorTagHex, tagsJson,
                        isFavorite, lastLatencyMs, createdAtMillis, updatedAtMillis, rawNativeConfigJson
                    FROM tunnel_profiles
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE tunnel_profiles")
                db.execSQL("ALTER TABLE tunnel_profiles_new RENAME TO tunnel_profiles")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN udpgwPort INTEGER NOT NULL DEFAULT 7300")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN serverMessageModeName TEXT NOT NULL DEFAULT 'ORIGINAL'")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN customServerMessageHtml TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN serverNumber INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN editCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN expiresAtMillis INTEGER")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN healthStatusName TEXT NOT NULL DEFAULT 'UNTESTED'")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN healthFailureReason TEXT")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN noteHtmlEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN noteHtml TEXT NOT NULL DEFAULT ''")
            }
        }

        internal fun ensureRemoteIdTriggers(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS aio_trg_remote_id_unique_insert
                BEFORE INSERT ON tunnel_profiles
                WHEN NEW.remoteId IS NOT NULL
                BEGIN
                    SELECT CASE WHEN EXISTS (
                        SELECT 1 FROM tunnel_profiles
                        WHERE remoteId = NEW.remoteId AND id != NEW.id
                    ) THEN RAISE(ABORT, 'UNIQUE constraint failed: tunnel_profiles.remoteId') END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS aio_trg_remote_id_unique_update
                BEFORE UPDATE ON tunnel_profiles
                WHEN NEW.remoteId IS NOT NULL
                BEGIN
                    SELECT CASE WHEN EXISTS (
                        SELECT 1 FROM tunnel_profiles
                        WHERE remoteId = NEW.remoteId AND id != NEW.id
                    ) THEN RAISE(ABORT, 'UNIQUE constraint failed: tunnel_profiles.remoteId') END;
                END
                """.trimIndent()
            )
        }

        internal fun createMigration7To8(isAdminMode: Boolean = AppBuildMode.isAdminMode): Migration =
            object : Migration(7, 8) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN originName TEXT NOT NULL DEFAULT 'LOCAL'")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN remoteId TEXT")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN catalogVersion INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN secretRevision INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN isEditable INTEGER NOT NULL DEFAULT 1")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN isExportable INTEGER NOT NULL DEFAULT 1")
                    db.execSQL("ALTER TABLE tunnel_profiles ADD COLUMN pendingPrune INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_tunnel_profiles_remoteId ON tunnel_profiles(remoteId)")
                    ensureRemoteIdTriggers(db)

                    if (!isAdminMode) {
                        val idsToPromote = mutableListOf<Pair<String, String>>()
                        db.query("SELECT id, tagsJson, remoteId FROM tunnel_profiles").use { cursor ->
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(0)
                                val tagsJson = cursor.getString(1) ?: "[]"
                                val existingRemoteId = if (cursor.isNull(2)) null else cursor.getString(2)
                                if (hasExactCloudCatalogTag(tagsJson)) {
                                    idsToPromote += id to (existingRemoteId ?: id)
                                }
                            }
                        }
                        for ((id, resolvedRemoteId) in idsToPromote) {
                            db.execSQL(
                                """
                                UPDATE tunnel_profiles
                                SET originName = 'REMOTE',
                                    remoteId = COALESCE(remoteId, ?),
                                    isEditable = 0,
                                    isExportable = 0
                                WHERE id = ?
                                """.trimIndent(),
                                arrayOf(resolvedRemoteId, id)
                            )
                        }
                    }
                }
            }

        private fun hasExactCloudCatalogTag(tagsJson: String): Boolean {
            return runCatching {
                val arr = JSONArray(tagsJson)
                for (i in 0 until arr.length()) {
                    if (arr.optString(i) == "cloud-catalog") {
                        return@runCatching true
                    }
                }
                false
            }.getOrDefault(false)
        }

        val MIGRATION_7_8 = createMigration7To8()

        internal val TRIGGERS_CALLBACK = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                ensureRemoteIdTriggers(db)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                ensureRemoteIdTriggers(db)
            }
        }

        @Volatile
        private var instance: AioDatabase? = null

        @Volatile
        private var instanceAppContext: java.lang.ref.WeakReference<Context>? = null

        fun getInstance(context: Context): AioDatabase {
            val appCtx = context.applicationContext
            val existing = instance
            if (existing != null && instanceAppContext?.get() === appCtx) {
                return existing
            }
            return synchronized(this) {
                val rechecked = instance
                if (rechecked != null && instanceAppContext?.get() === appCtx) {
                    rechecked
                } else {
                    Room.databaseBuilder(
                        appCtx,
                        AioDatabase::class.java,
                        "aio_tunnel_vpn.db"
                    ).addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8
                    ).addCallback(TRIGGERS_CALLBACK)
                        .build().also {
                            instance = it
                            instanceAppContext = java.lang.ref.WeakReference(appCtx)
                        }
                }
            }
        }
    }
}
