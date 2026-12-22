package com.nearexpiry.manager.presentation.screens.settings

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.nearexpiry.manager.R
import com.nearexpiry.manager.presentation.components.GlassActionButton
import com.nearexpiry.manager.presentation.components.GlassActionTone
import com.nearexpiry.manager.presentation.components.PriceTagPairingQrScannerDialog
import com.nearexpiry.manager.presentation.screens.backup.BackupRestoreViewModel
import com.nearexpiry.manager.ui.components.BluetoothCatalogSyncDialog

@Composable
fun CatalogSettingsPanel(
    context: Context,
    viewModel: BackupRestoreViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var showDeleteDialog by remember { mutableStateOf(false) }
    var localBtError by remember { mutableStateOf<String?>(null) }
    val bluetoothPermissionMessage = stringResource(R.string.bluetooth_permission_required)
    val bluetoothEnableMessage = stringResource(R.string.bluetooth_not_enabled)
    val bluetoothUnavailableMessage = stringResource(R.string.bluetooth_unavailable)
    val bluetoothPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
    }
    val bluetoothEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter != null && adapter.isEnabled) {
            localBtError = null
            viewModel.openBluetoothCatalogSync()
        } else {
            localBtError = bluetoothEnableMessage
        }
    }
    fun ensureBluetoothOnThenOpen() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            localBtError = bluetoothUnavailableMessage
            return
        }
        if (adapter.isEnabled) {
            localBtError = null
            viewModel.openBluetoothCatalogSync()
        } else {
            runCatching {
                bluetoothEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }.onFailure {
                localBtError = bluetoothEnableMessage
            }
        }
    }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            ensureBluetoothOnThenOpen()
        } else {
            localBtError = bluetoothPermissionMessage
        }
    }
    fun startBluetoothCatalogSync() {
        val missing = bluetoothPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            bluetoothPermissionLauncher.launch(missing.toTypedArray())
        } else {
            ensureBluetoothOnThenOpen()
        }
    }

    val updateLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.updateCatalog(context, uri)
    }
    val recheckLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importRecheckExcel(context, uri)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            if (state.catalogCount > 0) stringResource(R.string.catalog_status_count, state.catalogCount)
            else stringResource(R.string.catalog_status_empty),
            style = MaterialTheme.typography.titleSmall,
            color = if (state.catalogCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Text(stringResource(R.string.update_catalog_description), style = MaterialTheme.typography.bodySmall)
        Text(
            if (state.pairedPriceTagPcName.isBlank()) stringResource(R.string.price_tag_connection_not_paired)
            else stringResource(R.string.price_tag_connection_paired_format, state.pairedPriceTagPcName),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        GlassActionButton(
            label = stringResource(R.string.pair_price_tag_pc),
            onClick = viewModel::preparePriceTagQrScan,
            enabled = !state.isLoading,
            tone = GlassActionTone.Neutral
        )
        if (state.pairedPriceTagPcName.isNotBlank()) {
            GlassActionButton(
                label = stringResource(R.string.price_tag_test_connection),
                onClick = viewModel::testPairedPriceTagPc,
                enabled = !state.isLoading,
                tone = GlassActionTone.Neutral
            )
            GlassActionButton(
                label = stringResource(R.string.price_tag_forget_pc),
                onClick = viewModel::forgetPairedPriceTagPc,
                enabled = !state.isLoading,
                tone = GlassActionTone.Destructive
            )
        }
        GlassActionButton(
            label = stringResource(R.string.update_catalog),
            onClick = { updateLauncher.launch(arrayOf("*/*")) },
            enabled = !state.isLoading,
            tone = GlassActionTone.Neutral
        )
        GlassActionButton(
            label = stringResource(R.string.get_catalog_wifi),
            onClick = viewModel::pullCatalogFromPc,
            enabled = !state.isLoading && state.wifiState != BackupRestoreViewModel.WifiCatalogState.DISCOVERING && state.wifiState != BackupRestoreViewModel.WifiCatalogState.DOWNLOADING,
            tone = GlassActionTone.Neutral
        )
        if (state.wifiState == BackupRestoreViewModel.WifiCatalogState.DISCOVERING || state.wifiState == BackupRestoreViewModel.WifiCatalogState.DOWNLOADING) {
            LinearProgressIndicator(progress = { state.wifiProgress }, modifier = Modifier.fillMaxWidth())
        }
        if (state.wifiStatus.isNotBlank()) Text(state.wifiStatus, style = MaterialTheme.typography.bodySmall, color = if (state.wifiState == BackupRestoreViewModel.WifiCatalogState.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        GlassActionButton(
            label = stringResource(R.string.bluetooth_catalog_sync_title),
            onClick = ::startBluetoothCatalogSync,
            enabled = !state.isLoading && !state.bluetoothCatalogBusy,
            tone = GlassActionTone.Neutral
        )
        localBtError?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        state.error?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        state.success?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        state.catalogUpdateCount?.let { count ->
            Text(
                stringResource(R.string.update_catalog_result_format, count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        GlassActionButton(
            label = stringResource(R.string.stock_recheck_file_excel),
            onClick = { recheckLauncher.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/vnd.ms-excel", "application/octet-stream")) },
            enabled = !state.isLoading,
            tone = GlassActionTone.Neutral
        )
        Text(
            if (state.recheckCodeCount > 0) stringResource(R.string.recheck_file_selected_format, state.recheckFileName.ifBlank { stringResource(R.string.recheck_excel_default_name) }, state.recheckCodeCount, state.recheckSourceCodeRowCount)
            else stringResource(R.string.recheck_file_select_description),
            style = MaterialTheme.typography.bodySmall
        )
        if (state.recheckCodeCount > 0) {
            GlassActionButton(label = stringResource(R.string.recheck_file_delete), onClick = { showDeleteDialog = true }, enabled = !state.isLoading, tone = GlassActionTone.Destructive)
        }
    }

    if (state.priceTagConnectionState == BackupRestoreViewModel.PriceTagConnectionState.QR_SCAN_READY) {
        PriceTagPairingQrScannerDialog(onPayloadScanned = viewModel::handlePriceTagQrScanned, onDismiss = viewModel::dismissPriceTagPairing)
    }
    state.pendingPriceTagPairing?.let { pairing ->
        if (state.priceTagConnectionState == BackupRestoreViewModel.PriceTagConnectionState.CONFIRMING_PC) {
            AlertDialog(onDismissRequest = viewModel::dismissPriceTagPairing, title = { Text(stringResource(R.string.price_tag_confirm_title)) }, text = { Text(stringResource(R.string.price_tag_confirm_message, pairing.pcName, pairing.host, pairing.port)) }, confirmButton = { TextButton(onClick = viewModel::confirmPriceTagPairing) { Text(stringResource(R.string.confirm)) } }, dismissButton = { TextButton(onClick = viewModel::dismissPriceTagPairing) { Text(stringResource(R.string.cancel)) } })
        }
    }
    if (state.showBluetoothCatalogSyncDialog) {
        BluetoothCatalogSyncDialog(
            pairedDevices = state.bluetoothCatalogDevices,
            isBusy = state.bluetoothCatalogBusy,
            statusMessage = when (state.bluetoothCatalogResult) {
                BackupRestoreViewModel.CatalogBluetoothResult.SENT ->
                    stringResource(R.string.bluetooth_catalog_sync_sent_format, state.bluetoothCatalogProductCount ?: 0)
                BackupRestoreViewModel.CatalogBluetoothResult.RECEIVED ->
                    stringResource(R.string.bluetooth_catalog_sync_received_format, state.bluetoothCatalogProductCount ?: 0)
                BackupRestoreViewModel.CatalogBluetoothResult.FAILURE ->
                    stringResource(R.string.bluetooth_catalog_sync_failed_format, state.bluetoothCatalogError.orEmpty())
                BackupRestoreViewModel.CatalogBluetoothResult.IDLE -> null
            },
            isError = state.bluetoothCatalogResult == BackupRestoreViewModel.CatalogBluetoothResult.FAILURE,
            onDismiss = viewModel::closeBluetoothCatalogSync,
            onCancelTransfer = viewModel::cancelBluetoothCatalogTransfer,
            onRefresh = viewModel::refreshBluetoothCatalogDevices,
            onReceive = viewModel::receiveBluetoothCatalog,
            onSend = viewModel::sendBluetoothCatalog
        )
    }
    if (showDeleteDialog) {
        AlertDialog(onDismissRequest = { showDeleteDialog = false }, title = { Text(stringResource(R.string.recheck_file_delete_title)) }, text = { Text(stringResource(R.string.recheck_file_delete_message)) }, confirmButton = { TextButton(onClick = { showDeleteDialog = false; viewModel.deleteRecheckFile() }) { Text(stringResource(R.string.delete)) } }, dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.cancel)) } })
    }
}
