package com.aritrashield.app.ui.firewall

import com.aritrashield.app.ui.components.GlassCard
import com.aritrashield.app.ui.components.GlassDialog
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.aritrashield.app.data.model.AppFirewallMode
import com.aritrashield.app.data.model.FirewallAppInfo
import com.aritrashield.app.data.model.ShizukuStatus
import com.aritrashield.app.firewall.AppIconKey
import com.aritrashield.app.ui.components.ShizukuStatusBanner
import androidx.compose.ui.graphics.Color

@Composable
fun FirewallScreen(
    apps: List<FirewallAppInfo>,
    isLoading: Boolean,
    searchQuery: String,
    selectedFilter: AppFilterChip,
    shizukuStatus: ShizukuStatus,
    onSearchQueryChange: (String) -> Unit,
    onSelectFilter: (AppFilterChip) -> Unit,
    onSetFirewallMode: (FirewallAppInfo, AppFirewallMode) -> Unit,
    onBlockAllBackground: () -> Unit,
    onResetRules: () -> Unit,
    onExportJson: ((String) -> Unit) -> Unit,
    onImportJson: (String) -> Unit,
    onShizukuAction: () -> Unit,
    onSetLinks: (FirewallAppInfo, Boolean, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf<String?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(top = 12.dp)
    ) {
        // Header Row with Overflow Menu
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Firewall",
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                Text(
                    text = "${apps.size} apps · rules apply while protection is on",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "Bulk actions"
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Block All Background") },
                        leadingIcon = { Icon(Icons.Rounded.Block, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onBlockAllBackground()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Reset Rules") },
                        leadingIcon = { Icon(Icons.Rounded.RestartAlt, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onResetRules()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Export JSON") },
                        leadingIcon = { Icon(Icons.Rounded.Upload, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onExportJson { json -> showExportDialog = json }
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Import JSON") },
                        leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            importText = ""
                            showImportDialog = true
                        }
                    )
                }
            }
        }

        if (shizukuStatus != ShizukuStatus.READY) {
            Spacer(modifier = Modifier.height(10.dp))
            ShizukuStatusBanner(
                status = shizukuStatus,
                onActionClick = onShizukuAction,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Pill Search Field
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = { Text("Search apps or package names…") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.surfaceContainerHigh
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Filter Chips
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(AppFilterChip.entries) { chip ->
                val selected = chip == selectedFilter
                FilterChip(
                    selected = selected,
                    onClick = { onSelectFilter(chip) },
                    label = { Text(chip.label, style = MaterialTheme.typography.labelLarge) },
                    shape = CircleShape,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else if (apps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No apps match your current filter.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 104.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(apps, key = { it.packageName }) { app ->
                    FirewallAppRow(
                        app = app,
                        onSetMode = { onSetFirewallMode(app, it) },
                        onSetLinks = { wifi, mobile -> onSetLinks(app, wifi, mobile) }
                    )
                }
            }
        }
    }

    // Export JSON Dialog
    showExportDialog?.let { json ->
        GlassDialog(
            onDismissRequest = { showExportDialog = null },
            title = { Text("Exported Firewall Rules") },
            text = {
                OutlinedTextField(
                    value = json,
                    onValueChange = {},
                    readOnly = true,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(json))
                        showExportDialog = null
                    }
                ) {
                    Text("Copy JSON")
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = null }) {
                    Text("Close")
                }
            }
        )
    }

    // Import JSON Dialog
    if (showImportDialog) {
        GlassDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Import Firewall Rules") },
            text = {
                OutlinedTextField(
                    value = importText,
                    onValueChange = { importText = it },
                    placeholder = { Text("Paste exported JSON here…") },
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onImportJson(importText)
                        showImportDialog = false
                    },
                    enabled = importText.isNotBlank()
                ) {
                    Text("Import")
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun FirewallAppRow(
    app: FirewallAppInfo,
    onSetMode: (AppFirewallMode) -> Unit,
    onSetLinks: (Boolean, Boolean) -> Unit
) {
    val modeLabel = when {
        app.firewallMode == AppFirewallMode.BLOCK -> "All connections blocked"
        !app.wifiAllowed -> "Mobile data only"
        !app.mobileAllowed -> "Wi-Fi only"
        app.firewallMode == AppFirewallMode.SOFT_ALLOW -> "Foreground only · needs Shizuku"
        else -> "Full access"
    }
    val modeColor = when (app.firewallMode) {
        AppFirewallMode.ALLOW -> Color(0xFF10B981)
        AppFirewallMode.SOFT_ALLOW -> Color(0xFFF59E0B)
        AppFirewallMode.BLOCK -> Color(0xFFEF4444)
    }

    GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AsyncImage(
                    model = AppIconKey(app.packageName),
                    contentDescription = app.appName,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = app.appName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (app.isSystemApp) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Text(
                                    text = "SYS",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = modeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = modeColor,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { onSetLinks(!app.wifiAllowed, app.mobileAllowed) }) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = if (app.wifiAllowed) "Block on Wi-Fi" else "Allow on Wi-Fi",
                        tint = if (app.wifiAllowed) Color(0xFF10B981) else Color(0xFFEF4444)
                    )
                }
                IconButton(onClick = { onSetLinks(app.wifiAllowed, !app.mobileAllowed) }) {
                    Icon(
                        imageVector = Icons.Rounded.CellTower,
                        contentDescription = if (app.mobileAllowed) "Block on mobile data" else "Allow on mobile data",
                        tint = if (app.mobileAllowed) Color(0xFF10B981) else Color(0xFFEF4444)
                    )
                }
            }

            // 3-State Expressive Selector: Allow | Soft Allow (FG Only) | Block
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppFirewallMode.entries.forEach { mode ->
                        val selected = app.firewallMode == mode
                        val pillColor = when {
                            !selected -> Color.Transparent
                            mode == AppFirewallMode.ALLOW -> Color(0xFF10B981)
                            mode == AppFirewallMode.SOFT_ALLOW -> Color(0xFFF59E0B)
                            else -> Color(0xFFEF4444)
                        }
                        val textColor = when {
                            selected -> Color.White
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            onClick = { onSetMode(mode) },
                            shape = CircleShape,
                            color = pillColor,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = textColor,
                                maxLines = 1,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
