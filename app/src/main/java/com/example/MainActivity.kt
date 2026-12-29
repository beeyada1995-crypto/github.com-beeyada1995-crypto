package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.VpnServer
import com.example.ui.TvShieldApp
import com.example.ui.VpnViewModel
import com.example.ui.theme.TvShieldTheme
import com.example.vpn.VpnRuntimeState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VpnRuntimeState.initCrashPersistence(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            TvShieldTheme {
                val vpnViewModel: VpnViewModel = viewModel()
                val uiState by vpnViewModel.uiState.collectAsStateWithLifecycle()
                var pendingServer by remember { mutableStateOf<VpnServer?>(null) }

                val vpnPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        val target = pendingServer
                        if (target != null) {
                            vpnViewModel.connectToServer(target)
                        } else {
                            vpnViewModel.connectSelectedServer()
                        }
                    }
                    pendingServer = null
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { /* Graceful regardless of TV notification denial */ }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                val requestVpnConnect: (VpnServer?) -> Unit = { target ->
                    if (target != null) vpnViewModel.selectServer(target)
                    val prepareIntent = VpnService.prepare(this@MainActivity)
                    if (prepareIntent != null) {
                        pendingServer = target
                        vpnPermissionLauncher.launch(prepareIntent)
                    } else {
                        if (target != null) {
                            vpnViewModel.connectToServer(target)
                        } else {
                            vpnViewModel.connectSelectedServer()
                        }
                    }
                }

                TvShieldApp(
                    uiState = uiState,
                    onRequestConnect = requestVpnConnect,
                    onDisconnect = vpnViewModel::disconnect,
                    onRefreshServers = vpnViewModel::refreshServers,
                    onPingAll = vpnViewModel::startLatencyMeasurement,
                    onCheckIp = vpnViewModel::refreshPublicIp,
                    onSelectCountry = vpnViewModel::selectCountry,
                    onSelectSortMode = vpnViewModel::selectSortMode,
                    onSelectServer = vpnViewModel::selectServer,
                    onToggleLogs = vpnViewModel::setLogsDialogVisible,
                )
            }
        }
    }
}
