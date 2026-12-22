package com.example.andes_monitor_android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant

data class GatewayBinding(
    val baseUrl: String,
    val gatewayId: String,
    val credentialId: String,
    val enrolledAt: Instant,
)

class GatewayIdentity(context: Context) {
    private val preferences = context.getSharedPreferences("gateway_identity", Context.MODE_PRIVATE)

    fun load(): GatewayBinding? {
        val baseUrl = preferences.getString("base_url", null) ?: return null
        val gatewayId = preferences.getString("gateway_id", null) ?: return null
        val credentialId = preferences.getString("credential_id", null) ?: return null
        val enrolledAt = preferences.getString("enrolled_at", null) ?: return null
        return GatewayBinding(baseUrl, gatewayId, credentialId, Instant.parse(enrolledAt))
    }

    fun save(binding: GatewayBinding) {
        val saved = preferences.edit()
            .putString("base_url", binding.baseUrl)
            .putString("gateway_id", binding.gatewayId)
            .putString("credential_id", binding.credentialId)
            .putString("enrolled_at", binding.enrolledAt.toString())
            .commit()
        if (!saved) throw GatewayLocalException("No se pudo guardar la vinculación en este equipo.")
    }

    fun publicKeyForEnrollment(): String {
        val keyStore = keyStore()
        val publicKey = keyStore.getCertificate(KEY_ALIAS)?.publicKey
            ?: KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
                initialize(
                    KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
                generateKeyPair().public
            }
        return Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    fun sign(message: ByteArray): String {
        val entry = keyStore().getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
            ?: throw GatewayLocalException("La clave del receptor ya no está disponible en este equipo.")
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(entry.privateKey)
            update(message)
        }.sign()
        return Base64.encodeToString(signature, Base64.NO_WRAP)
    }

    fun forget() {
        keyStore().deleteEntry(KEY_ALIAS)
        if (!preferences.edit().clear().commit()) {
            throw GatewayLocalException("No se pudo retirar la vinculación local.")
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "andes_monitor.gateway.p256.v1"
    }
}

class GatewayLocalException(message: String) : Exception(message)
