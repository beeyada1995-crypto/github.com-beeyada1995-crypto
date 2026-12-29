package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ServerSortMode
import com.example.data.VpnServer
import com.example.ui.components.HeroStatusPane
import com.example.ui.components.LogsOverlayDialog
import com.example.ui.components.ServerDirectoryPane
import com.example.ui.components.TvFocusableSurface
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SurfaceBase
import com.example.ui.theme.SurfaceBorder
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfaceLow
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun TvShieldApp(
    uiState: MainUiState,
    onRequestConnect: (VpnServer?) -> Unit,
    onDisconnect: () -> Unit,
    onRefreshServers: () -> Unit,
    onPingAll: () -> Unit,
    onCheckIp: () -> Unit,
    onSelectCountry: (String) -> Unit,
    onSelectSortMode: (ServerSortMode) -> Unit,
    onSelectServer: (VpnServer) -> Unit,
    onToggleLogs: (Boolean) -> Unit,
) {
    val connectFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { connectFocusRequester.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(ObsidianBg, SurfaceLow, ObsidianBg),
                )
            )
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            TopTvActionBar(
                isRefreshing = uiState.isLoadingServers,
                isCheckingIp = uiState.publicIpInfo.isLoading,
                logCount = uiState.vpnSnapshot.logs.size,
                onRefreshServers = onRefreshServers,
                onCheckIp = onCheckIp,
                onOpenLogs = { onToggleLogs(true) },
            )

            Spacer(modifier = Modifier.height(14.dp))

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val isWideTvLayout = maxWidth >= 700.dp

                if (isWideTvLayout) {
                    // Canonical 2-pane Android TV 10-foot layout
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        HeroStatusPane(
                            snapshot = uiState.vpnSnapshot,
                            selectedServer = uiState.selectedServer,
                            publicIpInfo = uiState.publicIpInfo,
                            connectFocusRequester = connectFocusRequester,
                            onConnectClick = { onRequestConnect(uiState.selectedServer) },
                            onDisconnectClick = onDisconnect,
                            modifier = Modifier
                                .weight(0.40f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                        )

                        ServerDirectoryPane(
                            uiState = uiState,
                            onSelectCountry = onSelectCountry,
                            onSelectSortMode = onSelectSortMode,
                            onServerClick = { server -> onRequestConnect(server) },
                            onServerFocus = onSelectServer,
                            onRetryLoad = onRefreshServers,
                            onPingAll = onPingAll,
                            modifier = Modifier
                                .weight(0.60f)
                                .fillMaxHeight(),
                        )
                    }
                } else {
                    // Stacked adaptive layout for narrow portrait preview / compact screens
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        HeroStatusPane(
                            snapshot = uiState.vpnSnapshot,
                            selectedServer = uiState.selectedServer,
                            publicIpInfo = uiState.publicIpInfo,
                            connectFocusRequester = connectFocusRequester,
                            onConnectClick = { onRequestConnect(uiState.selectedServer) },
                            onDisconnectClick = onDisconnect,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        ServerDirectoryPane(
                            uiState = uiState,
                            onSelectCountry = onSelectCountry,
                            onSelectSortMode = onSelectSortMode,
                            onServerClick = { server -> onRequestConnect(server) },
                            onServerFocus = onSelectServer,
                            onRetryLoad = onRefreshServers,
                            onPingAll = onPingAll,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(520.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Subtle TV Remote D-pad hint footer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_dpad_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                )
                Text(
                    text = "arm64-v8a · API 34",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                )
            }
        }
    }

    if (uiState.showLogsDialog) {
        LogsOverlayDialog(
            logs = uiState.vpnSnapshot.logs,
            onDismiss = { onToggleLogs(false) },
        )
    }
}

@Composable
private fun TopTvActionBar(
    isRefreshing: Boolean,
    isCheckingIp: Boolean,
    logCount: Int,
    onRefreshServers: () -> Unit,
    onCheckIp: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CyanContainer)
                    .border(1.dp, CyanPrimary.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = CyanPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.app_tagline),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TopBarActionButton(
                label = stringResource(R.string.action_check_ip),
                icon = Icons.Rounded.Public,
                isLoading = isCheckingIp,
                contentDesc = stringResource(R.string.cd_check_ip),
                testTag = "check_ip_button",
                onClick = onCheckIp,
            )
            TopBarActionButton(
                label = stringResource(R.string.action_refresh),
                icon = Icons.Rounded.Refresh,
                isLoading = isRefreshing,
                contentDesc = stringResource(R.string.cd_refresh_servers),
                testTag = "refresh_servers_button",
                onClick = onRefreshServers,
            )
            TopBarActionButton(
                label = if (logCount > 0) "${stringResource(R.string.action_logs)} ($logCount)" else stringResource(R.string.action_logs),
                icon = Icons.Rounded.Terminal,
                isLoading = false,
                contentDesc = stringResource(R.string.cd_open_logs),
                testTag = "open_logs_button",
                onClick = onOpenLogs,
            )
        }
    }
}

@Composable
private fun TopBarActionButton(
    label: String,
    icon: ImageVector,
    isLoading: Boolean,
    contentDesc: String,
    testTag: String,
    onClick: () -> Unit,
) {
    TvFocusableSurface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        containerColor = SurfaceBase,
        focusedContainerColor = SurfaceElevated,
        borderColor = SurfaceBorder,
        scaleOnFocus = 1.04f,
        testTag = testTag,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = CyanPrimary,
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDesc,
                    tint = CyanPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
