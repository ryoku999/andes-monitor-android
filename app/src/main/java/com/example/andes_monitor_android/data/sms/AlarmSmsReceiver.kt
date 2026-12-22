package com.example.andes_monitor_android.data.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.room.withTransaction
import com.example.andes_monitor_android.data.GatewayBinding
import com.example.andes_monitor_android.data.GatewayRepository
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class AlarmSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val captured = Instant.now()
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (capture(context, intent, captured)) SmsSync.enqueue(context)
            } catch (_: Exception) {
                android.util.Log.w("AndesSms", "No se pudo guardar un SMS entrante.")
            } finally {
                result.finish()
            }
        }
    }

    private suspend fun capture(context: Context, intent: Intent, captured: Instant): Boolean {
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent).filterNotNull()
        val first = messages.firstOrNull() ?: return false
        val sender = normalizeSender(first.originatingAddress ?: return false) ?: return false
        if (messages.any { it.originatingAddress != first.originatingAddress }) return false
        val parts = messages.map { it.messageBody ?: return false }
        val raw = parts.joinToString("")
        if (raw.isEmpty() || raw.length > 1200 || '\u0000' in raw) return false
        val fingerprint = MessageDigest.getInstance("SHA-256").apply {
            for (message in messages) {
                val pdu = message.pdu
                update(ByteBuffer.allocate(4).putInt(pdu.size).array())
                update(pdu)
            }
        }.digest().joinToString("") { "%02x".format(it) }

        val binding = GatewayRepository.get(context).binding() ?: return false
        val key = binding.smsKey
        val db = SmsDatabase.get(context)
        return db.withTransaction {
            val dao = db.sms()
            val catalog = dao.catalog(key) ?: return@withTransaction false
            val payload = JSONObject(catalog.payload)
            val local = SmsClassifier.classify(raw, sender, captured, payload) ?: return@withTransaction false
            val millis = captured.toEpochMilli()
            if (dao.alreadyCaptured(key, fingerprint, millis - 5 * 60_000)) return@withTransaction false
            val counter = dao.counter(key)?.takeIf { it.lastSequence < Int.MAX_VALUE }
                ?: CaptureCounter(key, UUID.randomUUID().toString(), 0)
            val seq = counter.lastSequence + 1
            dao.add(SmsOutbox(UUID.randomUUID().toString(), key, fingerprint, counter.epoch, seq,
                sender, raw, millis, first.timestampMillis, catalog.version, payload.getInt("parserVersion"),
                local.eventType, local.areaKind, local.status))
            dao.saveCounter(counter.copy(lastSequence = seq))
            true
        }
    }

    private fun normalizeSender(value: String): String? {
        if (!Regex("[+0-9 ().-]{7,24}").matches(value)) return null
        val util = PhoneNumberUtil.getInstance()
        val number = runCatching { util.parse(value, "PE") }.getOrNull() ?: return null
        if (!util.isValidNumber(number)) return null
        return util.format(number, PhoneNumberUtil.PhoneNumberFormat.E164)
    }
}

internal val GatewayBinding.smsKey: String
    get() = "$baseUrl|$gatewayId"
