package com.aritrashield.app.ui.loadbalancer

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Switch
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.aritrashield.app.network.BoostProfile
import com.aritrashield.app.network.CellularSleepWarning
import com.aritrashield.app.network.DualNetworkState
import com.aritrashield.app.network.LinkStatus
import com.aritrashield.app.network.LinkTelemetry
import com.aritrashield.app.network.LinkType
import com.aritrashield.app.network.PowerMode
import com.aritrashield.app.network.RoutingMode
import com.aritrashield.app.network.SpeedTestPhase
import com.aritrashield.app.network.SpeedTestResult
import com.aritrashield.app.network.TelemetryFormat
import kotlin.math.roundToInt

/**
 * Main Material 3 Dashboard for the Dual-Network Load Balancer.
 */
@Composable
fun LoadBalancerDashboardScreen(
    state: DualNetworkState,
    elapsedDurationMs: Long,
    speedTestResult: SpeedTestResult,
    onToggleConnection: () -> Unit,
    onSelectRoutingMode: (RoutingMode) -> Unit,
    onWifiWeightChanged: (Int) -> Unit,
    onRunSpeedTest: () -> Unit,
    onOpenAppRouting: () -> Unit,
    onDismissCellularWarning: () -> Unit,
    onToggleKeepCellularStandby: (Boolean) -> Unit = {},
    onSelectBoostProfile: (BoostProfile) -> Unit = {},
    onUiVisibilityChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Pause live telemetry polling automatically when the UI leaves STARTED state.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> onUiVisibilityChanged(true)
                Lifecycle.Event.ON_STOP -> onUiVisibilityChanged(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onUiVisibilityChanged(false)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Dual-Network Load Balancer",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold)
                )
                Text(
                    text = "Simultaneous Wi-Fi + Mobile Data • No Root Required",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // OEM Battery / Cellular Sleep Warning
        if (state.cellularSleepWarning.isVisible) {
            item {
                CellularSleepWarningBanner(
                    warning = state.cellularSleepWarning,
                    onOpenDeveloperOptions = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }
                    },
                    onDismiss = onDismissCellularWarning
                )
            }
        }

        // Error Banner (if any)
        state.lastError?.let { errorMsg ->
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        }

        // Central Connect / Disconnect Toggle + Timer + Active Mode & Power Badge
        item {
            ConnectHeroCard(
                isRunning = state.isRunning,
                isStarting = state.isStarting,
                elapsedDurationMs = elapsedDurationMs,
                routingMode = state.routingMode,
                powerMode = state.powerMode,
                combinedDownloadBps = state.combinedDownloadBps,
                combinedUploadBps = state.combinedUploadBps,
                onToggleConnection = onToggleConnection
            )
        }

        // Side-by-Side Dual Link Cards
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DualLinkTelemetryCard(
                    telemetry = state.wifi,
                    icon = Icons.Rounded.Wifi,
                    modifier = Modifier.weight(1f)
                )
                DualLinkTelemetryCard(
                    telemetry = state.cellular,
                    icon = Icons.Rounded.CellTower,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Eco Boost (Default) vs Max Speed Profile Selector
        item {
            Card(
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Radio Power Profile",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        if (state.boostProfile == BoostProfile.ECO_BOOST && state.isSpilloverActive) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Text(
                                    text = "Spillover Active",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        val profiles = BoostProfile.entries
                        profiles.forEachIndexed { index, profile ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = profiles.size),
                                onClick = { onSelectBoostProfile(profile) },
                                selected = state.boostProfile == profile,
                                label = {
                                    Text(
                                        text = profile.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1
                                    )
                                }
                            )
                        }
                    }
                    Text(
                        text = state.boostProfile.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Routing Modes + Interactive Traffic Ratio Slider
        item {
            TrafficRatioAndModeCard(
                routingMode = state.routingMode,
                manualWifiWeightPercent = state.manualWifiWeightPercent,
                effectiveWifiWeightPercent = state.effectiveWifiWeightPercent,
                onSelectRoutingMode = onSelectRoutingMode,
                onWifiWeightChanged = onWifiWeightChanged
            )
        }

        // Built-in Speed Test (Dual vs. Single)
        item {
            SpeedTestComparisonCard(
                result = speedTestResult,
                onRunSpeedTest = onRunSpeedTest
            )
        }

        // Battery-Saver Radio Control Card
        item {
            Card(
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Keep Cellular Standby While Screen Off",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = if (state.keepCellularStandbyScreenOff) {
                                "Cellular radio stays awake for instant background downloads (higher battery use)."
                            } else {
                                "Eco Idle releases Cellular 45 s after screen off when Wi-Fi is healthy."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.keepCellularStandbyScreenOff,
                        onCheckedChange = onToggleKeepCellularStandby
                    )
                }
            }
        }

        // App Routing Entry Card
        item {
            Card(
                onClick = onOpenAppRouting,
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Apps,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        Column {
                            Text(
                                text = "Per-App Routing & Bypass",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "Pin apps to Wi-Fi Only, Cellular Only, or Bypass VPN",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun CellularSleepWarningBanner(
    warning: CellularSleepWarning,
    onOpenDeveloperOptions: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = "Mobile Data Radio Sleeping",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
            Text(
                text = warning.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onOpenDeveloperOptions,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Developer Options")
                }
                TextButton(onClick = onDismiss) {
                    Text("Dismiss")
                }
            }
        }
    }
}

@Composable
private fun ConnectHeroCard(
    isRunning: Boolean,
    isStarting: Boolean,
    elapsedDurationMs: Long,
    routingMode: RoutingMode,
    powerMode: PowerMode,
    combinedDownloadBps: Long,
    combinedUploadBps: Long,
    onToggleConnection: () -> Unit
) {
    val containerColor by animateColorAsState(
        targetValue = if (isRunning) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "lb_hero_bg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isRunning) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        label = "lb_hero_fg"
    )

    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Active mode & power-mode badges
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = contentColor.copy(alpha = 0.12f)
                ) {
                    Text(
                        text = if (isRunning) "${routingMode.label} Active" else routingMode.label,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = contentColor,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
                val powerTint = if (powerMode == PowerMode.ECO_IDLE) {
                    Color(0xFF1B8A5A)
                } else {
                    contentColor
                }
                Surface(
                    shape = CircleShape,
                    color = powerTint.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = powerMode.label,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = powerTint,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // Large central Connect / Disconnect circular button
            Button(
                onClick = onToggleConnection,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (isRunning) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                ),
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(116.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = if (isRunning) "Disconnect" else "Connect",
                        modifier = Modifier.size(38.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when {
                            isStarting -> "Starting"
                            isRunning -> "Disconnect"
                            else -> "Connect"
                        },
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    )
                }
            }

            // Connection timer
            Text(
                text = if (isRunning) TelemetryFormat.formatDuration(elapsedDurationMs) else "00:00:00",
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = contentColor
            )

            // Combined throughput row
            Row(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowDownward,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = TelemetryFormat.formatSpeed(combinedDownloadBps),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = contentColor
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowUpward,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = TelemetryFormat.formatSpeed(combinedUploadBps),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = contentColor
                    )
                }
            }
        }
    }
}

@Composable
private fun DualLinkTelemetryCard(
    telemetry: LinkTelemetry,
    icon: ImageVector,
    modifier: Modifier = Modifier
) {
    val badgeColor = when (telemetry.status) {
        LinkStatus.ACTIVE -> Color(0xFF1B8A5A)
        LinkStatus.STANDBY -> Color(0xFFB7791F)
        LinkStatus.UNAVAILABLE -> MaterialTheme.colorScheme.error
    }

    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (telemetry.type == LinkType.WIFI) "Wi-Fi" else "Mobile",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "${telemetry.assignedWeightPercent}%",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Surface(
                shape = CircleShape,
                color = badgeColor.copy(alpha = 0.14f)
            ) {
                Text(
                    text = telemetry.status.label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = badgeColor,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }

            TelemetryRow("Down", TelemetryFormat.formatSpeed(telemetry.downloadBps))
            TelemetryRow("Up", TelemetryFormat.formatSpeed(telemetry.uploadBps))
            TelemetryRow("Ping", TelemetryFormat.formatLatency(telemetry.latencyMs))
            TelemetryRow("Used", TelemetryFormat.formatBytes(telemetry.totalBytes))
        }
    }
}

@Composable
private fun TelemetryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1
        )
    }
}

@Composable
private fun TrafficRatioAndModeCard(
    routingMode: RoutingMode,
    manualWifiWeightPercent: Int,
    effectiveWifiWeightPercent: Int,
    onSelectRoutingMode: (RoutingMode) -> Unit,
    onWifiWeightChanged: (Int) -> Unit
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Traffic Ratio & Mode",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )

            // Quick-select chips for Auto-Balance, Weighted, and Failover Only
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val orderedModes = listOf(
                    RoutingMode.AUTO_ADAPTIVE,
                    RoutingMode.WEIGHTED,
                    RoutingMode.FAILOVER
                )
                orderedModes.forEach { mode ->
                    FilterChip(
                        selected = routingMode == mode,
                        onClick = { onSelectRoutingMode(mode) },
                        label = {
                            Text(
                                text = mode.chipLabel,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1
                            )
                        }
                    )
                }
            }

            val displayedWifi = if (routingMode == RoutingMode.WEIGHTED) {
                manualWifiWeightPercent
            } else {
                effectiveWifiWeightPercent
            }
            val displayedCell = (100 - displayedWifi).coerceIn(0, 100)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Wi-Fi $displayedWifi%",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Mobile $displayedCell%",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.secondary
                )
            }

            Slider(
                value = displayedWifi.toFloat(),
                onValueChange = { value ->
                    val snapped = value.roundToInt().coerceIn(0, 100)
                    if (routingMode != RoutingMode.WEIGHTED) {
                        onSelectRoutingMode(RoutingMode.WEIGHTED)
                    }
                    onWifiWeightChanged(snapped)
                },
                valueRange = 0f..100f
            )

            Text(
                text = routingMode.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SpeedTestComparisonCard(
    result: SpeedTestResult,
    onRunSpeedTest: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Speed Test (Dual vs. Single)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                }
                if (result.phase == SpeedTestPhase.COMPLETED && result.gainPercent > 0) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xFF1B8A5A).copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = "+${result.gainPercent}%",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = Color(0xFF1B8A5A),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            if (result.isRunning) {
                Text(
                    text = result.phase.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LinearProgressIndicator(
                    progress = { result.progress },
                    strokeCap = StrokeCap.Round,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                SpeedStatColumn("Wi-Fi Alone", result.wifiOnlyMbps)
                SpeedStatColumn("Cellular Alone", result.cellularOnlyMbps)
                SpeedStatColumn("Combined", result.combinedMbps, highlight = true)
            }

            result.errorMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            OutlinedButton(
                onClick = onRunSpeedTest,
                enabled = !result.isRunning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (result.isRunning) "Running Test…" else "Run Dual vs. Single Test")
            }
        }
    }
}

@Composable
private fun SpeedStatColumn(
    label: String,
    mbps: Double,
    highlight: Boolean = false
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = if (mbps > 0.0) String.format(java.util.Locale.US, "%.1f Mbps", mbps) else "—",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
        )
    }
}
