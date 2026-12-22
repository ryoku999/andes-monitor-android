package com.example.andes_monitor_android.data.sms

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.andes_monitor_android.MainActivity
import com.example.andes_monitor_android.R
import com.example.andes_monitor_android.data.GatewayRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class AlarmChannel(val id: String, val label: String, val resource: String) {
    ROBBERY("andes_robbery_v1", "Robo", "alerta_robo"),
    PANIC("andes_panic_v1", "Pánico", "alerta_panico");

    companion object {
        fun from(code: String) = when (code) {
            "ROBBERY_ALARM", "ROBBERY_VERIFIED" -> ROBBERY
            "PANIC_ALARM" -> PANIC
            else -> null
        }
    }
}

internal object SmsAlerts {
    private val delivery = Mutex()

    fun configure(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).build()
        for (alarm in AlarmChannel.entries) {
            val sound = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(context.packageName).appendPath("raw").appendPath(alarm.resource).build()
            manager.createNotificationChannel(
                NotificationChannel(alarm.id, alarm.label, NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(sound, audio)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    enableVibration(true)
                },
            )
        }
        return manager
    }

    fun permission(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun audible(manager: NotificationManager, alarm: AlarmChannel): Boolean {
        val channel = manager.getNotificationChannel(alarm.id) ?: return false
        return manager.areNotificationsEnabled() && channel.importance >= NotificationManager.IMPORTANCE_DEFAULT &&
            channel.sound != null && channel.sound != Uri.EMPTY
    }

    suspend fun acknowledge(context: Context, key: String, id: String) = delivery.withLock {
        SmsDatabase.get(context).sms().acknowledge(key, id, System.currentTimeMillis())
        configure(context).cancel(id, 1)
    }

    suspend fun deliver(context: Context, key: String) = delivery.withLock {
        val manager = configure(context)
        if (!permission(context) || !manager.areNotificationsEnabled()) return@withLock
        val dao = SmsDatabase.get(context).sms()
        val openApp = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val now = System.currentTimeMillis()
        for (event in dao.unannounced(key, now - 15 * 60_000L)) {
            val alarm = AlarmChannel.from(event.eventTypeCode) ?: continue
            if (manager.getNotificationChannel(alarm.id).importance == NotificationManager.IMPORTANCE_NONE) continue
            val public = Notification.Builder(context, alarm.id)
                .setSmallIcon(R.drawable.ic_alarm_notification)
                .setContentTitle("Alerta de Andes Monitor").build()
            val notification = Notification.Builder(context, alarm.id)
                .setSmallIcon(R.drawable.ic_alarm_notification)
                .setContentTitle("Alerta de ${alarm.label.lowercase()}")
                .setContentText("Abre Andes Monitor para revisar la captura.")
                .setContentIntent(openApp)
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setWhen(event.capturedAt)
                .build()
            manager.notify(event.clientEventId, 1, notification)
            dao.markAnnounced(event.clientEventId, now)
        }
    }
}

class SmsAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val binding = GatewayRepository.get(applicationContext).binding() ?: return Result.success()
        SmsAlerts.deliver(applicationContext, binding.smsKey)
        return Result.success()
    }
}
