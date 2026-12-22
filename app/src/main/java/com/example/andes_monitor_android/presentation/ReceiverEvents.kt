package com.example.andes_monitor_android.presentation

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.andes_monitor_android.data.GatewayBinding
import com.example.andes_monitor_android.data.sms.AlarmChannel
import com.example.andes_monitor_android.data.sms.SmsAlerts
import com.example.andes_monitor_android.data.sms.SmsDatabase
import com.example.andes_monitor_android.data.sms.SmsOutbox
import com.example.andes_monitor_android.data.sms.SmsSync
import com.example.andes_monitor_android.data.sms.smsKey
import kotlinx.coroutines.launch
import java.time.Instant

@Composable
internal fun NotificationSettings() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val manager = remember(context) { SmsAlerts.configure(context) }
    var sound by remember { mutableStateOf<List<AlarmChannel>>(emptyList()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        sound = AlarmChannel.entries.filter { alarm -> SmsAlerts.audible(manager, alarm) }
        SmsSync.alerts(context)
        SmsSync.enqueue(context)
    }
    DisposableEffect(lifecycle, manager) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val updated = AlarmChannel.entries.filter { SmsAlerts.audible(manager, it) }
                if (sound != updated) SmsSync.enqueue(context)
                sound = updated
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    MonitorCard {
        Text("Alertas sin conexión", style = MaterialTheme.typography.titleLarge)
        for (alarm in AlarmChannel.entries) {
            Text("${alarm.label} · ${if (alarm in sound) "Con sonido" else "Sin sonido"}")
        }
        if (!SmsAlerts.permission(context) && Build.VERSION.SDK_INT >= 33) {
            Button(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                Text("Permitir notificaciones")
            }
        }
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("Ajustes de notificaciones") }
    }
}

@Composable
internal fun ReceiverEvents(binding: GatewayBinding) {
    val context = LocalContext.current
    val dao = remember(context) { SmsDatabase.get(context).sms() }
    val rows by remember(dao, binding) { dao.watchEvents(binding.smsKey) }.collectAsState(emptyList())
    val coroutine = rememberCoroutineScope()
    var onlyAlerts by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val visible = if (onlyAlerts) rows.filter { AlarmChannel.from(it.eventTypeCode) != null } else rows
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onlyAlerts = false }, enabled = onlyAlerts) { Text("Eventos") }
        OutlinedButton(onClick = { onlyAlerts = true }, enabled = !onlyAlerts) { Text("Alertas") }
    }
    if (visible.isEmpty()) MonitorCard { Text("Aún no hay capturas para mostrar.") }
    visible.forEach { row ->
        MonitorCard {
            Text(eventLabel(row), style = MaterialTheme.typography.titleMedium)
            Text(localTime.format(Instant.ofEpochMilli(row.capturedAt)))
            Text(queueStatus(row))
            if (row.acknowledgedAt != null) Text("Aviso leído en este equipo")
            TextButton(onClick = { selectedId = row.clientEventId }) { Text("Ver detalle") }
        }
    }
    rows.find { it.clientEventId == selectedId }?.let { row ->
        AlertDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(eventLabel(row)) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(localTime.format(Instant.ofEpochMilli(row.capturedAt)))
                    Text(queueStatus(row))
                    if (row.rawBody.isNotEmpty()) Text(row.rawBody)
                    if (row.status == "SYNCED") Text("El SMS original está disponible en el historial web.")
                    if (row.acknowledgedAt != null) Text("Aviso leído en este equipo")
                }
            },
            confirmButton = {
                if (AlarmChannel.from(row.eventTypeCode) != null && row.acknowledgedAt == null) {
                    TextButton(onClick = {
                        coroutine.launch {
                            SmsAlerts.acknowledge(context, binding.smsKey, row.clientEventId)
                        }
                    }) { Text("Marcar aviso como leído") }
                }
            },
            dismissButton = { TextButton(onClick = { selectedId = null }) { Text("Cerrar") } },
        )
    }
}

private fun eventLabel(row: SmsOutbox): String = when (row.eventTypeCode) {
    "ROBBERY_ALARM" -> "Alarma de robo"
    "ROBBERY_VERIFIED" -> "Robo verificado"
    "PANIC_ALARM" -> "Alarma de pánico"
    "ROBBERY_RESTORED" -> "Robo restablecido"
    "PANIC_RESTORED" -> "Pánico restablecido"
    "ARMED" -> "Armado"
    "DISARMED" -> "Desarmado"
    "DISARMED_AFTER_ALARM" -> "Desarmado después de alarma"
    "COMMUNICATION_FAILURE" -> "Falla de comunicación"
    "COMMUNICATION_RESTORED" -> "Comunicador restablecido"
    "PERIODIC_TEST_FAILED" -> "Prueba periódica con problema"
    else -> "SMS por clasificar"
}

private fun queueStatus(row: SmsOutbox): String = when (row.status) {
    "SYNCED" -> "Confirmado por la API"
    "REJECTED" -> "Rechazado por la API"
    else -> "Pendiente de envío"
}
