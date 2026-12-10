package com.monsoonmesh

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.monsoonmesh.service.MeshForegroundService
import com.monsoonmesh.ui.MeshViewModel
import com.monsoonmesh.ui.screens.FloodRadarScreen
import com.monsoonmesh.ui.screens.MeshConsoleScreen
import com.monsoonmesh.ui.screens.SosScreen
import com.monsoonmesh.ui.theme.MonsoonMeshTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MeshViewModel by viewModels()
    private var serviceBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? MeshForegroundService.LocalBinder ?: return
            viewModel.attachService(binder.getService())
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startAndBindMeshService()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestMeshPermissionsAndStart()

        setContent {
            MonsoonMeshTheme {
                val state by viewModel.uiState.collectAsState()
                var activeTab by rememberSaveable { mutableIntStateOf(0) }

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = activeTab == 0,
                                onClick = { activeTab = 0 },
                                icon = { Icon(Icons.Default.Warning, contentDescription = "SOS") },
                                label = { Text("SOS") }
                            )
                            NavigationBarItem(
                                selected = activeTab == 1,
                                onClick = { activeTab = 1 },
                                icon = { Icon(Icons.Default.Explore, contentDescription = "Radar") },
                                label = { Text("Radar") }
                            )
                            NavigationBarItem(
                                selected = activeTab == 2,
                                onClick = { activeTab = 2 },
                                icon = { Icon(Icons.Default.Terminal, contentDescription = "Console") },
                                label = { Text("Console") }
                            )
                        }
                    }
                ) { innerPadding ->
                    when (activeTab) {
                        0 -> SosScreen(
                            state = state,
                            onSendAlert = viewModel::sendEmergencyAlert,
                            onAttachPhoto = viewModel::attachCapturedPhoto,
                            onVoiceRecordState = viewModel::setVoiceRecordingState,
                            onClearAttachments = viewModel::clearAttachments,
                            onToggleStrobe = viewModel::toggleSosStrobe,
                            onToggleSiren = viewModel::toggleRescueSiren,
                            onSimulatePeerPin = viewModel::simulateIncomingFloodPin,
                            modifier = Modifier.padding(innerPadding)
                        )
                        1 -> FloodRadarScreen(
                            state = state,
                            modifier = Modifier.padding(innerPadding)
                        )
                        else -> MeshConsoleScreen(
                            state = state,
                            onToggleDemoMode = viewModel::toggleDemoMode,
                            onSetDemoBattery = viewModel::setDemoBatteryPct,
                            onGatewayUrlChange = viewModel::updateGatewayUrl,
                            onSyncGatewayNow = viewModel::syncToGatewayNow,
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }
            }
        }
    }

    private fun requestMeshPermissionsAndStart() {
        val perms = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startAndBindMeshService() {
        val intent = Intent(this, MeshForegroundService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        super.onDestroy()
    }
}
