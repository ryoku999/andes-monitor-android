package com.example.andes_monitor_android.data.sms

import android.content.Context
import android.content.SharedPreferences
import androidx.room.withTransaction
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.andes_monitor_android.data.GatewayBinding
import com.example.andes_monitor_android.data.GatewayHttpException
import com.example.andes_monitor_android.data.GatewayRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object SmsSync {
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun enqueue(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "andes-sms-upload", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SmsWorker>().setConstraints(connected).build(),
        )
    }

    fun alerts(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "andes-sms-alerts", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<SmsAlertWorker>().build(),
        )
    }

    internal fun retry(context: Context, millis: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "andes-sms-delayed", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SmsRetryWorker>().setConstraints(connected)
                .setInitialDelay(millis, TimeUnit.MILLISECONDS).build(),
        )
    }

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "andes-sms-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SmsWorker>(15, TimeUnit.MINUTES).setConstraints(connected).build(),
        )
        alerts(context)
        enqueue(context)
    }
}

class SmsRetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SmsSync.enqueue(applicationContext)
        return Result.success()
    }
}

class SmsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = execution.withLock {
        val repository = GatewayRepository.get(applicationContext)
        val binding = repository.binding() ?: return@withLock Result.success()
        val key = binding.smsKey
        val db = SmsDatabase.get(applicationContext)
        val dao = db.sms()
        val timing = applicationContext.getSharedPreferences("sms_sync_timing", Context.MODE_PRIVATE)
        val remaining = timing.getLong(key, 0L) - System.currentTimeMillis()
        if (remaining > 0) {
            SmsSync.retry(applicationContext, remaining)
            return@withLock Result.success()
        }
        try {
            val config = repository.authorized(binding) { api, token -> api.smsConfig(token) }
            val cached = dao.catalog(key)
            val published = if (config.optBoolean("configured") &&
                (cached == null || cached.publishedAt == null || config.optInt("version") > cached.version)
            ) readSmsCatalog(key, config) else null
            if (published != null) db.withTransaction {
                if (published.version >= (dao.catalog(key)?.version ?: 0)) dao.saveCatalog(published)
            }
            if (dao.hasPending(key)) report(repository, binding, db, key)
            repeat(8) {
                val now = System.currentTimeMillis()
                val batch = db.withTransaction {
                    val first = dao.oldest(key, now)
                    if (first.isNotEmpty()) dao.lease(first.map { it.clientEventId }, now + leaseMs)
                    val next = dao.priority(key, now, 12 - first.size)
                    if (next.isNotEmpty()) dao.lease(next.map { it.clientEventId }, now + leaseMs)
                    first + next
                }
                if (batch.isEmpty()) {
                    report(repository, binding, db, key)
                    if (dao.hasPending(key)) return@withLock Result.retry()
                    timing.edit().remove(key).remove("$key|attempt").apply()
                    return@withLock Result.success()
                }
                if (upload(repository, binding, db, batch)) return@withLock defer(timing, key)
            }
            report(repository, binding, db, key)
            if (dao.hasPending(key)) Result.retry() else {
                timing.edit().remove(key).remove("$key|attempt").apply()
                Result.success()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: GatewayHttpException) {
            if (error.code == "GATEWAY_CREDENTIAL_UNAVAILABLE" || error.status == 403) {
                dao.removeCatalog(key)
                Result.success()
            } else if (error.status == 429 || error.status >= 500 || error.retryAfterMillis != null) {
                defer(timing, key, error.retryAfterMillis)
            } else Result.retry()
        } catch (_: IOException) {
            defer(timing, key)
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private fun defer(timing: SharedPreferences, key: String, serverDelay: Long? = null): Result {
        val attemptKey = "$key|attempt"
        val attempt = timing.getInt(attemptKey, 0).coerceIn(0, 5)
        val backoff = (30_000L shl attempt).coerceAtMost(900_000L)
        val delay = if (serverDelay == null) {
            backoff + Random.nextLong(1_000L, backoff / 4)
        } else {
            serverDelay.coerceAtLeast(5_000L) + Random.nextLong(500L, 3_000L)
        }
        timing.edit().putLong(key, System.currentTimeMillis() + delay).putInt(attemptKey, attempt + 1).apply()
        SmsSync.retry(applicationContext, delay)
        return Result.success()
    }

    private suspend fun report(repository: GatewayRepository, binding: GatewayBinding, db: SmsDatabase, key: String) {
        val body = receiverHealth(applicationContext, db, key)
        try {
            repository.authorized(binding) { api, token -> api.reportHealth(token, body) }
        } catch (error: GatewayHttpException) {
            if (error.status != 404) throw error
        }
    }

    private suspend fun upload(
        repository: GatewayRepository, binding: GatewayBinding, db: SmsDatabase, batch: List<SmsOutbox>,
    ): Boolean {
        val dao = db.sms()
        val ids = batch.map { it.clientEventId }
        try {
            val events = JSONArray()
            batch.forEach { events.put(it.requestBody()) }
            val body = JSONObject().put("protocolVersion", 1).put("events", events)
            val receipts = repository.authorized(binding) { api, token -> api.uploadSms(token, body) }
                .getJSONArray("receipts")
            check(receipts.length() == batch.size)
            val statuses = batch.mapIndexed { index, sms ->
                val receipt = receipts.getJSONObject(index)
                check(receipt.getString("clientEventId") == sms.clientEventId)
                when (receipt.getString("status")) {
                    "ACCEPTED", "DUPLICATE" -> Triple(sms.clientEventId, "SYNCED", null)
                    "REJECTED" -> Triple(sms.clientEventId, "REJECTED", receipt.getString("reason"))
                    "RETRYABLE" -> Triple(sms.clientEventId, "PENDING", null)
                    else -> error("Confirmación desconocida")
                }
            }
            db.withTransaction {
                val now = System.currentTimeMillis()
                statuses.filter { it.second != "PENDING" }.forEach { (id, status, reason) -> dao.settle(id, status, reason, now) }
            }
            return statuses.any { it.second == "PENDING" }
        } finally {
            withContext(NonCancellable) { dao.lease(ids, 0) }
        }
    }

    private companion object {
        val execution = Mutex()
        const val leaseMs = 180_000L
    }
}
