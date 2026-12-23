package com.nearexpiry.manager.presentation.screens.export

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Computer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.clickable
import com.nearexpiry.manager.utils.CompanyReportBuilder
import com.nearexpiry.manager.utils.QuantityFormatter
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.nearexpiry.manager.R
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.presentation.components.BottomNavigationBar
import com.nearexpiry.manager.presentation.screens.backup.BackupRestoreViewModel
import com.nearexpiry.manager.ui.components.BluetoothCatalogSyncDialog
import com.nearexpiry.manager.ui.components.BluetoothProjectSyncDialog
import com.nearexpiry.manager.presentation.components.GlassActionButton
import com.nearexpiry.manager.presentation.components.GlassActionTone
import com.nearexpiry.manager.presentation.components.GlassSectionCard
import com.nearexpiry.manager.presentation.components.GlassSelectableOption
import com.nearexpiry.manager.presentation.theme.CyanAccent
import com.nearexpiry.manager.presentation.theme.GreenAccent
import com.nearexpiry.manager.presentation.theme.OrangeAccent
import com.nearexpiry.manager.presentation.theme.SubtleGray
import com.nearexpiry.manager.presentation.theme.SurfaceDark
import com.nearexpiry.manager.utils.normalizeAsciiDigits
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportScreen(
    navController: NavController,
    viewModel: ExportViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val catalogSyncViewModel: BackupRestoreViewModel = hiltViewModel()
    val catalogSyncUiState by catalogSyncViewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var bluetoothDialogVisible by rememberSaveable { mutableStateOf(false) }
    var catalogBluetoothDialogVisible by rememberSaveable { mutableStateOf(false) }
    var pendingCatalogBluetoothSync by rememberSaveable { mutableStateOf(false) }
    val exportSuccessMsg = stringResource(R.string.export_successful)
    val shareCsvLabel = stringResource(R.string.share_csv)
    val bluetoothPermissionMessage = stringResource(R.string.bluetooth_permission_required)
    val bluetoothPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            emptyList()
        }
    }
    // ── Bluetooth radio on/off ───────────────────────────────────────────
    // Android doesn't allow silently flipping the radio on since API 31; the
    // closest to "automatic" is the system's own Enable Bluetooth dialog,
    // which turns it on in one tap without leaving the app.
    val bluetoothManager = remember {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }
    val bluetoothUnavailableMessage = stringResource(R.string.bluetooth_unavailable)
    val bluetoothNotEnabledMessage = stringResource(R.string.bluetooth_not_enabled)

    fun openSyncDialog() {
        bluetoothDialogVisible = true
        viewModel.openBluetoothSync()
    }

    fun openCatalogSyncDialog() {
        catalogBluetoothDialogVisible = true
        catalogSyncViewModel.openBluetoothCatalogSync()
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        // Re-check the actual adapter state rather than trusting resultCode —
        // some OEM skins return RESULT_CANCELED even when the user did turn it on.
        if (bluetoothManager?.adapter?.isEnabled == true) {
            if (pendingCatalogBluetoothSync) openCatalogSyncDialog() else openSyncDialog()
        } else {
            scope.launch { snackbarHostState.showSnackbar(bluetoothNotEnabledMessage) }
        }
    }

    fun ensureBluetoothOnThenSync(forCatalog: Boolean) {
        val adapter = bluetoothManager?.adapter
        when {
            adapter == null -> scope.launch { snackbarHostState.showSnackbar(bluetoothUnavailableMessage) }
            !adapter.isEnabled -> enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            forCatalog -> openCatalogSyncDialog()
            else -> openSyncDialog()
        }
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = bluetoothPermissions.isEmpty() || bluetoothPermissions.all { permission ->
            grants[permission] == true ||
                ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            ensureBluetoothOnThenSync(pendingCatalogBluetoothSync)
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(bluetoothPermissionMessage)
            }
        }
    }

    // Entry point for the "Sync Project via Bluetooth" action: permissions
    // first (ACTION_REQUEST_ENABLE itself needs BLUETOOTH_CONNECT on API 31+),
    // then make sure the radio is on, then open the sync dialog.
    fun startBluetoothSync(forCatalog: Boolean = false) {
        pendingCatalogBluetoothSync = forCatalog
        val missingPermissions = bluetoothPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            bluetoothPermissionLauncher.launch(missingPermissions.toTypedArray())
        } else {
            ensureBluetoothOnThenSync(forCatalog)
        }
    }

    val itemsToExport = uiState.itemsToExport
    val selectedProjectsCount = uiState.matchingProjects.count { it.project.id in uiState.selectedProjectIds }
    // Stock export always writes the entire selected Recheck template, while
    // normal projects export the current filtered/selected item list.
    val visibleExportRecordCount = when {
        uiState.useProjectExport -> uiState.selectedProjectRecordCount
        uiState.isStockMode && uiState.hasStockTemplate -> uiState.stockTemplateRecordCount
        else -> itemsToExport.size
    }
    // A selected Stock Recheck template can be exported even before any scan:
    // every template row then receives physical quantity zero. Without a template,
    // Stock export falls back to the built-in 8-column Excel using scanned items.
    val canExport = !uiState.isExporting && when {
        uiState.useProjectExport -> selectedProjectsCount > 0
        uiState.isStockMode && uiState.hasStockTemplate -> true
        else -> itemsToExport.isNotEmpty()
    }

    val saveMimeType = if (uiState.isStockMode || uiState.isDamageMode) {
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    } else {
        "text/csv"
    }
    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(saveMimeType)
    ) { uri ->
        if (uri != null) {
            if (uiState.isStockMode) viewModel.exportStockReportToUri(context, uri)
            else if (uiState.isDamageMode) viewModel.exportDamageReportToUri(context, uri)
            else viewModel.exportToUri(context, uri)
        }
    }
    val folderSaveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.exportSelectedProjectsToTreeUri(context, treeUri)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = { BottomNavigationBar(navController) },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                item {
                    Text(
                        stringResource(R.string.export_all_records_csv),
                        style = MaterialTheme.typography.headlineSmall.copy(color = CyanAccent, fontWeight = FontWeight.Bold)
                    )
                }
                item {
                    Text(
                        if (uiState.useProjectExport) {
                            stringResource(
                                R.string.export_projects_count_format,
                                selectedProjectsCount,
                                visibleExportRecordCount
                            )
                        } else {
                            stringResource(R.string.total_records_count_format, visibleExportRecordCount)
                        },
                        style = MaterialTheme.typography.bodyLarge.copy(color = SubtleGray)
                    )
                }

                // ── Export Selected Data Only toggle ─────────────────────
                item {
                    val dataToggleEnabled = !uiState.useProjectExport
                    GlassSectionCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.export_selected_data_only),
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        color = if (dataToggleEnabled) CyanAccent else SubtleGray,
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                                Switch(
                                    checked = uiState.useSelectiveExport && dataToggleEnabled,
                                    onCheckedChange = viewModel::setUseSelectiveExport,
                                    enabled = dataToggleEnabled,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = GreenAccent,
                                        checkedTrackColor = GreenAccent.copy(alpha = 0.4f)
                                    )
                                )
                            }

                            if (!dataToggleEnabled) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    stringResource(R.string.export_selected_data_disabled_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SubtleGray
                                )
                            } else if (uiState.useSelectiveExport) {
                                Spacer(Modifier.height(12.dp))

                                // ── Mode selector ──────────────────────────
                                GlassSelectableOption(
                                    label = stringResource(R.string.export_mode_by_tag_type),
                                    selected = uiState.exportMode == ExportMode.BY_FILTER,
                                    onClick = { viewModel.setExportMode(ExportMode.BY_FILTER) },
                                    trailingContent = {}
                                )
                                Spacer(Modifier.height(8.dp))
                                GlassSelectableOption(
                                    label = stringResource(R.string.export_mode_select_items),
                                    selected = uiState.exportMode == ExportMode.SELECT_ITEMS,
                                    onClick = { viewModel.setExportMode(ExportMode.SELECT_ITEMS) },
                                    trailingContent = {}
                                )

                                Spacer(Modifier.height(12.dp))

                                when (uiState.exportMode) {
                                    ExportMode.BY_FILTER -> ByFilterSection(uiState, viewModel)
                                    ExportMode.SELECT_ITEMS -> { /* item list rendered below as its own LazyColumn items */ }
                                }
                            }

                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(R.string.export_record_count_format, visibleExportRecordCount),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    color = if (visibleExportRecordCount == 0) MaterialTheme.colorScheme.error else GreenAccent,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        }
                    }
                }

                // ── Select Items mode: checkable list of every record ─────
                if (!uiState.useProjectExport && uiState.useSelectiveExport && uiState.exportMode == ExportMode.SELECT_ITEMS) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.selectAllItemsForExport() },
                                modifier = Modifier.weight(1f)
                            ) { Text(stringResource(R.string.export_select_all)) }
                            OutlinedButton(
                                onClick = { viewModel.clearAllItemsForExport() },
                                modifier = Modifier.weight(1f)
                            ) { Text(stringResource(R.string.export_clear_all)) }
                        }
                    }
                    items(uiState.allItems, key = { it.id }) { selectItem ->
                        SelectableExportItemRow(
                            item = selectItem,
                            checked = selectItem.id in uiState.selectedItemIds,
                            onToggle = { viewModel.toggleItemSelection(selectItem.id) }
                        )
                    }
                }

                // ── Export Selected Projects toggle ───────────────────────
                item {
                    GlassSectionCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.export_selected_projects),
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        color = CyanAccent,
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                                Switch(
                                    checked = uiState.useProjectExport,
                                    onCheckedChange = viewModel::setUseProjectExport,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = GreenAccent,
                                        checkedTrackColor = GreenAccent.copy(alpha = 0.4f)
                                    )
                                )
                            }

                            if (uiState.useProjectExport) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    stringResource(R.string.export_selected_projects_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(
                                    R.string.export_projects_count_format,
                                    selectedProjectsCount,
                                    uiState.selectedProjectRecordCount
                                ),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    color = if (selectedProjectsCount == 0) MaterialTheme.colorScheme.error else GreenAccent,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        }
                    }
                }

                // ── Selected Projects checklist ───────────────────────────
                if (uiState.useProjectExport) {
                    if (uiState.matchingProjects.isEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.export_projects_none_matching),
                                style = MaterialTheme.typography.bodySmall,
                                color = SubtleGray
                            )
                        }
                    } else {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { viewModel.selectAllProjectsForExport() },
                                    modifier = Modifier.weight(1f)
                                ) { Text(stringResource(R.string.export_select_all)) }
                                OutlinedButton(
                                    onClick = { viewModel.clearAllProjectsForExport() },
                                    modifier = Modifier.weight(1f)
                                ) { Text(stringResource(R.string.export_clear_all)) }
                            }
                        }
                        items(uiState.matchingProjects, key = { "project_${it.project.id}" }) { option ->
                            SelectableExportProjectRow(
                                option = option,
                                checked = option.project.id in uiState.selectedProjectIds,
                                onToggle = { viewModel.toggleProjectSelection(option.project.id) }
                            )
                        }
                    }
                }

                // ── Direct Bluetooth project sync ───────────────────────────
                item {
                    GlassActionButton(
                        label = stringResource(R.string.bluetooth_sync_title),
                        icon = Icons.Default.Bluetooth,
                        onClick = { startBluetoothSync() },
                        tone = GlassActionTone.Neutral
                    )
                }

                // Keep product catalog transfer directly below project transfer.
                item {
                    GlassActionButton(
                        label = stringResource(R.string.bluetooth_catalog_sync_title),
                        icon = Icons.Default.Bluetooth,
                        onClick = { startBluetoothSync(forCatalog = true) },
                        tone = GlassActionTone.Neutral
                    )
                }

                // ── Save / Share buttons ───────────────────────────────────
                item {
                    Spacer(Modifier.height(4.dp))
                    GlassActionButton(
                        label = when {
                            uiState.useProjectExport -> stringResource(R.string.save_excel_files)
                            uiState.isStockMode -> stringResource(R.string.save_stock_check_excel)
                            uiState.isDamageMode -> stringResource(R.string.save_damage_excel)
                            else -> stringResource(R.string.save_csv)
                        },
                        icon = Icons.Default.Save,
                        onClick = {
                            when {
                                uiState.useProjectExport -> viewModel.startMultiProjectExport(ExportViewModel.ReportDestination.MULTI_SAVE)
                                uiState.isDamageMode -> viewModel.startDamageExport(ExportViewModel.ReportDestination.DAMAGE_SAVE)
                                else -> saveLauncher.launch(
                                    if (uiState.isStockMode) viewModel.buildStockReportFilename()
                                    else viewModel.buildCsvFilename()
                                )
                            }
                        },
                        enabled = canExport,
                        tone = GlassActionTone.Neutral
                    )
                }
                item {
                    GlassActionButton(
                        label = when {
                            uiState.useProjectExport -> stringResource(R.string.share_excel_files)
                            uiState.isStockMode -> stringResource(R.string.share_stock_check_excel)
                            uiState.isDamageMode -> stringResource(R.string.share_damage_excel)
                            else -> stringResource(R.string.share_csv)
                        },
                        icon = Icons.Default.Share,
                        onClick = {
                            when {
                                uiState.useProjectExport -> viewModel.startMultiProjectExport(ExportViewModel.ReportDestination.SHARE)
                                uiState.isStockMode -> viewModel.generateStockReport(context)
                                uiState.isDamageMode -> viewModel.startDamageExport(ExportViewModel.ReportDestination.SHARE)
                                else -> viewModel.shareAsCsv(context)
                            }
                        },
                        enabled = canExport,
                        tone = GlassActionTone.Neutral
                    )
                }
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    if (uiState.useProjectExport) {
                        Text(
                            text = stringResource(R.string.export_selected_projects_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        GlassActionButton(
                            label = when (uiState.sendToPcState) {
                                ExportViewModel.SendToPcState.SEARCHING -> stringResource(R.string.searching_pc)
                                ExportViewModel.SendToPcState.SENDING -> stringResource(R.string.sending_to_pc)
                                else -> stringResource(R.string.send_excel_files_to_pc)
                            },
                            icon = Icons.Default.Computer,
                            onClick = { viewModel.startMultiProjectExport(ExportViewModel.ReportDestination.PC) },
                            enabled = canExport &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SEARCHING &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SENDING,
                            tone = GlassActionTone.Neutral
                        )
                    } else if (uiState.isStockMode) {
                        Text(
                            text = stringResource(R.string.stock_check_excel_title),
                            style = MaterialTheme.typography.titleMedium.copy(color = CyanAccent, fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = stringResource(R.string.stock_check_excel_description_format, uiState.projectName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                        GlassActionButton(
                            label = when (uiState.sendToPcState) {
                                ExportViewModel.SendToPcState.SEARCHING -> stringResource(R.string.searching_pc)
                                ExportViewModel.SendToPcState.SENDING -> stringResource(R.string.sending_to_pc)
                                else -> stringResource(R.string.send_stock_check_excel_to_pc)
                            },
                            icon = Icons.Default.Computer,
                            onClick = { viewModel.generateStockReport(context, sendToPc = true) },
                            enabled = canExport &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SEARCHING &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SENDING,
                            tone = GlassActionTone.Neutral
                        )
                    } else if (uiState.isDamageMode) {
                        Text(
                            text = stringResource(R.string.company_report_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        GlassActionButton(
                            label = when (uiState.sendToPcState) {
                                ExportViewModel.SendToPcState.SEARCHING -> stringResource(R.string.searching_pc)
                                ExportViewModel.SendToPcState.SENDING -> stringResource(R.string.sending_to_pc)
                                else -> stringResource(R.string.send_to_pc)
                            },
                            icon = Icons.Default.Computer,
                            onClick = { viewModel.startDamageExport(ExportViewModel.ReportDestination.PC) },
                            enabled = !uiState.isExporting &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SEARCHING &&
                                uiState.sendToPcState != ExportViewModel.SendToPcState.SENDING,
                            tone = GlassActionTone.Neutral
                        )
                    } else {
                        Text(
                            stringResource(R.string.company_report_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        GlassActionButton(
                            label = when (uiState.sendToPcState) {
                                ExportViewModel.SendToPcState.SEARCHING -> stringResource(R.string.searching_pc)
                                ExportViewModel.SendToPcState.SENDING -> stringResource(R.string.sending_to_pc)
                                else -> stringResource(R.string.send_to_pc)
                            },
                            icon = Icons.Default.Computer,
                            onClick = { viewModel.startCompanyReport(ExportViewModel.ReportDestination.PC) },
                            enabled = uiState.sendToPcState != ExportViewModel.SendToPcState.SEARCHING &&
                                      uiState.sendToPcState != ExportViewModel.SendToPcState.SENDING,
                            tone = GlassActionTone.Neutral
                        )
                    }
                }
            }

            // Loading overlay
            if (uiState.isExporting) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f))
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier.width(200.dp),
                        elevation = CardDefaults.cardElevation(4.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(stringResource(R.string.exporting), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }

    if (uiState.error != null) {
        LaunchedEffect(uiState.error) {
            scope.launch {
                snackbarHostState.showSnackbar(uiState.error!!)
                viewModel.clearError()
            }
        }
    }

    if (uiState.success) {
        LaunchedEffect(Unit) {
            scope.launch {
                snackbarHostState.showSnackbar(exportSuccessMsg)
                viewModel.resetSuccess()
            }
        }
    }

    if (uiState.damageSaveReady) {
        LaunchedEffect(uiState.damageSaveReady) {
            viewModel.consumeDamageExportReady()
            saveLauncher.launch(viewModel.buildDamageReportFilename())
        }
    }
    if (uiState.damageShareReady) {
        LaunchedEffect(uiState.damageShareReady) {
            viewModel.consumeDamageExportReady()
            viewModel.generateDamageReport(context)
        }
    }
    if (uiState.damagePcReady) {
        LaunchedEffect(uiState.damagePcReady) {
            viewModel.consumeDamageExportReady()
            viewModel.generateDamageReport(context, sendToPc = true)
        }
    }

    if (uiState.multiSaveReady) {
        LaunchedEffect(uiState.multiSaveReady) {
            viewModel.consumeMultiExportReady()
            folderSaveLauncher.launch(null)
        }
    }
    if (uiState.multiShareReady) {
        LaunchedEffect(uiState.multiShareReady) {
            viewModel.consumeMultiExportReady()
            viewModel.shareSelectedProjects(context)
        }
    }
    if (uiState.multiPcReady) {
        LaunchedEffect(uiState.multiPcReady) {
            viewModel.consumeMultiExportReady()
            viewModel.sendSelectedProjectsToPc(context)
        }
    }

    uiState.shareFileUri?.let { uri ->
        LaunchedEffect(uri) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(sendIntent, shareCsvLabel))
            viewModel.consumeShareFileUri()
        }
    }

    // ── Company report: share the generated .xlsm ──────────────────────────
    uiState.reportFileUri?.let { uri ->
        LaunchedEffect(uri) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(sendIntent, context.getString(R.string.make_excel_file)))
            viewModel.consumeReportFileUri()
        }
    }

    // ── Multi-project Excel files: share all separate .xlsx files ──────────
    if (uiState.reportFileUris.isNotEmpty()) {
        LaunchedEffect(uiState.reportFileUris) {
            val uris = uiState.reportFileUris
            val mime = MultiProjectExportHelper.XLSX_MIME
            val sendIntent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                    clipData = ClipData.newRawUri(null, uris.first())
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = mime
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                    clipData = ClipData.newRawUri(null, uris.first()).apply {
                        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            context.startActivity(Intent.createChooser(sendIntent, context.getString(R.string.share_excel_files)))
            viewModel.consumeReportFileUris()
        }
    }

    uiState.reportSummary?.let { summary ->
        LaunchedEffect(summary) {
            scope.launch {
                snackbarHostState.showSnackbar(summary)
                viewModel.clearReportSummary()
            }
        }
    }

    // ── Send-to-PC result handling ─────────────────────────────────────────
    when (uiState.sendToPcState) {
        ExportViewModel.SendToPcState.SUCCESS -> {
            LaunchedEffect(uiState.sendToPcMessage) {
                scope.launch {
                    snackbarHostState.showSnackbar(uiState.sendToPcMessage)
                    viewModel.resetSendToPc()
                }
            }
        }
        ExportViewModel.SendToPcState.ERROR -> {
            LaunchedEffect(uiState.sendToPcMessage) {
                scope.launch {
                    snackbarHostState.showSnackbar(uiState.sendToPcMessage)
                    viewModel.resetSendToPc()
                }
            }
        }
        ExportViewModel.SendToPcState.NOT_CONNECTED -> {
            AlertDialog(
                onDismissRequest = { viewModel.resetSendToPc() },
                title = { Text(stringResource(R.string.pc_not_connected_title)) },
                text = { Text(stringResource(R.string.pc_not_connected_body)) },
                confirmButton = {
                    TextButton(onClick = { viewModel.resetSendToPc() }) {
                        Text(stringResource(R.string.ok))
                    }
                }
            )
        }
        else -> {}
    }

    // ── Branch ID prompt ───────────────────────────────────────────────────
    if (uiState.showBranchIdDialog) {
        var branchId by remember(uiState.lastBranchId) { mutableStateOf(uiState.lastBranchId) }
        AlertDialog(
            onDismissRequest = { viewModel.dismissBranchIdDialog() },
            title = { Text(stringResource(R.string.branch_id_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.branch_id_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = branchId,
                        onValueChange = { branchId = it.normalizeAsciiDigits().filter { c -> c in '0'..'9' } },
                        label = { Text(stringResource(R.string.branch_id_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.validateBranchAndPickMonths(branchId) },
                    enabled = branchId.isNotBlank()
                ) {
                    Text(stringResource(R.string.next))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissBranchIdDialog() }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // ── Month selection step ───────────────────────────────────────────────
    if (uiState.showMonthPicker) {
        val selected = remember(uiState.availableMonths) {
            mutableStateListOf<CompanyReportBuilder.YearMonth>()
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissMonthPicker() },
            title = { Text(stringResource(R.string.select_months_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.select_months_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    uiState.availableMonths.forEach { ym ->
                        val checked = selected.contains(ym)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (checked) selected.remove(ym) else selected.add(ym)
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    if (it) selected.add(ym) else selected.remove(ym)
                                }
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(ym.label())
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.generateForMonths(context, selected.toSet()) },
                    enabled = selected.isNotEmpty()
                ) {
                    Text(stringResource(R.string.generate))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissMonthPicker() }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (catalogBluetoothDialogVisible || catalogSyncUiState.showBluetoothCatalogSyncDialog) {
        BluetoothCatalogSyncDialog(
            pairedDevices = catalogSyncUiState.bluetoothCatalogDevices,
            isBusy = catalogSyncUiState.bluetoothCatalogBusy,
            statusMessage = when (catalogSyncUiState.bluetoothCatalogResult) {
                BackupRestoreViewModel.CatalogBluetoothResult.SENT ->
                    context.getString(R.string.bluetooth_catalog_sync_sent_format, catalogSyncUiState.bluetoothCatalogProductCount ?: 0)
                BackupRestoreViewModel.CatalogBluetoothResult.RECEIVED ->
                    context.getString(R.string.bluetooth_catalog_sync_received_format, catalogSyncUiState.bluetoothCatalogProductCount ?: 0)
                BackupRestoreViewModel.CatalogBluetoothResult.FAILURE ->
                    context.getString(R.string.bluetooth_catalog_sync_failed_format, catalogSyncUiState.bluetoothCatalogError.orEmpty())
                BackupRestoreViewModel.CatalogBluetoothResult.IDLE -> null
            },
            isError = catalogSyncUiState.bluetoothCatalogResult == BackupRestoreViewModel.CatalogBluetoothResult.FAILURE,
            onDismiss = {
                catalogBluetoothDialogVisible = false
                catalogSyncViewModel.closeBluetoothCatalogSync()
            },
            onCancelTransfer = catalogSyncViewModel::cancelBluetoothCatalogTransfer,
            onRefresh = catalogSyncViewModel::refreshBluetoothCatalogDevices,
            onReceive = catalogSyncViewModel::receiveBluetoothCatalog,
            onSend = catalogSyncViewModel::sendBluetoothCatalog
        )
    }

    if (bluetoothDialogVisible || uiState.showBluetoothSyncDialog) {
        BluetoothProjectSyncDialog(
            projectName = uiState.projectName,
            pairedDevices = uiState.bluetoothDevices,
            isBusy = uiState.bluetoothSyncBusy,
            selectedProjectCount = if (uiState.useProjectExport) selectedProjectsCount else null,
            statusMessage = when (uiState.bluetoothSyncResult) {
                BluetoothSyncResult.SUCCESS -> stringResource(R.string.bluetooth_sync_complete)
                BluetoothSyncResult.IMPORTED -> if (uiState.bluetoothImportedProjectCount > 1) {
                    stringResource(
                        R.string.bluetooth_sync_imported_multi_format,
                        uiState.bluetoothImportedProjectCount,
                        uiState.bluetoothImportedProjectName.orEmpty()
                    )
                } else {
                    stringResource(
                        R.string.bluetooth_sync_imported_format,
                        uiState.bluetoothImportedProjectName.orEmpty()
                    )
                }
                BluetoothSyncResult.FAILURE -> stringResource(
                    R.string.bluetooth_sync_failed_format,
                    uiState.bluetoothSyncError.orEmpty()
                )
                BluetoothSyncResult.IDLE -> null
            },
            isError = uiState.bluetoothSyncResult == BluetoothSyncResult.FAILURE,
            onDismiss = {
                bluetoothDialogVisible = false
                viewModel.closeBluetoothSync()
            },
            onCancelTransfer = viewModel::cancelBluetoothTransfer,
            onRefresh = viewModel::refreshBluetoothDevices,
            onReceive = viewModel::receiveBluetoothProject,
            onSend = viewModel::sendBluetoothProject
        )
    }
}

/** Tag/Type chips + From/To date range pickers (AND-combined, empty = no restriction). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ByFilterSection(
    uiState: ExportViewModel.ExportUiState,
    viewModel: ExportViewModel
) {
    var showFromPicker by remember { mutableStateOf(false) }
    var showToPicker by remember { mutableStateOf(false) }
    val dateFmt = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd", java.util.Locale.US) }

    Text(
        stringResource(R.string.export_filter_by_type),
        style = MaterialTheme.typography.labelLarge.copy(color = SubtleGray)
    )
    Spacer(Modifier.height(6.dp))
    FlowRowChips(
        options = EXPORT_UNIT_CHIPS,
        selected = uiState.selectedUnits,
        onToggle = viewModel::toggleUnit
    )

    Spacer(Modifier.height(16.dp))
    Text(
        stringResource(R.string.export_date_range),
        style = MaterialTheme.typography.labelLarge.copy(color = SubtleGray)
    )
    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DateFieldButton(
            label = stringResource(R.string.export_from_date),
            date = uiState.dateFrom,
            formatter = dateFmt,
            onClick = { showFromPicker = true },
            onClear = { viewModel.setDateFrom(null) },
            modifier = Modifier.weight(1f)
        )
        DateFieldButton(
            label = stringResource(R.string.export_to_date),
            date = uiState.dateTo,
            formatter = dateFmt,
            onClick = { showToPicker = true },
            onClear = { viewModel.setDateTo(null) },
            modifier = Modifier.weight(1f)
        )
    }

    if (showFromPicker) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = uiState.dateFrom?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showFromPicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { millis ->
                        viewModel.setDateFrom(
                            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                        )
                    }
                    showFromPicker = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showFromPicker = false }) { Text(stringResource(R.string.cancel)) }
            }
        ) { DatePicker(state = state) }
    }

    if (showToPicker) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = uiState.dateTo?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showToPicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { millis ->
                        viewModel.setDateTo(
                            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                        )
                    }
                    showToPicker = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showToPicker = false }) { Text(stringResource(R.string.cancel)) }
            }
        ) { DatePicker(state = state) }
        }

}

@Composable
private fun DateFieldButton(

    label: String,
    date: LocalDate?,
    formatter: DateTimeFormatter,
    onClick: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        GlassActionButton(
            label = date?.format(formatter) ?: label,
            icon = Icons.Default.CalendarMonth,
            onClick = onClick,
            tone = GlassActionTone.Neutral
        )
        if (date != null) {
            TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.export_clear_date), style = MaterialTheme.typography.labelSmall, color = SubtleGray)
            }
        }
    }
}

/** Simple wrapping row of multi-select FilterChips (avoids pulling in the experimental FlowRow API). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowChips(
    options: List<String>,
    selected: Set<String>,
    onToggle: (String) -> Unit
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(
                selected = option in selected,
                onClick = { onToggle(option) },
                label = {
                    Text(if (option == EXPORT_UNIT_OTHER) stringResource(R.string.export_unit_other) else option)
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = CyanAccent.copy(alpha = 0.2f),
                    selectedLabelColor = CyanAccent
                )
            )
        }
    }
}

@Composable
private fun SelectableExportItemRow(
    item: ExpiryItem,
    checked: Boolean,
    onToggle: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .border(
                width = if (checked) 1.5.dp else 1.dp,
                color = if (checked) CyanAccent else CyanAccent.copy(alpha = 0.30f),
                shape = RoundedCornerShape(16.dp)
            ),
        onClick = onToggle,
        colors = CardDefaults.cardColors(
            containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer else SurfaceDark
        ),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(checkedColor = CyanAccent)
            )
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = CyanAccent,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.expiry_format, item.expiryDate),
                        style = MaterialTheme.typography.bodySmall.copy(color = GreenAccent)
                    )
                    Text(
                        text = stringResource(
                            R.string.qty_format,
                            QuantityFormatter.format(item.quantity)
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(color = OrangeAccent)
                    )
                    if (item.unit != null) {
                        Text(
                            text = item.unit,
                            style = MaterialTheme.typography.bodySmall.copy(color = SubtleGray)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectableExportProjectRow(
    option: ExportProjectOption,
    checked: Boolean,
    onToggle: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .border(
                width = if (checked) 1.5.dp else 1.dp,
                color = if (checked) CyanAccent else CyanAccent.copy(alpha = 0.30f),
                shape = RoundedCornerShape(16.dp)
            ),
        onClick = onToggle,
        colors = CardDefaults.cardColors(
            containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer else SurfaceDark
        ),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(checkedColor = CyanAccent)
            )
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = option.project.name,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = CyanAccent,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
                Text(
                    text = stringResource(R.string.export_project_items_count_format, option.itemCount),
                    style = MaterialTheme.typography.bodySmall.copy(color = GreenAccent)
                )
            }
        }
    }
}
