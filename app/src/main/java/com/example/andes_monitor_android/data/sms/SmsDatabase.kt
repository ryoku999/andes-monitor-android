package com.example.andes_monitor_android.data.sms

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import org.json.JSONObject

@Entity
data class SmsCatalog(@PrimaryKey val bindingKey: String, val version: Int, val payload: String)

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

    @Query("SELECT version FROM SmsCatalog WHERE bindingKey = :key")
    fun watchVersion(key: String): Flow<Int?>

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

    @Query("SELECT * FROM SmsOutbox WHERE bindingKey = :key AND status = 'PENDING' ORDER BY capturedAt, captureSeq LIMIT 12")
    suspend fun pending(key: String): List<SmsOutbox>

    @Query("UPDATE SmsOutbox SET status = :status, rejectionReason = :reason, rawBody = '', sender = '' WHERE clientEventId = :id")
    suspend fun settle(id: String, status: String, reason: String?)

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

@Database(entities = [SmsCatalog::class, CaptureCounter::class, SmsOutbox::class], version = 1)
abstract class SmsDatabase : RoomDatabase() {
    abstract fun sms(): SmsDao

    companion object {
        @Volatile private var instance: SmsDatabase? = null

        fun get(context: Context): SmsDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, SmsDatabase::class.java, "andes_sms.db")
                .build().also { instance = it }
        }
    }
}
