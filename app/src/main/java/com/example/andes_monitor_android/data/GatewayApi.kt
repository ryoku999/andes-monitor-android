package com.example.andes_monitor_android.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.util.UUID

data class GatewayChallenge(val id: String, val nonce: String)
data class GatewayAccessToken(val value: String, val expiresIn: Long)

class GatewayHttpException(val status: Int, val code: String?, val retryAfterMillis: Long? = null) : Exception("HTTP $status")

class GatewayApi(private val baseUrl: String) {
    fun enroll(code: String, publicKeySpki: String): GatewayBinding {
        val data = request(
            "POST", "enroll",
            JSONObject().put("code", code).put("publicKeySpki", publicKeySpki),
        )
        return GatewayBinding(
            baseUrl = baseUrl,
            gatewayId = data.readId("gatewayId"),
            credentialId = data.readId("credentialId"),
            enrolledAt = Instant.parse(data.getString("enrolledAt")),
        )
    }

    fun challenge(binding: GatewayBinding): GatewayChallenge {
        val data = request("POST", "challenge", binding.ids())
        val nonce = data.getString("nonce")
        if (!NONCE.matches(nonce)) throw GatewayLocalException("La API devolvió un reto inválido.")
        return GatewayChallenge(data.readId("challengeId"), nonce)
    }

    fun token(binding: GatewayBinding, challenge: GatewayChallenge, signature: String): GatewayAccessToken {
        val body = binding.ids()
            .put("challengeId", challenge.id)
            .put("nonce", challenge.nonce)
            .put("signature", signature)
        val data = request("POST", "token", body)
        val expiresIn = data.getLong("expiresIn")
        val token = data.getString("accessToken")
        if (data.getString("tokenType") != "Bearer" || expiresIn !in 1L..3_600L || !TOKEN.matches(token)) {
            throw GatewayLocalException("La API devolvió un token inválido.")
        }
        return GatewayAccessToken(token, expiresIn)
    }

    fun verifyIdentity(binding: GatewayBinding, token: String): String {
        val data = request("GET", "me", bearer = token)
        if (data.readId("gatewayId") != binding.gatewayId || data.readId("credentialId") != binding.credentialId) {
            throw GatewayLocalException("La identidad devuelta por la API no coincide con este equipo.")
        }
        return data.getString("name")
    }

    fun smsConfig(token: String): JSONObject = request("GET", "config/current", bearer = token)

    fun uploadSms(token: String, body: JSONObject): JSONObject = request("POST", "events/batch", body, token)

    fun reportHealth(token: String, body: JSONObject): JSONObject = request("POST", "health", body, token)

    private fun request(method: String, action: String, body: JSONObject? = null, bearer: String? = null): JSONObject {
        val connection = URI("$baseUrl/gateways/$action").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                val payload = body.toString().toByteArray(Charsets.UTF_8)
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(payload.size)
                connection.doOutput = true
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    val limit = if (action == "config/current" && status in 200..299) 1_048_576 else 65_536
                    if (output.size() + count > limit) {
                        throw GatewayLocalException("La respuesta de la API supera el tamaño permitido.")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray().toString(Charsets.UTF_8)
            }.orEmpty()
            if (status !in 200..299) {
                val code = runCatching { JSONObject(text).optString("code") }.getOrNull()
                val retry = connection.getHeaderField("Retry-After")?.let { value ->
                    value.toLongOrNull()?.coerceIn(0, 86_400)?.times(1_000)
                        ?: runCatching { java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant().toEpochMilli() - System.currentTimeMillis() }.getOrNull()?.coerceIn(0, 86_400_000)
                }
                throw GatewayHttpException(status, code, retry)
            }
            val envelope = JSONObject(text)
            if (!envelope.optBoolean("success")) throw GatewayLocalException("Respuesta inesperada de la API.")
            return envelope.getJSONObject("data")
        } finally {
            connection.disconnect()
        }
    }

    private fun GatewayBinding.ids() = JSONObject()
        .put("gatewayId", gatewayId)
        .put("credentialId", credentialId)

    private fun JSONObject.readId(key: String): String {
        val value = getString(key)
        val canonical = UUID.fromString(value).toString()
        if (canonical != value) throw GatewayLocalException("La API devolvió un identificador inválido.")
        return canonical
    }

    companion object {
        private val NONCE = Regex("[A-Za-z0-9_-]{43}")
        private val TOKEN = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
        private val PREFIX = Regex("(?:/[A-Za-z0-9_-]+)+")
        private val localHosts = setOf("10.0.2.2", "127.0.0.1", "localhost")

        fun normalizeBase(value: String, allowLocalHttp: Boolean): String {
            val uri = runCatching { URI(value.trim()) }.getOrNull() ?: throw invalidAddress()
            val host = uri.host ?: throw invalidAddress()
            val path = uri.rawPath.orEmpty().trimEnd('/').ifEmpty { "/api" }
            val allowed = uri.scheme == "https" || (allowLocalHttp && uri.scheme == "http" && host in localHosts)
            if (!allowed || uri.rawUserInfo != null || uri.rawQuery != null ||
                uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535) || !PREFIX.matches(path)
            ) {
                throw invalidAddress()
            }
            return "${uri.scheme}://${uri.rawAuthority}$path"
        }

        private fun invalidAddress() =
            GatewayLocalException("Ingresa la URL HTTPS de la API, incluido su prefijo si es distinto de /api.")
    }
}
