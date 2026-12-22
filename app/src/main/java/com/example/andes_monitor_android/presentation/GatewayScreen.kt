package com.example.andes_monitor_android.presentation

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.booleanResource
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.andes_monitor_android.R
import com.example.andes_monitor_android.data.GatewayBinding
import com.example.andes_monitor_android.data.sms.SmsCounts
import com.example.andes_monitor_android.data.sms.SmsDatabase
import com.example.andes_monitor_android.data.sms.SmsSync
import com.example.andes_monitor_android.data.sms.smsKey
import java.time.ZoneId
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val localTime = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-PE"))
    .withZone(ZoneId.of("America/Lima"))

@Composable
fun GatewayScreen(
    state: GatewayUiState,
    onEnroll: (String, String) -> Unit,
    onCheck: () -> Unit,
    onForget: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf("inicio") }
    var confirmForget by rememberSaveable { mutableStateOf(false) }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 540.dp).fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                BrandHeader()
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PageButton("Inicio", page == "inicio", Modifier.weight(1f)) { page = "inicio" }
                    PageButton("Configuración", page == "ajustes", Modifier.weight(1f)) { page = "ajustes" }
                }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let { StatusMessage(it) }

                when (page) {
                    "ajustes" -> {
                        SettingsCard(state, onEnroll, onCheck) { confirmForget = true }
                        if (state.binding != null) NotificationSettings()
                    }
                    "eventos" -> {
                        OutlinedButton(onClick = { page = "inicio" }) { Text("Volver al inicio") }
                        state.binding?.let { ReceiverEvents(it) }
                    }
                    else -> {
                        HomeCard(state, onCheck) { page = "ajustes" }
                        state.binding?.let {
                            SmsCard(it)
                            NotificationSettings()
                            Button(onClick = { page = "eventos" }) { Text("Eventos y alertas") }
                        }
                    }
                }
            }
        }
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Retirar vinculación local") },
            text = { Text("Se eliminará la clave de este equipo. Revoca también el dispositivo desde la plataforma web.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmForget = false
                    onForget()
                }) { Text("Retirar vinculación") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun SmsCard(binding: GatewayBinding) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dao = remember(context) { SmsDatabase.get(context).sms() }
    val catalog by remember(dao, binding) { dao.watchCatalog(binding.smsKey) }.collectAsState(null)
    val captured by remember(dao, binding) { dao.watchCapture(binding.smsKey) }.collectAsState(null)
    val confirmed by remember(dao, binding) { dao.watchConfirmation(binding.smsKey) }.collectAsState(null)
    val counts by remember(dao, binding) { dao.watchCounts(binding.smsKey) }.collectAsState(SmsCounts(0, 0, 0))
    val rejection by remember(dao, binding) { dao.watchRejection(binding.smsKey) }.collectAsState(null)
    val permission = Manifest.permission.RECEIVE_SMS
    var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
        if (allowed) SmsSync.enqueue(context)
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    MonitorCard {
        Text("Recepción de SMS", style = MaterialTheme.typography.titleLarge)
        Text(if (granted) "Permiso SMS activo" else "Concede el permiso para recibir SMS de los remitentes publicados.")
        Text(catalog?.let { "Configuración publicada v${it.version}" } ?: "Configuración pendiente. Publícala en la web y sincroniza.")
        catalog?.publishedAt?.let { Text("Publicada el ${localTime.format(Instant.ofEpochMilli(it))}") }
        captured?.let { Text("Última captura ${localTime.format(Instant.ofEpochMilli(it))}") }
        confirmed?.let { Text("Último envío confirmado ${localTime.format(Instant.ofEpochMilli(it))}") }
        Text("Pendientes: ${counts.pending} · Enviados: ${counts.synced} · Rechazados: ${counts.rejected}")
        rejection?.let { code ->
            val reason = when (code) {
                "UNKNOWN_CONFIG" -> "La API no reconoció la versión del catálogo."
                "SENDER_NOT_ALLOWED" -> "El remitente no estaba autorizado para la fecha de captura."
                "UNSUPPORTED_SMS" -> "El SMS no tenía un prefijo de alarma admitido."
                "EVENT_ID_CONFLICT", "CAPTURE_SEQUENCE_CONFLICT" -> "La captura tenía un identificador en conflicto."
                else -> "La API rechazó los datos de la última captura."
            }
            Text(reason, color = MaterialTheme.colorScheme.error)
        }
        if (!granted) Button(onClick = { request.launch(permission) }) { Text("Conceder permiso SMS") }
        OutlinedButton(onClick = { SmsSync.enqueue(context) }) { Text("Sincronizar SMS") }
    }
}

@Composable
private fun BrandHeader() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(
            Modifier.size(56.dp).background(colorResource(R.color.monitor_splash_background), RoundedCornerShape(17.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.monitor_shield), contentDescription = null, modifier = Modifier.size(52.dp))
        }
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun PageButton(label: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val stateModifier = modifier.semantics { selected = active }
    if (active) Button(onClick = onClick, modifier = stateModifier) { Text(label) }
    else OutlinedButton(onClick = onClick, modifier = stateModifier) { Text(label) }
}

@Composable
private fun HomeCard(state: GatewayUiState, onCheck: () -> Unit, openSettings: () -> Unit) {
    MonitorCard {
        Text("Estado del receptor", style = MaterialTheme.typography.titleLarge)
        val binding = state.binding
        val verification = state.verification
        when {
            binding == null -> {
                Text(if (state.busy) "Consultando la vinculación…" else "Este equipo todavía no está vinculado.")
                if (!state.busy) Button(onClick = openSettings) { Text("Vincular dispositivo") }
            }
            else -> {
                Text(verification?.name ?: "Dispositivo vinculado", style = MaterialTheme.typography.titleMedium)
                if (verification == null) Text("Conexión pendiente de verificar.")
                else Text("Última verificación ${localTime.format(verification.verifiedAt)}")
                Button(onClick = onCheck, enabled = !state.busy) { Text("Verificar conexión") }
            }
        }
    }
}

@Composable
private fun SettingsCard(state: GatewayUiState, onEnroll: (String, String) -> Unit, onCheck: () -> Unit, onForget: () -> Unit) {
    val binding = state.binding
    MonitorCard {
        Text("Vinculación del receptor", style = MaterialTheme.typography.titleLarge)
        if (binding == null) {
            val allowLocalHttp = booleanResource(R.bool.gateway_allow_local_http)
            var server by rememberSaveable { mutableStateOf(if (allowLocalHttp) "http://127.0.0.1:4500/api" else "") }
            var code by remember { mutableStateOf("") }
            val fieldColors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            )
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("URL de la API") },
                singleLine = true,
                enabled = !state.busy,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filterNot(Char::isWhitespace).take(32) },
                label = { Text("Código de enrolamiento") },
                singleLine = true,
                enabled = !state.busy,
                colors = fieldColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Genera el código desde Dispositivos Android en la web.", style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    onEnroll(server, code)
                    code = ""
                },
                enabled = !state.busy && server.isNotBlank() && code.length == 32,
            ) { Text("Enrolar receptor") }
        } else {
            Text(state.verification?.name ?: "Dispositivo vinculado", style = MaterialTheme.typography.titleMedium)
            Text(binding.baseUrl, style = MaterialTheme.typography.bodyMedium)
            Text("Enrolado el ${localTime.format(binding.enrolledAt)}", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onCheck, enabled = !state.busy) { Text("Verificar conexión") }
            TextButton(onClick = onForget, enabled = !state.busy) { Text("Retirar vinculación local") }
        }
    }
}

@Composable
internal fun MonitorCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@Composable
private fun StatusMessage(message: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
    ) {
        Text(message, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}
