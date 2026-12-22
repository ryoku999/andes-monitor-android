package com.example.andes_monitor_android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import com.example.andes_monitor_android.presentation.GatewayScreen
import com.example.andes_monitor_android.presentation.GatewayViewModel
import com.example.andes_monitor_android.ui.theme.AndesmonitorandroidTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gateway = ViewModelProvider(this)[GatewayViewModel::class.java]
        enableEdgeToEdge()
        setContent {
            AndesmonitorandroidTheme {
                val state by gateway.state.collectAsState()
                GatewayScreen(state, gateway::enroll, gateway::checkConnection, gateway::forget)
            }
        }
    }
}
