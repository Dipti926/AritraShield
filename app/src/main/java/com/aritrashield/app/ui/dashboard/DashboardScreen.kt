package com.aritrashield.app.ui.dashboard

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aritrashield.app.data.model.AdBlockStats
import com.aritrashield.app.data.model.EngineState
import com.aritrashield.app.data.model.ShizukuStatus
import com.aritrashield.app.data.model.SpeedMetrics
import com.aritrashield.app.ui.components.ExpressiveSectionHeader
import com.aritrashield.app.ui.components.ShizukuStatusBanner
import com.aritrashield.app.ui.components.StatusPill
import java.util.Locale

@Composable
fun DashboardScreen(
    engineState: EngineState,
    speedMetrics: SpeedMetrics,
    adBlockStats: AdBlockStats,
    blockedRulesCount: Int,
    shizukuStatus: ShizukuStatus,
    onToggleEngine: () -> Unit,
    onShizukuAction: () -> Unit,
    onNavigateToFirewall: () -> Unit,
    onNavigateToBooster: () -> Unit,
    onNavigateToAdBlock: () -> Unit,
    errorMessage: String? = null,
    modifier: Modifier = Modifier
) {
    val isRunning = engineState == EngineState.RUNNING
    val isTransitioning = engineState == EngineState.STARTING || engineState == EngineState.STOPPING

    val heroContainerColor by animateColorAsState(
        targetValue = when {
            isRunning -> MaterialTheme.colorScheme.secondaryContainer
            isTransitioning -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "hero_bg"
    )
    val heroContentColor by animateColorAsState(
        targetValue = when {
            isRunning -> MaterialTheme.colorScheme.onSecondaryContainer
            isTransitioning -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        label = "hero_fg"
    )
    val buttonScale by animateFloatAsState(
        targetValue = if (isRunning) 1.04f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "hero_btn_scale"
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "AritraShield",
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.ExtraBold),
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Unified Firewall · Dual-Lane · AdBlock",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (shizukuStatus != ShizukuStatus.READY) {
            item {
                ShizukuStatusBanner(
                    status = shizukuStatus,
                    onActionClick = onShizukuAction
                )
            }
        }

        // Hero Status Card
        item {
            Card(
                shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(containerColor = heroContainerColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = heroContentColor.copy(alpha = 0.12f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = heroContentColor,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = when (engineState) {
                                    EngineState.RUNNING -> "Unified Engine Active"
                                    EngineState.STARTING -> "Initializing Engine…"
                                    EngineState.STOPPING -> "Stopping Engine…"
                                    EngineState.ERROR -> "Engine Error"
                                    EngineState.STOPPED -> "Standby · Ready to Protect"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = heroContentColor
                            )
                        }
                    }

                    // Expressive Circular Power Button
                    Box(
                        modifier = Modifier
                            .size(124.dp)
                            .scale(buttonScale)
                            .clip(CircleShape)
                            .background(
                                if (isRunning) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.primary
                            )
                            .clickable(enabled = !isTransitioning) { onToggleEngine() },
                        contentAlignment = Alignment.Center
                    ) {
                        if (isTransitioning) {
                            CircularProgressIndicator(
                                color = if (isRunning) MaterialTheme.colorScheme.onSecondary
                                else MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 4.dp,
                                modifier = Modifier.size(44.dp)
                            )
                        } else {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = Icons.Rounded.PowerSettingsNew,
                                    contentDescription = if (isRunning) "Stop Engine" else "Start Engine",
                                    tint = if (isRunning) MaterialTheme.colorScheme.onSecondary
                                    else MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(42.dp)
                                )
                                Text(
                                    text = if (isRunning) "STOP" else "START",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                    color = if (isRunning) MaterialTheme.colorScheme.onSecondary
                                    else MaterialTheme.colorScheme.onPrimary
                                )
                            }
                        }
                    }

                    Text(
                        text = when {
                            isRunning -> "Unified VpnService active · Dual-Lane bonding & DNS AdBlock protecting your traffic."
                            engineState == EngineState.ERROR -> "Engine stopped after an error. Review details below or in Booster → Diagnostics."
                            else -> "Tap to start the unified VpnService engine alongside the Shizuku firewall."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = heroContentColor.copy(alpha = 0.8f)
                    )

                    if (engineState == EngineState.ERROR && !errorMessage.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }
        }

        // Live Dual-Connection Speed Card
        item {
            Card(
                shape = RoundedCornerShape(26.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onNavigateToBooster() }
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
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
                                text = "Live Dual-Connection",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "${speedMetrics.latencyMs} ms",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val combinedHero = if (speedMetrics.combinedDownBps >= 100_000.0 / 8.0) {
                            String.format(Locale.US, "%.1f", speedMetrics.combinedMbps)
                        } else if (speedMetrics.combinedDownBps >= 1024.0) {
                            String.format(Locale.US, "%.0f", speedMetrics.combinedDownBps / 1024.0)
                        } else {
                            String.format(Locale.US, "%.1f", speedMetrics.combinedMbps)
                        }
                        val combinedUnit = if (speedMetrics.combinedDownBps >= 100_000.0 / 8.0 || speedMetrics.combinedDownBps < 1024.0) {
                            "Mbps combined"
                        } else {
                            "KB/s combined"
                        }
                        Text(
                            text = combinedHero,
                            style = MaterialTheme.typography.displayMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = combinedUnit,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        if (speedMetrics.bindingBoostMbps >= 0.1) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                modifier = Modifier.padding(bottom = 8.dp)
                            ) {
                                Text(
                                    text = String.format(Locale.US, "+%.1f boost", speedMetrics.bindingBoostMbps),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

                    val wifiRatio = if (speedMetrics.combinedDownBps > 0.0) {
                        (speedMetrics.wifiDownBps / speedMetrics.combinedDownBps).toFloat().coerceIn(0f, 1f)
                    } else 0f

                    LinearProgressIndicator(
                        progress = { wifiRatio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(CircleShape),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.3f),
                        strokeCap = StrokeCap.Round
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SpeedMiniCard(
                            label = "Wi-Fi",
                            speed = com.aritrashield.app.data.model.formatBitsRateFromBps(speedMetrics.wifiDownBps),
                            icon = Icons.Rounded.Wifi,
                            accent = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        SpeedMiniCard(
                            label = "Mobile Data",
                            speed = com.aritrashield.app.data.model.formatBitsRateFromBps(speedMetrics.cellularDownBps),
                            icon = Icons.Rounded.CellTower,
                            accent = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (speedMetrics.combinedUpBps > 0.0 || speedMetrics.combinedDownBps > 0.0) {
                        Text(
                            text = "↓ ${com.aritrashield.app.data.model.formatBytesPerSec(speedMetrics.combinedDownBps)}   ↑ ${com.aritrashield.app.data.model.formatBytesPerSec(speedMetrics.combinedUpBps)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Quick Status Pills
        item {
            ExpressiveSectionHeader(
                title = "Protection Snapshot",
                subtitle = "Real-time counts from Room & Shizuku"
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatusPill(
                    label = "Blocked Rules",
                    value = "$blockedRulesCount",
                    icon = Icons.Rounded.Block,
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onNavigateToFirewall() }
                )
                StatusPill(
                    label = "Ads Blocked",
                    value = "${adBlockStats.blockedToday}",
                    icon = Icons.Rounded.Shield,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onNavigateToAdBlock() }
                )
            }
        }

        item {
            StatusPill(
                label = "Shizuku Firewall Bridge",
                value = shizukuStatus.label,
                icon = Icons.Rounded.Memory,
                containerColor = if (shizukuStatus == ShizukuStatus.READY) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (shizukuStatus == ShizukuStatus.READY) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onShizukuAction() }
            )
        }
    }
}

@Composable
private fun SpeedMiniCard(
    label: String,
    speed: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = speed,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
