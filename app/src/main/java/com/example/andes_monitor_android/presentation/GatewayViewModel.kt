package com.example.andes_monitor_android.presentation

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.andes_monitor_android.data.GatewayBinding
import com.example.andes_monitor_android.data.GatewayHttpException
import com.example.andes_monitor_android.data.GatewayLocalException
import com.example.andes_monitor_android.data.GatewayRepository
import com.example.andes_monitor_android.data.GatewayVerification
import com.example.andes_monitor_android.data.sms.SmsSync
import java.io.IOException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GatewayUiState(
    val binding: GatewayBinding? = null,
    val verification: GatewayVerification? = null,
    val busy: Boolean = true,
    val error: String? = null,
)

class GatewayViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = GatewayRepository.get(application)
    private val mutableState = MutableStateFlow(GatewayUiState())
    val state = mutableState.asStateFlow()

    init {
        runTask {
            val binding = repository.binding()
            mutableState.update { it.copy(binding = binding) }
            if (binding != null) {
                SmsSync.schedule(application)
                verify(binding)
            }
        }
    }

    fun enroll(server: String, code: String) {
        if (state.value.busy || state.value.binding != null) return
        runTask {
            val binding = repository.enroll(server, code)
            mutableState.update { it.copy(binding = binding) }
            SmsSync.schedule(getApplication<Application>())
            verify(binding)
        }
    }

    fun checkConnection() {
        val binding = state.value.binding ?: return
        if (!state.value.busy) runTask { verify(binding) }
    }

    fun forget() {
        if (state.value.busy) return
        runTask {
            repository.forget()
            mutableState.value = GatewayUiState(busy = true)
        }
    }

    private suspend fun verify(binding: GatewayBinding) {
        val verification = repository.verify(binding)
        mutableState.update { it.copy(verification = verification) }
    }

    private fun runTask(operation: suspend () -> Unit) {
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = friendlyError(error, mutableState.value.binding != null)
                mutableState.update { it.copy(error = message) }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private fun friendlyError(error: Exception, linked: Boolean): String = when (error) {
        is GatewayLocalException -> error.message ?: "No se pudo verificar el receptor."
        is GatewayHttpException -> when {
            error.status == 429 -> "Demasiados intentos. Espera un momento y vuelve a probar."
            error.code == "GATEWAY_CREDENTIAL_UNAVAILABLE" ->
                "La credencial del receptor venció o fue revocada. Contacta al administrador."
            error.status == 401 && !linked ->
                "El código no es válido, venció o ya se usó. Si se cortó la conexión durante el alta, consulta al administrador."
            error.status == 401 -> "No se pudo verificar el reto. Solicita un nuevo reto con Verificar conexión."
            error.status == 404 -> "Revisa la dirección y el prefijo de la API."
            else -> "La API no pudo completar la solicitud. Inténtalo de nuevo."
        }
        is SSLException -> "No se pudo verificar el certificado HTTPS de la API."
        is IOException -> "No se pudo conectar con la API. Revisa la red y la dirección del servidor."
        is GeneralSecurityException -> "No se pudo usar la clave de Android Keystore."
        else -> "No se pudo completar la operación del receptor."
    }
}
