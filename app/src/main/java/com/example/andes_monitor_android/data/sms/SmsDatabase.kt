package com.example.andes_monitor_android.data.sms

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import org.json.JSONObject

@Entity
data class SmsCatalog(@PrimaryKey val bindingKey: String, val version: Int, val payload: String, val publishedAt: Long?)

@Entity
data class CaptureCounter(@PrimaryKey val bindingKey: String, val epoch: String, val lastSequence: Int)

@Entity(indices = [
    Index(value = ["bindingKey", "fingerprint"]),
    Index(value = ["bindingKey", "status", "captureSeq"]),
])
data class SmsOutbox(
    @PrimaryKey val clientEventId: String,
    val bindingKey: String,
    val fingerprint: String,
    val captureEpoch: String,
    val captureSeq: Int,
    val sender: String,
    val rawBody: String,
    val capturedAt: Long,
    val smsTimestamp: Long,
    val configVersion: Int,
    val parserVersion: Int,
    val eventTypeCode: String,
    val areaKind: String,
    val parseStatus: String,
    val status: String = "PENDING",
    val rejectionReason: String? = null,
    @ColumnInfo(defaultValue = "0") val leaseUntil: Long = 0,
    val alertPostedAt: Long? = null,
    val acknowledgedAt: Long? = null,
    val settledAt: Long? = null,
) {
    fun requestBody(): JSONObject = JSONObject()
        .put("clientEventId", clientEventId)
        .put("captureEpoch", captureEpoch)
        .put("captureSeq", captureSeq)
        .put("sender", sender)
        .put("rawBody", rawBody)
        .put("capturedAt", Instant.ofEpochMilli(capturedAt).toString())
        .put("smsTimestamp", if (smsTimestamp > 0) Instant.ofEpochMilli(smsTimestamp).toString() else JSONObject.NULL)
        .put("configVersion", configVersion)
        .put("localParserVersion", parserVersion)
        .put("localClassification", JSONObject().put("eventTypeCode", eventTypeCode)
            .put("areaKind", areaKind).put("parseStatus", parseStatus))
}

data class SmsCounts(val pending: Int, val synced: Int, val rejected: Int)

@Dao
interface SmsDao {
    @Query("SELECT * FROM SmsCatalog WHERE bindingKey = :key")
    suspend fun catalog(key: String): SmsCatalog?

    @Query("SELECT * FROM SmsCatalog WHERE bindingKey = :key")
    fun watchCatalog(key: String): Flow<SmsCatalog?>

    @Upsert
    suspend fun saveCatalog(catalog: SmsCatalog)

    @Query("DELETE FROM SmsCatalog WHERE bindingKey = :key")
    suspend fun removeCatalog(key: String)

    @Query("SELECT * FROM CaptureCounter WHERE bindingKey = :key")
    suspend fun counter(key: String): CaptureCounter?

    @Upsert
    suspend fun saveCounter(counter: CaptureCounter)

    @Insert
    suspend fun add(row: SmsOutbox)

    @Query("SELECT EXISTS(SELECT 1 FROM SmsOutbox WHERE bindingKey = :key AND fingerprint = :fingerprint AND capturedAt >= :since)")
    suspend fun alreadyCaptured(key: String, fingerprint: String, since: Long): Boolean

    @Query("""
        SELECT * FROM SmsOutbox WHERE bindingKey = :key AND status = 'PENDING' AND leaseUntil <= :now
        ORDER BY capturedAt, captureSeq LIMIT 3
    """)
    suspend fun oldest(key: String, now: Long): List<SmsOutbox>

    @Query("""
        SELECT * FROM SmsOutbox WHERE bindingKey = :key AND status = 'PENDING' AND leaseUntil <= :now
        ORDER BY CASE WHEN eventTypeCode IN ('PANIC_ALARM', 'ROBBERY_ALARM', 'ROBBERY_VERIFIED') THEN 0 ELSE 1 END,
            capturedAt, captureSeq LIMIT :limit
    """)
    suspend fun priority(key: String, now: Long, limit: Int): List<SmsOutbox>

    @Query("UPDATE SmsOutbox SET leaseUntil = :until WHERE clientEventId IN (:ids)")
    suspend fun lease(ids: List<String>, until: Long)

    @Query("SELECT EXISTS(SELECT 1 FROM SmsOutbox WHERE bindingKey = :key AND status = 'PENDING')")
    suspend fun hasPending(key: String): Boolean

    @Query("""
        SELECT COUNT(CASE WHEN status = 'PENDING' THEN 1 END) AS pending,
            MIN(CASE WHEN status = 'PENDING' THEN capturedAt END) AS oldest,
            MIN(CASE WHEN captureEpoch = :epoch AND status != 'SYNCED' THEN captureSeq END) AS firstUnconfirmed
        FROM SmsOutbox WHERE bindingKey = :key
    """)
    suspend fun health(key: String, epoch: String): QueueSnapshot

    @Query("""
        SELECT * FROM SmsOutbox WHERE bindingKey = :key AND alertPostedAt IS NULL AND acknowledgedAt IS NULL
            AND capturedAt >= :since AND eventTypeCode IN ('PANIC_ALARM', 'ROBBERY_ALARM', 'ROBBERY_VERIFIED')
        ORDER BY capturedAt, captureSeq LIMIT 30
    """)
    suspend fun unannounced(key: String, since: Long): List<SmsOutbox>

    @Query("UPDATE SmsOutbox SET alertPostedAt = :at WHERE clientEventId = :id")
    suspend fun markAnnounced(id: String, at: Long)

    @Query("UPDATE SmsOutbox SET acknowledgedAt = :at WHERE bindingKey = :key AND clientEventId = :id AND acknowledgedAt IS NULL")
    suspend fun acknowledge(key: String, id: String, at: Long)

    @Query("SELECT * FROM SmsOutbox WHERE bindingKey = :key ORDER BY capturedAt DESC, captureSeq DESC LIMIT 50")
    fun watchEvents(key: String): Flow<List<SmsOutbox>>

    @Query("SELECT MAX(settledAt) FROM SmsOutbox WHERE bindingKey = :key AND status = 'SYNCED'")
    fun watchConfirmation(key: String): Flow<Long?>

    @Query("SELECT MAX(capturedAt) FROM SmsOutbox WHERE bindingKey = :key")
    fun watchCapture(key: String): Flow<Long?>

    @Query("UPDATE SmsOutbox SET status = :status, rejectionReason = :reason, rawBody = '', sender = '', leaseUntil = 0, settledAt = :at WHERE clientEventId = :id")
    suspend fun settle(id: String, status: String, reason: String?, at: Long)

    @Query("SELECT rejectionReason FROM SmsOutbox WHERE bindingKey = :key AND status = 'REJECTED' ORDER BY capturedAt DESC, captureSeq DESC LIMIT 1")
    fun watchRejection(key: String): Flow<String?>

    @Query("""
        SELECT COUNT(CASE WHEN status = 'PENDING' THEN 1 END) AS pending,
               COUNT(CASE WHEN status = 'SYNCED' THEN 1 END) AS synced,
               COUNT(CASE WHEN status = 'REJECTED' THEN 1 END) AS rejected
        FROM SmsOutbox WHERE bindingKey = :key
    """)
    fun watchCounts(key: String): Flow<SmsCounts>
}

@Database(entities = [SmsCatalog::class, CaptureCounter::class, SmsOutbox::class], version = 2)
abstract class SmsDatabase : RoomDatabase() {
    abstract fun sms(): SmsDao

    companion object {
        @Volatile private var instance: SmsDatabase? = null

        fun get(context: Context): SmsDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, SmsDatabase::class.java, "andes_sms.db")
                .addMigrations(smsUpgrade)
                .build().also { instance = it }
        }
    }
}
private val smsUpgrade = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE SmsCatalog ADD COLUMN publishedAt INTEGER")
        db.execSQL("ALTER TABLE SmsOutbox ADD COLUMN leaseUntil INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE SmsOutbox ADD COLUMN alertPostedAt INTEGER")
        db.execSQL("ALTER TABLE SmsOutbox ADD COLUMN acknowledgedAt INTEGER")
        db.execSQL("ALTER TABLE SmsOutbox ADD COLUMN settledAt INTEGER")
        db.execSQL("UPDATE SmsOutbox SET alertPostedAt = capturedAt")
    }
}
