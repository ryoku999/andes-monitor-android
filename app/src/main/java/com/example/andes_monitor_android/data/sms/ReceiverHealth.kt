package com.example.andes_monitor_android.data.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.StatFs
import androidx.room.withTransaction
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class QueueSnapshot(val pending: Int, val oldest: Long?, val firstUnconfirmed: Int?)

internal suspend fun receiverHealth(context: Context, db: SmsDatabase, key: String): JSONObject {
    val dao = db.sms()
    val body = db.withTransaction {
        val counter = dao.counter(key) ?: CaptureCounter(key, UUID.randomUUID().toString(), 0).also { dao.saveCounter(it) }
        val stats = dao.health(key, counter.epoch)
        val config = dao.catalog(key)
        JSONObject().put("configVersion", config?.version ?: JSONObject.NULL)
            .put("pendingCount", stats.pending)
            .put("oldestPendingAt", stats.oldest?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
            .put("captureEpoch", counter.epoch)
            .put("persistedWatermark", counter.lastSequence)
            .put("confirmedWatermark", stats.firstUnconfirmed?.minus(1) ?: counter.lastSequence)
    }
    val notifications = SmsAlerts.configure(context)
    val network = context.getSystemService(ConnectivityManager::class.java)
    val capability = network.getNetworkCapabilities(network.activeNetwork)
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    return body.put("reportedAt", Instant.now().toString()).put("appVersion", version)
        .put("smsPermissionGranted", context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED)
        .put("notificationChannels", JSONObject()
            .put("robbery", SmsAlerts.audible(notifications, AlarmChannel.ROBBERY))
            .put("panic", SmsAlerts.audible(notifications, AlarmChannel.PANIC)))
        .put("connected", capability != null)
        .put("freeSpaceBytes", StatFs(context.filesDir.absolutePath).availableBytes)
}
