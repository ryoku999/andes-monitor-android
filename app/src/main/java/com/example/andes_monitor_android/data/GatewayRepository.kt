package com.example.andes_monitor_android.data

import android.content.Context
import android.os.SystemClock
import com.example.andes_monitor_android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

data class GatewayVerification(val name: String, val verifiedAt: Instant)

class GatewayRepository private constructor(context: Context) {
    private val identity = GatewayIdentity(context)
    private val allowLocalHttp = context.resources.getBoolean(R.bool.gateway_allow_local_http)
    private var session: Session? = null
    private val requests = Mutex()

    suspend fun binding(): GatewayBinding? = withContext(Dispatchers.IO) { identity.load() }

    suspend fun enroll(server: String, code: String): GatewayBinding = withContext(Dispatchers.IO) {
        val normalizedCode = code.trim()
        if (!CODE.matches(normalizedCode)) throw GatewayLocalException("Ingresa el código completo de 32 caracteres.")
        if (identity.load() != null) throw GatewayLocalException("Este equipo ya tiene una vinculación.")
        val baseUrl = GatewayApi.normalizeBase(server, allowLocalHttp)
        val binding = GatewayApi(baseUrl).enroll(normalizedCode, identity.publicKeyForEnrollment())
        identity.save(binding)
        binding
    }

    suspend fun verify(binding: GatewayBinding): GatewayVerification = authorized(binding) { api, token ->
        GatewayVerification(api.verifyIdentity(binding, token), Instant.now())
    }

    suspend fun <T> authorized(binding: GatewayBinding, call: (GatewayApi, String) -> T): T =
        withContext(Dispatchers.IO) {
            requests.withLock {
                if (identity.load() != binding) throw GatewayLocalException("La vinculación local cambió.")
                val api = GatewayApi(GatewayApi.normalizeBase(binding.baseUrl, allowLocalHttp))
                val cached = session?.takeIf {
                    it.binding == binding && it.expiresAtElapsed > SystemClock.elapsedRealtime() + 10_000
                }
                if (cached != null) {
                    try {
                        return@withLock call(api, cached.token)
                    } catch (error: GatewayHttpException) {
                        if (error.status != 401) throw error
                        session = null
                        if (error.code == "GATEWAY_CREDENTIAL_UNAVAILABLE") throw error
                    }
                }
                call(api, openSession(binding, api))
            }
        }

    private fun openSession(binding: GatewayBinding, api: GatewayApi): String {
        val challenge = api.challenge(binding)
        val message = listOf(
            "andes-monitor.gateway.token.v1",
            binding.gatewayId,
            binding.credentialId,
            challenge.id,
            challenge.nonce,
        ).joinToString("\n").toByteArray(Charsets.UTF_8)
        val startedAt = SystemClock.elapsedRealtime()
        val token = api.token(binding, challenge, identity.sign(message))
        session = Session(binding, token.value, startedAt + token.expiresIn * 1_000)
        return token.value
    }

    suspend fun forget() = withContext(Dispatchers.IO) {
        requests.withLock {
            session = null
            identity.forget()
        }
    }

    private data class Session(val binding: GatewayBinding, val token: String, val expiresAtElapsed: Long)

    companion object {
        private val CODE = Regex("[A-Za-z0-9_-]{32}")
        @Volatile private var instance: GatewayRepository? = null

        fun get(context: Context): GatewayRepository = instance ?: synchronized(this) {
            instance ?: GatewayRepository(context.applicationContext).also { instance = it }
        }
    }
}
