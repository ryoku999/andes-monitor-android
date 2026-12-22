package com.example.andes_monitor_android.data.sms

import android.content.Context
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
import com.example.andes_monitor_android.data.GatewayHttpException
import com.example.andes_monitor_android.data.GatewayRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object SmsSync {
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun enqueue(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "andes-sms-upload", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SmsWorker>().setConstraints(connected).build(),
        )
    }

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "andes-sms-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SmsWorker>(15, TimeUnit.MINUTES).setConstraints(connected).build(),
        )
        enqueue(context)
    }
}

class SmsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = execution.withLock {
        val repository = GatewayRepository.get(applicationContext)
        val binding = repository.binding() ?: return@withLock Result.success()
        val key = binding.smsKey
        val db = SmsDatabase.get(applicationContext)
        val dao = db.sms()
        try {
            val config = repository.authorized(binding) { api, token -> api.smsConfig(token) }
            db.withTransaction {
                if (!config.getBoolean("configured")) {
                    dao.removeCatalog(key)
                } else {
                    val version = config.getInt("version")
                    val payload = config.getJSONObject("payload")
                    check(config.getInt("schemaVersion") == 1 && payload.getInt("parserVersion") == 1)
                    if (version >= (dao.catalog(key)?.version ?: 0)) dao.saveCatalog(SmsCatalog(key, version, payload.toString()))
                }
            }
            repeat(8) {
                val batch = dao.pending(key)
                if (batch.isEmpty()) return@withLock Result.success()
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
                    statuses.filter { it.second != "PENDING" }.forEach { (id, status, reason) -> dao.settle(id, status, reason) }
                }
                if (statuses.any { it.second == "PENDING" }) return@withLock Result.retry()
            }
            if (dao.pending(key).isEmpty()) Result.success() else Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (error: GatewayHttpException) {
            if (error.code == "GATEWAY_CREDENTIAL_UNAVAILABLE") {
                dao.removeCatalog(key)
                Result.success()
            } else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private companion object {
        val execution = Mutex()
    }
}
