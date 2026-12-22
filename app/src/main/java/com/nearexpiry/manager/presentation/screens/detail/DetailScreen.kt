package com.nearexpiry.manager.presentation.screens.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.nearexpiry.manager.R
import com.nearexpiry.manager.presentation.components.Code39Barcode
import com.nearexpiry.manager.presentation.components.ExpiryDateField
import com.nearexpiry.manager.presentation.components.UnitTypeSelector
import com.nearexpiry.manager.presentation.screens.detail.viewmodel.DetailViewModel
import com.nearexpiry.manager.presentation.theme.CyanAccent
import com.nearexpiry.manager.presentation.theme.ErrorRed
import com.nearexpiry.manager.presentation.theme.GreenAccent
import com.nearexpiry.manager.presentation.theme.OrangeAccent
import com.nearexpiry.manager.presentation.theme.YellowAccent
import com.nearexpiry.manager.utils.ExpiryDateUtils
import com.nearexpiry.manager.utils.DamageProjectClassifier
import com.nearexpiry.manager.utils.LanguageManager
import com.nearexpiry.manager.utils.QuantityFormatter
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    navController: NavController,
    itemId: Long,
    viewModel: DetailViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showDeleteDialog by remember { mutableStateOf(false) }
    var editingQuantity by remember { mutableStateOf(false) }
    var editingExpiry by remember { mutableStateOf(false) }
    var editingUnit by remember { mutableStateOf(false) }
    var showQuickActions by remember { mutableStateOf(false) }

    LaunchedEffect(itemId) {
        viewModel.loadItem(itemId)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.item_details)) },
                actions = {
                    IconButton(onClick = { showQuickActions = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.more_options))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Box(modifier = Modifier.fillMaxSize()) {
            if (uiState.isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (uiState.item != null) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .imePadding()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column {
                        val item = uiState.item!!
                        val isArabic = LanguageManager.isArabic()
                        val today = java.time.LocalDate.now()
                        val expiry = ExpiryDateUtils.parseOrNull(item.expiryDate)
                        val displayExpiryDate = ExpiryDateUtils.toItemDetailsDate(item.expiryDate)
                        val expiryDateLabel = ExpiryDateUtils.toDisplayLabelDate(item.expiryDate)
                        val (expiryLabel, expiryColor) = when {
                            expiry?.isBefore(today) == true -> stringResource(R.string.expired) to ErrorRed
                            expiry == today -> stringResource(R.string.expire_today) to OrangeAccent
                            expiry != null && !expiry.isAfter(today.plusDays(7)) -> stringResource(R.string.expiring_in_7_days) to OrangeAccent
                            else -> stringResource(R.string.safe_expiry) to GreenAccent
                        }
                        // Compact identity block: preserve all information while
                        // limiting the always-visible screen height.
                        val identityMeta = buildList {
                            item.itemCode?.takeIf { it.isNotBlank() }?.let {
                                add(stringResource(R.string.item_code_format, it))
                            }
                            add(
                                if (!item.unit.isNullOrBlank()) {
                                    stringResource(R.string.barcode_unit_format, item.barcode, item.unit)
                                } else {
                                    stringResource(R.string.barcode_format, item.barcode)
                                }
                            )
                            uiState.projectName.takeIf { it.isNotBlank() }?.let {
                                add(stringResource(R.string.active_project_format, it))
                            }
                        }.joinToString("  •  ")
                        uiState.srNo?.let { srNo ->
                            Text(
                                text = stringResource(R.string.sr_no_format, srNo),
                                style = MaterialTheme.typography.labelMedium,
                                color = YellowAccent
                            )
                        }
                        Text(
                            text = item.displayName,
                            style = MaterialTheme.typography.titleMedium
                        )
                        val secondaryName = if (isArabic) {
                            item.productName?.takeIf { it.isNotBlank() }
                        } else {
                            item.productNameArabic?.takeIf { it.isNotBlank() }
                        }
                        if (!secondaryName.isNullOrBlank()) {
                            Text(
                                secondaryName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = identityMeta,
                            style = MaterialTheme.typography.bodySmall,
                            color = CyanAccent,
                            maxLines = 2
                        )
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (uiState.isStockMode) {
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = stringResource(R.string.physical_qty),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = CyanAccent
                                            )
                                            Text(
                                                text = if (!item.unit.isNullOrBlank()) {
                                                    "${QuantityFormatter.format(item.quantity)} ${item.unit}"
                                                } else {
                                                    QuantityFormatter.format(item.quantity)
                                                },
                                                style = MaterialTheme.typography.headlineMedium,
                                                color = OrangeAccent
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            horizontalAlignment = Alignment.End
                                        ) {
                                            Text(
                                                text = stringResource(R.string.damage_exp_qty),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = CyanAccent
                                            )
                                            Text(
                                                text = if (!item.unit.isNullOrBlank()) {
                                                    "${QuantityFormatter.format(uiState.damageExpiryQuantity)} ${item.unit}"
                                                } else {
                                                    QuantityFormatter.format(uiState.damageExpiryQuantity)
                                                },
                                                style = MaterialTheme.typography.headlineMedium,
                                                color = OrangeAccent
                                            )
                                        }
                                    }
                                    HorizontalDivider(color = CyanAccent.copy(alpha = 0.35f))
                                    val totalQuantity = item.quantity + uiState.damageExpiryQuantity
                                    Text(
                                        text = if (!item.unit.isNullOrBlank()) {
                                            stringResource(
                                                R.string.total_qty_unit_format,
                                                QuantityFormatter.format(totalQuantity),
                                                item.unit
                                            )
                                        } else {
                                            stringResource(
                                                R.string.total_qty_format,
                                                QuantityFormatter.format(totalQuantity)
                                            )
                                        },
                                        style = MaterialTheme.typography.titleLarge,
                                        color = OrangeAccent
                                    )
                                } else if (DamageProjectClassifier.isDamageProject(uiState.projectName)) {
                                    Text(stringResource(R.string.item_quantity), style = MaterialTheme.typography.labelLarge, color = CyanAccent)
                                    Text(
                                        text = if (!item.unit.isNullOrBlank()) "${QuantityFormatter.format(item.quantity)} ${item.unit}" else QuantityFormatter.format(item.quantity),
                                        style = MaterialTheme.typography.headlineMedium,
                                        color = OrangeAccent
                                    )
                                    HorizontalDivider(color = CyanAccent.copy(alpha = 0.35f))
                                    Text(
                                        text = stringResource(
                                            R.string.damage_type_reason_format,
                                            if (item.damageReason.equals("Expiry", ignoreCase = true)) stringResource(R.string.expiry_item) else stringResource(R.string.damage_reason_damage),
                                            item.damageReason ?: stringResource(R.string.damage_reason_damage)
                                        ),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (item.damageReason.equals("Expiry", ignoreCase = true)) ErrorRed else OrangeAccent
                                    )
                                    if (item.damageReason.equals("Expiry", ignoreCase = true)) {
                                        Text(stringResource(R.string.item_expiry_date) + ": " + expiryDateLabel, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                    }
                                } else {
                                    Text(
                                        text = stringResource(R.string.item_quantity),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = CyanAccent
                                    )
                                    Text(
                                        text = if (!item.unit.isNullOrBlank()) {
                                            "${QuantityFormatter.format(item.quantity)} ${item.unit}"
                                        } else {
                                            QuantityFormatter.format(item.quantity)
                                        },
                                        style = MaterialTheme.typography.headlineMedium,
                                        color = OrangeAccent
                                    )
                                    HorizontalDivider(color = CyanAccent.copy(alpha = 0.35f))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(0.85f)) {
                                            Text(
                                                text = stringResource(R.string.item_expiry_date),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = CyanAccent
                                            )
                                            Text(
                                                text = expiryDateLabel,
                                                style = MaterialTheme.typography.titleLarge,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                        Code39Barcode(
                                            value = displayExpiryDate,
                                            modifier = Modifier.weight(1.15f),
                                            narrowWidthDp = 1.35f,
                                            heightDp = 52f,
                                            showText = false
                                        )
                                    }
                                }
                            }
                        }
                        if (!uiState.isStockMode && !DamageProjectClassifier.isDamageProject(uiState.projectName)) {
                            Surface(
                                color = expiryColor.copy(alpha = 0.15f),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.padding(top = 8.dp)
                            ) {
                                Text(
                                    text = expiryLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = expiryColor,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                    // Keep the item-code barcode immediately available for
                    // scanner-to-PC workflows, as requested.
                    val loadedItem = uiState.item!!
                    val scanValue = loadedItem.itemCode?.takeIf { it.isNotBlank() } ?: loadedItem.barcode
                    Column {
                        Text(
                            text = stringResource(R.string.item_code_barcode_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Code39Barcode(
                            value = scanValue,
                            modifier = Modifier.fillMaxWidth(),
                            onSwipeLeft = { viewModel.goToNext() },
                            onSwipeRight = { viewModel.goToPrevious() }
                        )
                    }
                    if (editingExpiry && !uiState.isStockMode) {
                        ExpiryDateField(
                            value = uiState.expiryDate,
                            onValueChange = viewModel::updateExpiryDate,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.isSaving
                        )
                    }
                    if (editingQuantity) {
                        OutlinedTextField(
                            value = uiState.quantityText,
                            onValueChange = viewModel::updateQuantity,
                            label = { Text(stringResource(R.string.quantity_label)) },
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError = uiState.quantityError != null,
                            supportingText = { uiState.quantityError?.let { Text(it) } },
                            enabled = !uiState.isSaving
                        )
                    }
                    if (editingUnit) {
                        UnitTypeSelector(
                            selectedUnit = uiState.unitText,
                            onUnitSelected = viewModel::updateUnit,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    val hasOpenEditor = editingQuantity || editingExpiry || editingUnit
                    if (hasOpenEditor) {
                        val requiresExpiry = !uiState.isStockMode &&
                            (uiState.item?.damageReason.isNullOrBlank() || uiState.item?.damageReason.equals("Expiry", ignoreCase = true))
                        Button(
                            onClick = { viewModel.saveChanges() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.isSaving && uiState.quantityError == null && (!requiresExpiry || uiState.expiryDate.isNotBlank())
                        ) {
                            if (uiState.isSaving) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Text(stringResource(R.string.save_changes))
                        }
                    }
                }
            }
        }
    }

    if (showQuickActions) {
        ModalBottomSheet(onDismissRequest = { showQuickActions = false }) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.quick_actions),
                    style = MaterialTheme.typography.titleLarge
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.edit_quantity)) },
                    supportingContent = { Text(stringResource(R.string.update_current_item_quantity)) },
                    modifier = Modifier.clickable {
                        editingQuantity = true
                        showQuickActions = false
                    }
                )
                if (!uiState.isStockMode) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.change_expiry)) },
                        supportingContent = { Text(stringResource(R.string.update_expiry_date)) },
                        modifier = Modifier.clickable {
                            editingExpiry = true
                            showQuickActions = false
                        }
                    )
                }
                ListItem(
                    headlineContent = { Text(stringResource(R.string.edit_uom_unit_type)) },
                    supportingContent = { Text(stringResource(R.string.choose_supported_uom)) },
                    modifier = Modifier.clickable {
                        editingUnit = true
                        showQuickActions = false
                    }
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.move_to_project)) },
                    supportingContent = { Text(stringResource(R.string.move_to_project_description)) },
                    modifier = Modifier.clickable {
                        viewModel.requestMove()
                        showQuickActions = false
                    }
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.delete), color = ErrorRed) },
                    supportingContent = { Text(stringResource(R.string.remove_item_permanently)) },
                    modifier = Modifier.clickable {
                        showDeleteDialog = true
                        showQuickActions = false
                    }
                )
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (uiState.showMoveDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissMoveDialog,
            title = { Text(stringResource(R.string.move_to_project_title)) },
            text = {
                if (uiState.otherProjects.isEmpty()) {
                    Text(stringResource(R.string.move_project_create_first))
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.move_project_choose_destination))
                        uiState.otherProjects.forEach { project ->
                            TextButton(onClick = { viewModel.moveItem(project.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(project.name, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = viewModel::dismissMoveDialog) { Text(stringResource(R.string.cancel)) } }
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.delete_item)) },
            text = { Text(stringResource(R.string.delete_item_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteItem()
                        showDeleteDialog = false
                    }
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (uiState.error != null) {
        LaunchedEffect(uiState.error) {
            scope.launch {
                snackbarHostState.showSnackbar(uiState.error!!)
                viewModel.clearError()
            }
        }
    }

    if (uiState.navigateBack) {
        LaunchedEffect(Unit) {
            navController.popBackStack()
        }
    }
}
