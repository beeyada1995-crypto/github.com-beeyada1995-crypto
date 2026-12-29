package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.PublicIpInfo
import com.example.data.VpnServer
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralError
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSignal
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SurfaceBase
import com.example.ui.theme.SurfaceBorder
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.vpn.VpnConnectionStatus
import com.example.vpn.VpnRuntimeSnapshot

@Composable
fun HeroStatusPane(
    snapshot: VpnRuntimeSnapshot,
    selectedServer: VpnServer?,
    publicIpInfo: PublicIpInfo,
    connectFocusRequester: FocusRequester,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isConnected = snapshot.status == VpnConnectionStatus.CONNECTED
    val isBusy = snapshot.status == VpnConnectionStatus.PREPARING ||
        snapshot.status == VpnConnectionStatus.CONNECTING ||
        snapshot.status == VpnConnectionStatus.HANDSHAKING ||
        snapshot.status == VpnConnectionStatus.DISCONNECTING
    val isError = snapshot.status == VpnConnectionStatus.ERROR

    val accentColor by animateColorAsState(
        targetValue = when {
            isConnected -> EmeraldSignal
            isBusy -> AmberPulse
            isError -> CoralError
            else -> CyanPrimary
        },
        label = "status_accent",
    )

    val statusBadgeBg = when {
        isConnected -> EmeraldContainer
        isBusy -> AmberContainer
        isError -> CoralContainer
        else -> CyanContainer
    }

    val statusLabel = when (snapshot.status) {
        VpnConnectionStatus.DISCONNECTED -> stringResource(R.string.status_disconnected)
        VpnConnectionStatus.PREPARING -> stringResource(R.string.status_preparing)
        VpnConnectionStatus.CONNECTING -> stringResource(R.string.status_connecting)
        VpnConnectionStatus.HANDSHAKING -> stringResource(R.string.status_handshaking)
        VpnConnectionStatus.CONNECTED -> stringResource(R.string.status_connected)
        VpnConnectionStatus.DISCONNECTING -> stringResource(R.string.status_disconnecting)
        VpnConnectionStatus.ERROR -> stringResource(R.string.status_error)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .background(SurfaceBase)
            .border(1.dp, if (isConnected) accentColor.copy(alpha = 0.5f) else SurfaceBorder, RoundedCornerShape(22.dp)),
    ) {
        val previewPainter = if (LocalInspectionMode.current) {
            painterResource(R.drawable.img_vpn_hero_bg)
        } else {
            null
        }
        AsyncImage(
            model = R.drawable.img_vpn_hero_bg,
            contentDescription = stringResource(R.string.cd_hero_background),
            placeholder = previewPainter,
            error = previewPainter,
            contentScale = ContentScale.Crop,
            alpha = 0.42f,
            modifier = Modifier.matchParentSize(),
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            accentColor.copy(alpha = if (isConnected) 0.16f else 0.08f),
                            ObsidianBg.copy(alpha = 0.72f),
                            SurfaceBase.copy(alpha = 0.92f),
                        )
                    )
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Status Pill
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(statusBadgeBg)
                    .border(1.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = statusLabel.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = accentColor,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Animated Shield Orb
            StatusShieldOrb(
                accentColor = accentColor,
                isConnected = isConnected,
                isBusy = isBusy,
                isError = isError,
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Selected / Active Relay Name
            Text(
                text = stringResource(R.string.label_selected_server),
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (selectedServer != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = countryCodeToFlag(selectedServer.countryShort),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = selectedServer.countryLong,
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${selectedServer.hostName} · ${selectedServer.protocolLabel} ${selectedServer.port}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = "No relay selected",
                    style = MaterialTheme.typography.titleLarge,
                    color = TextSecondary,
                )
            }

            if (isError && !snapshot.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = snapshot.errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = CoralError,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Primary D-pad Connect / Disconnect Button
            val buttonLabel = when {
                isConnected -> stringResource(R.string.action_disconnect)
                isBusy -> stringResource(R.string.action_cancel)
                else -> stringResource(R.string.action_connect)
            }
            val buttonColor = when {
                isConnected -> CoralContainer
                isBusy -> AmberContainer
                else -> CyanPrimary
            }
            val buttonFocusedColor = when {
                isConnected -> CoralError.copy(alpha = 0.28f)
                isBusy -> AmberPulse.copy(alpha = 0.28f)
                else -> EmeraldSignal
            }
            val buttonContentColor = when {
                isConnected -> CoralError
                isBusy -> AmberPulse
                else -> ObsidianBg
            }

            TvFocusableSurface(
                onClick = {
                    if (isConnected || isBusy) onDisconnectClick() else onConnectClick()
                },
                enabled = isConnected || isBusy || selectedServer != null,
                focusRequester = connectFocusRequester,
                shape = RoundedCornerShape(16.dp),
                containerColor = buttonColor,
                focusedContainerColor = buttonFocusedColor,
                borderColor = if (isConnected || isBusy) buttonContentColor.copy(alpha = 0.5f) else CyanPrimary,
                focusedBorderColor = TextPrimary,
                testTag = "primary_connect_button",
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = buttonContentColor,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = buttonLabel,
                            tint = buttonContentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = buttonLabel.uppercase(),
                        style = MaterialTheme.typography.titleMedium,
                        color = buttonContentColor,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Public IP & Tunnel Telemetry Grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricTile(
                    icon = Icons.Rounded.Public,
                    label = stringResource(R.string.label_public_ip),
                    value = if (publicIpInfo.isLoading) "Checking…" else publicIpInfo.ip,
                    subValue = listOfNotNull(
                        publicIpInfo.city.takeIf { it.isNotBlank() },
                        publicIpInfo.country.takeIf { it.isNotBlank() },
                    ).joinToString(", ").ifEmpty { null },
                    accent = if (isConnected) EmeraldSignal else CyanPrimary,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    icon = Icons.Rounded.Lan,
                    label = stringResource(R.string.label_vpn_ip),
                    value = snapshot.tunnelIp ?: "—",
                    subValue = snapshot.activeProtocol,
                    accent = if (isConnected) EmeraldSignal else TextMuted,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricTile(
                    icon = Icons.Rounded.Schedule,
                    label = stringResource(R.string.label_uptime),
                    value = if (isConnected) formatDuration(snapshot.connectedSeconds) else "00:00",
                    subValue = selectedServer?.cipher,
                    accent = TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                TrafficTile(
                    txBytes = snapshot.txBytes,
                    rxBytes = snapshot.rxBytes,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun StatusShieldOrb(
    accentColor: Color,
    isConnected: Boolean,
    isBusy: Boolean,
    isError: Boolean,
) {
    val transition = rememberInfiniteTransition(label = "orb_pulse")
    val pulse by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isBusy) 900 else 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_radius",
    )

    Box(
        modifier = Modifier.size(112.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val baseRadius = size.minDimension / 2f
            drawCircle(
                color = accentColor.copy(alpha = if (isConnected || isBusy) 0.14f else 0.08f),
                radius = baseRadius * (if (isConnected || isBusy) pulse * 0.9f else 0.86f),
            )
            drawCircle(
                color = accentColor.copy(alpha = 0.35f),
                radius = baseRadius * 0.78f,
                style = Stroke(width = 2.5f),
            )
            drawCircle(
                color = accentColor.copy(alpha = 0.18f),
                radius = baseRadius * 0.66f,
            )
        }
        Icon(
            imageVector = when {
                isConnected -> Icons.Rounded.VerifiedUser
                isError -> Icons.Rounded.ErrorOutline
                else -> Icons.Rounded.Shield
            },
            contentDescription = stringResource(R.string.cd_shield_status),
            tint = accentColor,
            modifier = Modifier.size(46.dp),
        )
    }
}

@Composable
private fun MetricTile(
    icon: ImageVector,
    label: String,
    value: String,
    subValue: String?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceElevated.copy(alpha = 0.72f))
            .border(1.dp, SurfaceBorder, RoundedCornerShape(14.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(14.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = value,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodyMedium,
            color = TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subValue.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subValue,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TrafficTile(
    txBytes: Long,
    rxBytes: Long,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceElevated.copy(alpha = 0.72f))
            .border(1.dp, SurfaceBorder, RoundedCornerShape(14.dp))
            .padding(12.dp),
    ) {
        Text(
            text = stringResource(R.string.label_traffic).uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.ArrowDownward,
                contentDescription = null,
                tint = EmeraldSignal,
                modifier = Modifier.size(13.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = formatBytes(rxBytes),
                style = MaterialTheme.typography.labelMedium,
                color = TextPrimary,
                maxLines = 1,
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.ArrowUpward,
                contentDescription = null,
                tint = CyanPrimary,
                modifier = Modifier.size(13.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = formatBytes(txBytes),
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary,
                maxLines = 1,
            )
        }
    }
}
