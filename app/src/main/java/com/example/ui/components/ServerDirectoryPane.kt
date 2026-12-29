package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ServerSortMode
import com.example.data.VpnServer
import com.example.ui.CountryFilterOption
import com.example.ui.MainUiState
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralError
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSignal
import com.example.ui.theme.SurfaceBase
import com.example.ui.theme.SurfaceBorder
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.vpn.VpnConnectionStatus
import java.util.Locale

@Composable
fun ServerDirectoryPane(
    uiState: MainUiState,
    onSelectCountry: (String) -> Unit,
    onSelectSortMode: (ServerSortMode) -> Unit,
    onServerClick: (VpnServer) -> Unit,
    onServerFocus: (VpnServer) -> Unit,
    onRetryLoad: () -> Unit,
    onPingAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .background(SurfaceBase)
            .border(1.dp, SurfaceBorder, RoundedCornerShape(22.dp))
            .padding(18.dp),
    ) {
        // Header + Sort controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.label_servers_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = if (uiState.isMeasuringLatency) {
                        "Measuring live RTT to relays…"
                    } else {
                        "${uiState.filteredServers.size} of ${uiState.servers.size} VPNGate relays"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (uiState.isMeasuringLatency) CyanPrimary else TextSecondary,
                )
            }

            TvFocusableSurface(
                onClick = onPingAll,
                enabled = uiState.servers.isNotEmpty() && !uiState.isMeasuringLatency,
                shape = RoundedCornerShape(12.dp),
                containerColor = SurfaceElevated,
                focusedContainerColor = CyanContainer,
                testTag = "ping_all_button",
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (uiState.isMeasuringLatency) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = CyanPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.NetworkCheck,
                            contentDescription = stringResource(R.string.cd_ping_servers),
                            tint = CyanPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_ping_all),
                        style = MaterialTheme.typography.labelLarge,
                        color = TextPrimary,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Sort mode chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SortChip(
                label = stringResource(R.string.label_sort_ping),
                icon = Icons.Rounded.Bolt,
                selected = uiState.sortMode == ServerSortMode.LATENCY,
                onClick = { onSelectSortMode(ServerSortMode.LATENCY) },
                testTag = "sort_latency_chip",
            )
            SortChip(
                label = stringResource(R.string.label_sort_speed),
                icon = Icons.Rounded.Speed,
                selected = uiState.sortMode == ServerSortMode.SPEED,
                onClick = { onSelectSortMode(ServerSortMode.SPEED) },
                testTag = "sort_speed_chip",
            )
            SortChip(
                label = stringResource(R.string.label_sort_score),
                icon = Icons.Rounded.Star,
                selected = uiState.sortMode == ServerSortMode.SCORE,
                onClick = { onSelectSortMode(ServerSortMode.SCORE) },
                testTag = "sort_score_chip",
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Country Filter Row
        if (uiState.countries.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(
                    items = uiState.countries,
                    key = { it.code },
                ) { option ->
                    CountryChip(
                        option = option,
                        selected = uiState.selectedCountryCode == option.code,
                        onClick = { onSelectCountry(option.code) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // Server List / States
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                uiState.isLoadingServers && uiState.servers.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = CyanPrimary)
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = stringResource(R.string.label_loading_servers),
                            style = MaterialTheme.typography.bodyLarge,
                            color = TextSecondary,
                        )
                    }
                }

                uiState.serverLoadError != null && uiState.servers.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudOff,
                            contentDescription = null,
                            tint = CoralError,
                            modifier = Modifier.size(44.dp),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = uiState.serverLoadError,
                            style = MaterialTheme.typography.bodyLarge,
                            color = TextPrimary,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        TvFocusableSurface(
                            onClick = onRetryLoad,
                            containerColor = CyanPrimary,
                            focusedContainerColor = EmeraldSignal,
                            testTag = "retry_servers_button",
                        ) {
                            Text(
                                text = stringResource(R.string.action_retry),
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFF090D16),
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                            )
                        }
                    }
                }

                uiState.filteredServers.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = stringResource(R.string.label_empty_servers),
                            style = MaterialTheme.typography.bodyLarge,
                            color = TextSecondary,
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(
                            items = uiState.filteredServers,
                            key = { it.id },
                        ) { server ->
                            val isSelected = server.id == uiState.selectedServer?.id
                            val isActive = uiState.vpnSnapshot.activeServerId == server.id &&
                                uiState.vpnSnapshot.status == VpnConnectionStatus.CONNECTED

                            ServerRowCard(
                                server = server,
                                isSelected = isSelected,
                                isActive = isActive,
                                onClick = { onServerClick(server) },
                                onFocus = { onServerFocus(server) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SortChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    TvFocusableSurface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        containerColor = if (selected) CyanContainer else SurfaceElevated.copy(alpha = 0.7f),
        focusedContainerColor = CyanContainer,
        borderColor = if (selected) CyanPrimary else SurfaceBorder,
        scaleOnFocus = 1.04f,
        testTag = testTag,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) CyanPrimary else TextSecondary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) TextPrimary else TextSecondary,
            )
        }
    }
}

@Composable
private fun CountryChip(
    option: CountryFilterOption,
    selected: Boolean,
    onClick: () -> Unit,
) {
    TvFocusableSurface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        containerColor = if (selected) EmeraldContainer else SurfaceElevated.copy(alpha = 0.65f),
        focusedContainerColor = CyanContainer,
        borderColor = if (selected) EmeraldSignal else SurfaceBorder,
        scaleOnFocus = 1.05f,
        testTag = "country_chip_${option.code.lowercase(Locale.US)}",
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (option.code != MainUiState.ALL_COUNTRIES_CODE) {
                Text(
                    text = countryCodeToFlag(option.code),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = "${option.label} (${option.count})",
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) TextPrimary else TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ServerRowCard(
    server: VpnServer,
    isSelected: Boolean,
    isActive: Boolean,
    onClick: () -> Unit,
    onFocus: () -> Unit,
) {
    val pingColor: Color
    val pingBg: Color
    when {
        server.isMeasuredUnreachable -> {
            pingColor = CoralError
            pingBg = CoralContainer
        }
        server.effectivePingMs in 1..85 -> {
            pingColor = EmeraldSignal
            pingBg = EmeraldContainer
        }
        server.effectivePingMs in 86..180 -> {
            pingColor = AmberPulse
            pingBg = AmberContainer
        }
        else -> {
            pingColor = TextSecondary
            pingBg = SurfaceElevated
        }
    }

    TvFocusableSurface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        containerColor = when {
            isActive -> EmeraldContainer.copy(alpha = 0.65f)
            isSelected -> CyanContainer.copy(alpha = 0.5f)
            else -> SurfaceElevated.copy(alpha = 0.6f)
        },
        focusedContainerColor = SurfaceElevated,
        borderColor = when {
            isActive -> EmeraldSignal
            isSelected -> CyanPrimary.copy(alpha = 0.7f)
            else -> SurfaceBorder
        },
        scaleOnFocus = 1.015f,
        testTag = "server_card_${server.countryShort.lowercase(Locale.US)}",
        onFocusChange = { focused -> if (focused) onFocus() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Country Flag Badge
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceBase)
                    .border(1.dp, SurfaceBorder, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = countryCodeToFlag(server.countryShort),
                    style = MaterialTheme.typography.titleLarge,
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Host & protocol metadata
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = server.countryLong,
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isActive) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "Active VPN relay",
                            tint = EmeraldSignal,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${server.hostName} · ${server.ip}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(5.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    InfoPill("${server.protocolLabel} ${server.port}")
                    InfoPill(server.cipher)
                    InfoPill(String.format(Locale.US, "%.1f Mbps", server.speedMbps))
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            // Latency Badge
            Column(horizontalAlignment = Alignment.End) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(pingBg)
                        .border(1.dp, pingColor.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = if (server.isMeasuredUnreachable) "TIMEOUT" else server.displayPing,
                        style = MaterialTheme.typography.labelMedium,
                        color = pingColor,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${server.numSessions} peers",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                )
            }
        }
    }
}

@Composable
private fun InfoPill(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = TextSecondary,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(SurfaceBase.copy(alpha = 0.85f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
