package com.nearexpiry.manager.presentation.screens.scan.viewmodel

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nearexpiry.manager.data.local.entity.ExpiryItemEntity
import com.nearexpiry.manager.data.local.entity.toEntity
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.domain.model.ProductInfo
import com.nearexpiry.manager.domain.repository.ExpiryRepository
import com.nearexpiry.manager.domain.repository.ProductCatalogRepository
import com.nearexpiry.manager.presentation.components.EditableUnitTypes
import com.nearexpiry.manager.utils.EmbeddedBarcode
import com.nearexpiry.manager.utils.PreferencesManager
import com.nearexpiry.manager.utils.SoundManager
import com.nearexpiry.manager.utils.StockProjectClassifier
import com.nearexpiry.manager.utils.normalizeAsciiDigits
import com.nearexpiry.manager.utils.DamageProjectClassifier
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject

/** Tracks the user-initiated "Search Online" flow for unmatched barcodes. */
enum class OnlineLookupState { IDLE, LOADING, FOUND, NOT_FOUND }

@HiltViewModel
class ScanViewModel @Inject constructor(
    private val repository: ExpiryRepository,
    private val productCatalogRepository: ProductCatalogRepository,
    private val projectRepository: com.nearexpiry.manager.domain.repository.ProjectRepository,
    private val preferencesManager: PreferencesManager,
    private val activeProjectManager: com.nearexpiry.manager.utils.ActiveProjectManager,
    private val recheckCodeStore: com.nearexpiry.manager.utils.RecheckCodeStore,
    private val soundManager: SoundManager,
    @ApplicationContext private val context: Context
) : ViewModel() {

    data class ScanUiState(
        val recentScans: List<ExpiryItem> = emptyList(),
        /** Stock-only: entered Physical Qty plus matching Recheck Damage/Exp Qty. */
        val stockTotalQuantityByItem: Map<Long, Double> = emptyMap(),
        val activeProjectName: String = "",
        /** True when the active project is a permanent Stock / inventory check. */
        val isStockMode: Boolean = false,
        val isDamageMode: Boolean = false,
        /** Last item successfully created or quantity-updated from this screen. */
        val lastSavedItem: ExpiryItem? = null,
        /** Keeps the green scan confirmation visible for two seconds. */
        val showScanConfirmation: Boolean = false,
        val scannerInactive: Boolean = false,
        /** Barcode shown on the camera overlay immediately after detection. */
        val detectedBarcode: String = "",
        val showExpiryDialog: Boolean = false,
        val showQuantityDialog: Boolean = false,
        val showDuplicateDialog: Boolean = false,
        val showDamageDuplicateDialog: Boolean = false,
        /** Shows the "item already exists" chooser (all existing entries for the item). */
        val showExistingItemDialog: Boolean = false,
        /** Existing entries for the just-scanned item in this project (all expiry dates). */
        val existingEntries: List<com.nearexpiry.manager.domain.model.ExpiryItem> = emptyList(),
        /** When adding/replacing qty on a chosen existing entry, the entry's id. */
        val existingTargetId: Long = 0,
        /** Shows a quantity prompt for add/replace on an existing entry. */
        val showExistingQtyDialog: Boolean = false,
        /** True = add to existing qty; false = replace. */
        val existingQtyAddMode: Boolean = true,
        val pendingBarcode: String = "",
        val pendingExpiryDate: String = "",
        /** Pre-fill date for the expiry picker: last-picked date earlier today, else "" (today). */
        val initialExpiryDate: String = "",
        val pendingProductName: String? = null,
        val pendingProductNameArabic: String? = null,
        val pendingUnit: String? = null,
        val pendingItemCode: String? = null,
        /** For "22" embedded barcodes: the quantity parsed from the barcode, so
         *  the quantity dialog is skipped and only expiry is asked. Null otherwise. */
        val pendingEmbeddedQty: Double? = null,
        val pendingQuantity: Double = 0.0,
        val pendingDamageReason: String? = null,
        val pendingCartonNumber: String = "",
        val showDamageChoiceDialog: Boolean = false,
        val showCartonNumberDialog: Boolean = false,
        // Online fallback lookup (Open Food Facts), for barcodes not in the
        // bundled catalog or saved custom products.
        val onlineLookupState: OnlineLookupState = OnlineLookupState.IDLE,
        val onlineProductName: String? = null,
        val onlineProductNameArabic: String? = null,
        // ── Catalog name-search (manual entry by product name) ──────────────
        val showCatalogSearch: Boolean = false,
        val catalogSearchQuery: String = "",
        val catalogSearchResults: List<com.nearexpiry.manager.domain.model.ProductInfo> = emptyList(),
        val duplicateExistingQty: Double = 0.0,
        val duplicateNewQty: Double = 0.0,
        val duplicateItemId: Long = 0,
        // Edit dialog state
        val showEditDialog: Boolean = false,
        val editItemId: Long = 0,
        val editBarcode: String = "",
        val editProductName: String? = null,
        val editProductNameArabic: String? = null,
        val editExpiryDate: String = "",
        val editQuantity: Double = 1.0,
        /** Editable UOM / Unit Type for the selected recent-scan item. */
        val editUnit: String = "",
        val editUnitModified: Boolean = false,
        /** Damage rows have no expiry date; keep their edit dialog saveable. */
        val editIsDamageItem: Boolean = false,
        // Delete confirm dialog state
        val showDeleteConfirmDialog: Boolean = false,
        val deleteItemId: Long = 0,
        // Manual barcode entry mode
        val showManualMode: Boolean = false,
        /** Camera torch: the user's current choice; physically on only while
         *  the camera is actively scanning. Remembered like scan mode: two
         *  consecutive camera scans with the same state make it the default. */
        val torchEnabled: Boolean = false,
        /** Transient scan error displayed as a short popup. */
        val scanError: String? = null,
        /** Lets the same error text be displayed again on consecutive rejected scans. */
        val scanErrorId: Long = 0L
    )

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    private var scanTimeoutJob = viewModelScope.launch { }
    private var loadRecentScansJob: kotlinx.coroutines.Job? = null
    private var scanErrorSequence = 0L

    /** True while the current entry flow was started from manual entry
     *  (typed barcode or name search); false = camera scan. */
    private var currentEntryManual = false

    /** Records one completed entry for the sticky-mode preference: two
     *  consecutive uses of the same mode make it the Scan screen's default. */
    private fun recordModeUse() {
        val mode = if (currentEntryManual) "manual" else "camera"
        val torchOn = _uiState.value.torchEnabled
        val cameraEntry = !currentEntryManual
        viewModelScope.launch {
            preferencesManager.recordScanModeUse(mode)
            // Torch memory counts only for camera scans (flash is camera-only).
            if (cameraEntry) preferencesManager.recordTorchUse(torchOn)
        }
    }

    /** Flashlight button: flips the torch for this and future camera sessions. */
    fun toggleTorch() {
        _uiState.update { it.copy(torchEnabled = !it.torchEnabled) }
    }

    init {
        // Sticky scan mode: open directly in manual mode if the user's last
        // two completed entries were manual.
        viewModelScope.launch {
            if (preferencesManager.getScanModeDefault() == "manual") {
                _uiState.update { it.copy(showManualMode = true, scannerInactive = true) }
            }
            val torch = preferencesManager.getTorchDefault()
            if (torch) _uiState.update { it.copy(torchEnabled = true) }
        }
        loadRecentScans()
        startInactivityTimer()
        refreshInitialExpiry()
        // Reload the recent-scans list whenever the user switches projects.
        viewModelScope.launch {
            activeProjectManager.activeProjectIdFlow.collect { id ->
                loadRecentScans()
                val project = projectRepository.getProjectById(id)
                val damage = DamageProjectClassifier.isDamageProject(project?.name)
                _uiState.update {
                    it.copy(
                        activeProjectName = project?.name ?: "",
                        isStockMode = !damage && StockProjectClassifier.isStockProject(project?.isStockMode == true, project?.name),
                        isDamageMode = damage
                    )
                }
            }
        }
    }

    fun startScanner() {
        _uiState.update { it.copy(scannerInactive = false) }
        startInactivityTimer()
    }

    fun stopScanner() {
        scanTimeoutJob.cancel()
    }

    private fun startInactivityTimer() {
        scanTimeoutJob.cancel()
        scanTimeoutJob = viewModelScope.launch {
            delay(10000)
            _uiState.update { it.copy(scannerInactive = true) }
        }
    }

    fun restartScanner() {
        _uiState.update { it.copy(scannerInactive = false) }
        startInactivityTimer()
    }

    // ── Manual barcode entry mode ─────────────────────────────────────────────

    fun enterManualMode() {
        stopScanner()
        _uiState.update { it.copy(showManualMode = true, scannerInactive = true) }
    }

    fun exitManualMode() {
        _uiState.update { it.copy(showManualMode = false) }
        restartScanner()
    }

    /** Called when the user submits a manually typed barcode. */
    fun onManualBarcodeEntered(barcode: String) {
        val trimmed = barcode.trim()
        if (trimmed.isEmpty()) return
        // Clear manual mode AND scannerInactive so onBarcodeScanned's guard
        // doesn't block us (manual mode sets scannerInactive = true).
        currentEntryManual = true
        _uiState.update { it.copy(showManualMode = false, scannerInactive = false) }
        onBarcodeScanned(trimmed, fromManual = true)
    }

    // ── Catalog name-search (manual entry by product name) ──────────────────

    fun openCatalogSearch() {
        _uiState.update {
            it.copy(showCatalogSearch = true, catalogSearchQuery = "", catalogSearchResults = emptyList())
        }
    }

    fun dismissCatalogSearch() {
        _uiState.update { it.copy(showCatalogSearch = false) }
    }

    fun onCatalogSearchQueryChange(query: String) {
        _uiState.update { it.copy(catalogSearchQuery = query) }
        viewModelScope.launch {
            // Ignore stale results if the query changed while searching.
            val results = if (query.trim().length < 2) emptyList()
                          else productCatalogRepository.searchCatalog(query)
            if (_uiState.value.catalogSearchQuery == query) {
                _uiState.update { it.copy(catalogSearchResults = results) }
            }
        }
    }

    /** User picked a product from the name-search; proceed as if it was scanned. */
    fun onCatalogProductSelected(product: com.nearexpiry.manager.domain.model.ProductInfo) {
        currentEntryManual = true
        stopScanner()
        _uiState.update {
            it.copy(
                showCatalogSearch = false,
                showManualMode = false,
                detectedBarcode = product.barcode,
                scannerInactive = true,
                pendingBarcode = product.barcode,
                pendingProductName = product.name,
                pendingProductNameArabic = product.nameArabic,
                pendingUnit = product.unit,
                pendingItemCode = product.itemCode,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null,
                showExpiryDialog = false
            )
        }
        viewModelScope.launch {
            if (!passesStockRecheckGate(product)) return@launch
            val projectId = activeProjectManager.getActiveProjectId()
            val existing = repository.findAllForItem(projectId, product.itemCode, product.barcode)
            if (_uiState.value.isDamageMode) {
                requestDamageQuantity()
            } else if (existing.isNotEmpty()) {
                soundManager.playDoubleBeep()
                vibrateDouble()
                _uiState.update { it.copy(existingEntries = existing, showExistingItemDialog = true) }
            } else {
                requestEntryForActiveProject()
            }
        }
    }

    // ── Scan flow ────────────────────────────────────────────────────────────

    fun onBarcodeScanned(barcode: String, fromManual: Boolean = false) {
        if (_uiState.value.scannerInactive && !fromManual) return
        if (_uiState.value.pendingBarcode.isNotEmpty()) return  // already processing one
        currentEntryManual = fromManual
        stopScanner()

        // ── "20"–"29" embedded barcode → parse item code + qty digits ─────
        val embedded = EmbeddedBarcode.parse(barcode)
        if (embedded != null) {
            handleEmbeddedBarcode(embedded)
            return
        }

        // ── Resolve catalog + check for existing entries before asking expiry ─
        _uiState.update {
            it.copy(
                detectedBarcode  = barcode,
                scannerInactive  = true,
                pendingBarcode   = barcode,
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null
            )
        }

        viewModelScope.launch {
            val product = productCatalogRepository.lookup(barcode)
            if (_uiState.value.pendingBarcode != barcode) return@launch
            if (product == null) {
                rejectBarcodeNotFound()
                return@launch
            }

            // A Recheck file is deliberately separate from the Catalog File.
            // First confirm the product exists in the global catalog; then, and
            // only for Stock/Recheck projects, decide whether it needs a qty check.
            if (!passesStockRecheckGate(product)) return@launch

            // Valid catalog code: success feedback is deliberately delayed until
            // after validation so unknown codes get only the distinct error tone.
            soundManager.playSingleBeep()
            vibrateSingle()
            _uiState.update {
                it.copy(
                    pendingProductName = product.name,
                    pendingProductNameArabic = product.nameArabic,
                    pendingUnit = product.unit,
                    pendingItemCode = product.itemCode
                )
            }
            // Same item already in this project? (by item code, else barcode)
            val projectId = activeProjectManager.getActiveProjectId()
            val existing = repository.findAllForItem(projectId, product.itemCode, barcode)
            if (_uiState.value.isDamageMode) {
                requestDamageQuantity()
            } else if (existing.isNotEmpty()) {
                // Existing Stock/Recheck inventory must be confirmed explicitly:
                // the user can add to or replace its current quantity.
                soundManager.playDoubleBeep()
                vibrateDouble()
                _uiState.update { it.copy(existingEntries = existing, showExistingItemDialog = true) }
            } else if (_uiState.value.isStockMode) {
                requestStockQuantity()
            } else {
                requestExpiryDate()
            }
        }
    }

    /**
     * Handles a parsed "20"–"29" embedded barcode: looks the item code up in
     * the catalog (same as a normal scan). If found, resolves quantity using
     * the catalog unit (XX.YYY for KGS/KG; whole number for PCS and other
     * non-weight units). If quantity is 00000 (0), leaves [pendingEmbeddedQty]
     * null so the user is prompted to enter quantity manually.
     */
    private fun handleEmbeddedBarcode(parsed: EmbeddedBarcode.Parsed) {
        // Reserve pendingBarcode synchronously before launching the lookup so
        // rapid follow-up frames cannot race past the guard in onBarcodeScanned.
        _uiState.update {
            it.copy(
                detectedBarcode = parsed.itemCode,
                scannerInactive = true,
                pendingBarcode = parsed.itemCode,
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null
            )
        }
        viewModelScope.launch {
            val product = productCatalogRepository.lookup(parsed.itemCode)
            if (_uiState.value.pendingBarcode != parsed.itemCode) return@launch
            if (product == null) {
                rejectBarcodeNotFound()
                return@launch
            }
            // Embedded barcode item code is present in the catalog.
            if (!passesStockRecheckGate(product)) return@launch
            // 00000 leaves pendingEmbeddedQty null so quantity is entered manually.
            val resolvedQty = EmbeddedBarcode.resolveQuantity(parsed.rawQtyDigits, product.unit)
                .takeIf { it > 0.0 }
            soundManager.playSingleBeep()
            vibrateSingle()
            _uiState.update {
                it.copy(
                    pendingProductName = product.name,
                    pendingProductNameArabic = product.nameArabic,
                    pendingUnit = product.unit,
                    pendingItemCode = product.itemCode ?: parsed.itemCode,
                    pendingEmbeddedQty = resolvedQty
                )
            }
            // Same item already in this project? Show existing-entry chooser.
            val projectId = activeProjectManager.getActiveProjectId()
            val existing = repository.findAllForItem(
                projectId, product.itemCode ?: parsed.itemCode, parsed.itemCode
            )
            if (_uiState.value.isDamageMode) {
                requestDamageQuantity()
            } else if (existing.isNotEmpty()) {
                // Existing Stock/Recheck inventory must be confirmed explicitly:
                // the user can add to or replace its current quantity.
                soundManager.playDoubleBeep()
                vibrateDouble()
                _uiState.update { it.copy(existingEntries = existing, showExistingItemDialog = true) }
            } else if (_uiState.value.isStockMode) {
                requestStockQuantity()
            } else {
                requestExpiryDate()
            }
        }
    }

    // ── Existing-item chooser actions ──────────────────────────────────────

    /** User chose "add another expiry date" → proceed to the normal expiry flow. */
    fun existingAddNewDate() {
        _uiState.update { it.copy(showExistingItemDialog = false, showExpiryDialog = false) }
        requestExpiryDate()
    }

    /**
     * User chose Add or Replace quantity on an existing entry [entryId].
     * For embedded "22" barcodes the quantity is known, so apply immediately;
     * otherwise prompt for the quantity to add/replace.
     */
    fun existingChooseQtyAction(entryId: Long, addMode: Boolean) {
        val embeddedQty = _uiState.value.pendingEmbeddedQty
        if (embeddedQty != null) {
            applyExistingQty(entryId, addMode, embeddedQty)
        } else {
            _uiState.update {
                it.copy(
                    showExistingItemDialog = false,
                    showExistingQtyDialog = true,
                    existingTargetId = entryId,
                    existingQtyAddMode = addMode
                )
            }
        }
    }

    /** Confirms the typed quantity for the add/replace on the chosen entry. */
    fun onExistingQtyConfirmed(quantity: Double) {
        val state = _uiState.value
        applyExistingQty(state.existingTargetId, state.existingQtyAddMode, quantity)
    }

    private fun applyExistingQty(entryId: Long, addMode: Boolean, quantity: Double) {
        viewModelScope.launch {
            val existing = repository.getItemById(entryId) ?: return@launch
            val newQty = if (addMode) existing.quantity + quantity else quantity
            val updated = existing.copy(quantity = newQty, updatedAt = System.currentTimeMillis())
            repository.updateItem(updated.toEntity())
            projectRepository.activateStockModeIfEligible(existing.projectId)
            recordModeUse()
            loadRecentScans()
            resetAfterScan()
            showSavedConfirmation(updated)
        }
    }

    /** Clears all pending scan state and resumes scanning. */
    private fun resetAfterScan() {
        _uiState.update {
            it.copy(
                showExistingItemDialog = false,
                showExistingQtyDialog = false,
                showExpiryDialog = false,
                showQuantityDialog = false,
                showDuplicateDialog = false,
                showDamageChoiceDialog = false,
                showCartonNumberDialog = false,
                showDamageDuplicateDialog = false,
                existingEntries = emptyList(),
                existingTargetId = 0,
                pendingBarcode = "",
                pendingExpiryDate = "",
                pendingQuantity = 0.0,
                pendingDamageReason = null,
                pendingCartonNumber = "",
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                detectedBarcode = "",
                scannerInactive = false
            )
        }
        startInactivityTimer()
    }

    fun dismissExistingItemDialog() = resetAfterScan()
    fun dismissExistingQtyDialog() = resetAfterScan()

    /**
     * Triggers a one-shot online lookup (Open Food Facts) for the currently
     * pending barcode. Only meaningful when the local catalog/custom-products
     * lookup didn't resolve a name (pendingProductName/Arabic are both null).
     */
    fun searchOnline() {
        val barcode = _uiState.value.pendingBarcode
        if (barcode.isEmpty()) return
        _uiState.update { it.copy(onlineLookupState = OnlineLookupState.LOADING) }
        viewModelScope.launch {
            val result = productCatalogRepository.lookupOnline(barcode)
            // Bail out if the user moved on to a different scan in the meantime.
            if (_uiState.value.pendingBarcode != barcode) return@launch
            if (result != null && (result.name != null || result.nameArabic != null)) {
                _uiState.update {
                    it.copy(
                        onlineLookupState = OnlineLookupState.FOUND,
                        onlineProductName = result.name,
                        onlineProductNameArabic = result.nameArabic
                    )
                }
            } else {
                _uiState.update { it.copy(onlineLookupState = OnlineLookupState.NOT_FOUND) }
            }
        }
    }

    /**
     * Applies the result of [searchOnline] to the item currently being
     * scanned. If [saveForFutureScans] is true, also stores it in the
     * custom-products table so the next scan of this barcode resolves
     * offline without another network call.
     */
    fun useOnlineResult(saveForFutureScans: Boolean) {
        val state = _uiState.value
        val name = state.onlineProductName
        val nameAr = state.onlineProductNameArabic
        if (name == null && nameAr == null) return

        _uiState.update {
            it.copy(
                pendingProductName = name,
                pendingProductNameArabic = nameAr,
                onlineLookupState = OnlineLookupState.IDLE
            )
        }

        if (saveForFutureScans && state.pendingBarcode.isNotEmpty()) {
            viewModelScope.launch {
                productCatalogRepository.saveCustomProduct(
                    ProductInfo(
                        barcode = state.pendingBarcode,
                        name = name,
                        nameArabic = nameAr,
                        unit = state.pendingUnit,
                        itemCode = state.pendingItemCode
                    )
                )
            }
        }
    }

    /**
     * Applies a selected or automatically remembered expiry date and continues
     * directly to quantity entry (or saving embedded-weight items).
     */
    private fun applyExpiryDate(formatted: String) {
        val embeddedQty = _uiState.value.pendingEmbeddedQty
        if (embeddedQty != null) {
            _uiState.update {
                it.copy(pendingExpiryDate = formatted, initialExpiryDate = formatted, showExpiryDialog = false)
            }
            onQuantityConfirmed(embeddedQty)
            return
        }
        _uiState.update {
            it.copy(
                pendingExpiryDate = formatted,
                initialExpiryDate = formatted,
                showExpiryDialog = false,
                showQuantityDialog = true
            )
        }
    }

    /** Opens the expiry picker for every non-stock item. */
    private fun requestEntryForActiveProject() {
        when {
            _uiState.value.isStockMode -> requestStockQuantity()
            _uiState.value.isDamageMode -> requestDamageQuantity()
            else -> requestExpiryDate()
        }
    }

    private fun requestDamageQuantity() {
        val embeddedQty = _uiState.value.pendingEmbeddedQty
        if (embeddedQty != null) onQuantityConfirmed(embeddedQty)
        else _uiState.update { it.copy(showQuantityDialog = true) }
    }

    fun chooseDamageExpiry() {
        _uiState.update { it.copy(showDamageChoiceDialog = false, pendingDamageReason = "Expiry") }
        requestExpiryDate()
    }

    fun chooseDamageReason(reason: String) {
        _uiState.update { it.copy(showDamageChoiceDialog = false, pendingDamageReason = reason, pendingExpiryDate = "") }
        requestCartonNumber()
    }

    private fun requestCartonNumber() {
        _uiState.update { it.copy(showCartonNumberDialog = true, pendingCartonNumber = "") }
    }

    fun onCartonNumberConfirmed(carton: String) {
        val clean = carton.trim().normalizeAsciiDigits()
        if (clean.isEmpty() || !clean.all { it in '0'..'9' }) return
        _uiState.update { it.copy(showCartonNumberDialog = false, pendingCartonNumber = clean) }
        viewModelScope.launch { saveDamageEntry(clean) }
    }

    private suspend fun saveDamageEntry(carton: String) {
        val state = _uiState.value
        val projectId = activeProjectManager.getActiveProjectId()
        val sameCarton = repository.findAllForItem(projectId, state.pendingItemCode, state.pendingBarcode)
            .firstOrNull { it.cartonNumber == carton }
        if (sameCarton != null) {
            soundManager.playDoubleBeep()
            vibrateDouble()
            _uiState.update { it.copy(duplicateExistingQty = sameCarton.quantity, duplicateNewQty = state.pendingQuantity, duplicateItemId = sameCarton.id, showDamageDuplicateDialog = true) }
            return
        }
        insertDamageEntry(state, carton, state.pendingQuantity)
    }

    private suspend fun insertDamageEntry(state: ScanUiState, carton: String, quantity: Double) {
        val insertedId = repository.insertItem(ExpiryItemEntity(
            barcode = state.pendingBarcode,
            expiryDate = state.pendingExpiryDate,
            quantity = quantity,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            productName = state.pendingProductName,
            productNameArabic = state.pendingProductNameArabic,
            unit = state.pendingUnit,
            itemCode = state.pendingItemCode,
            projectId = activeProjectManager.getActiveProjectId(),
            damageReason = state.pendingDamageReason,
            cartonNumber = carton
        ))
        val saved = repository.getItemById(insertedId)
        recordModeUse()
        loadRecentScans()
        resetAfterScan()
        saved?.let(::showSavedConfirmation)
    }

    fun resolveDamageDuplicate(addQuantity: Boolean) {
        viewModelScope.launch {
            val state = _uiState.value
            val existing = repository.getItemById(state.duplicateItemId) ?: return@launch
            if (addQuantity) {
                repository.updateItem(existing.copy(quantity = existing.quantity + state.duplicateNewQty, updatedAt = System.currentTimeMillis()).toEntity())
                val saved = repository.getItemById(existing.id)
                recordModeUse()
                loadRecentScans()
                resetAfterScan()
                saved?.let(::showSavedConfirmation)
            } else {
                _uiState.update { it.copy(showDamageDuplicateDialog = false) }
                insertDamageEntry(state, state.pendingCartonNumber, state.pendingQuantity)
            }
        }
    }

    /** Stock entries never show an expiry picker; all stock rows use this hidden stable marker. */
    private fun requestStockQuantity() {
        val embeddedQty = _uiState.value.pendingEmbeddedQty
        _uiState.update {
            it.copy(
                pendingExpiryDate = STOCK_EXPIRY_SENTINEL,
                showExpiryDialog = false,
                showQuantityDialog = embeddedQty == null
            )
        }
        if (embeddedQty != null) onQuantityConfirmed(embeddedQty)
    }

    private fun requestExpiryDate() {
        viewModelScope.launch {
            val todayIso = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
            val remembered = if (_uiState.value.isDamageMode) {
                ""
            } else {
                preferencesManager.getLastExpiryForToday(todayIso) ?: ""
            }
            _uiState.update { it.copy(initialExpiryDate = remembered, showExpiryDialog = true) }
        }
    }

    /**
     * Loads the expiry date to pre-fill the picker with: the last date picked
     * earlier *today*, or "" (meaning default to today) on the first scan of a
     * new day. Call right before showing the expiry dialog.
     */
    private fun refreshInitialExpiry() {
        viewModelScope.launch {
            val todayIso = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
            val remembered = if (_uiState.value.isDamageMode) {
                ""
            } else {
                preferencesManager.getLastExpiryForToday(todayIso) ?: ""
            }
            _uiState.update { it.copy(initialExpiryDate = remembered) }
        }
    }

    fun onExpiryDateSelected(date: LocalDate) {
        val formatted = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        viewModelScope.launch {
            if (_uiState.value.isDamageMode) {
                _uiState.update { it.copy(pendingExpiryDate = formatted, pendingDamageReason = "Expiry", showExpiryDialog = false) }
                requestCartonNumber()
            } else {
                val todayIso = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
                preferencesManager.setLastExpiry(formatted, todayIso)
                applyExpiryDate(formatted)
            }
        }
    }

    fun clearScanError(expectedErrorId: Long? = null) {
        _uiState.update { state ->
            if (expectedErrorId == null || state.scanErrorId == expectedErrorId) {
                state.copy(scanError = null)
            } else {
                state
            }
        }
    }

    fun dismissDialog() {
        _uiState.update {
            it.copy(
                showExpiryDialog    = false,
                showQuantityDialog  = false,
                showDuplicateDialog = false,
                showDamageChoiceDialog = false,
                showCartonNumberDialog = false,
                showDamageDuplicateDialog = false,
                showManualMode      = false,
                pendingBarcode      = "",
                pendingExpiryDate   = "",
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null,
                detectedBarcode     = "",
                scannerInactive     = false
            )
        }
        startInactivityTimer()
    }

    fun dismissQuantityDialog() {
        _uiState.update {
            it.copy(
                showQuantityDialog = false,
                showManualMode     = false,
                pendingBarcode     = "",
                pendingExpiryDate  = "",
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null,
                detectedBarcode    = "",
                scannerInactive    = false
            )
        }
        startInactivityTimer()
    }

    fun dismissDuplicateDialog() {
        _uiState.update {
            it.copy(
                showDuplicateDialog = false,
                showManualMode      = false,
                pendingBarcode      = "",
                pendingExpiryDate   = "",
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null,
                detectedBarcode     = "",
                scannerInactive     = false
            )
        }
        startInactivityTimer()
    }

    fun onQuantityConfirmed(quantity: Double) {
        viewModelScope.launch {
            val currentState = _uiState.value
            if (currentState.isDamageMode) {
                _uiState.update { it.copy(pendingQuantity = quantity, showQuantityDialog = false, showDamageChoiceDialog = true) }
                return@launch
            }
            val barcode = currentState.pendingBarcode
            val expiry  = currentState.pendingExpiryDate
            val projectId = activeProjectManager.getActiveProjectId()
            // Duplicate identity: POS/item code (if any) else barcode, AND unit AND expiry.
            val existing = repository.findDuplicate(
                projectId, currentState.pendingItemCode, barcode, expiry, currentState.pendingUnit
            )
            if (existing != null && currentState.isStockMode) {
                // Stock checks have one running inventory line per POS/barcode.
                // Add the just-confirmed quantity with no expiry or duplicate dialog.
                val updatedItem = existing.copy(
                    quantity = existing.quantity + quantity,
                    updatedAt = System.currentTimeMillis(),
                    productName = existing.productName ?: currentState.pendingProductName,
                    productNameArabic = existing.productNameArabic ?: currentState.pendingProductNameArabic,
                    unit = existing.unit ?: currentState.pendingUnit,
                    itemCode = existing.itemCode ?: currentState.pendingItemCode
                )
                repository.updateItem(updatedItem.toEntity())
                projectRepository.activateStockModeIfEligible(projectId)
                recordModeUse()
                loadRecentScans()
                resetAfterScan()
                showSavedConfirmation(updatedItem)
            } else if (existing != null) {
                // ── Duplicate: play extra beep + haptic (single was already played on detection)
                soundManager.playDoubleBeep()
                vibrateDouble()
                _uiState.update {
                    it.copy(
                        duplicateExistingQty = existing.quantity,
                        duplicateNewQty      = quantity,
                        duplicateItemId      = existing.id,
                        showDuplicateDialog  = true,
                        showQuantityDialog   = false
                    )
                }
            } else {
                // New item – feedback was already given on detection; just save
                val newItem = ExpiryItemEntity(
                    barcode    = barcode,
                    expiryDate = expiry,
                    quantity   = quantity,
                    createdAt  = System.currentTimeMillis(),
                    updatedAt  = System.currentTimeMillis(),
                    productName = currentState.pendingProductName,
                    productNameArabic = currentState.pendingProductNameArabic,
                    unit = currentState.pendingUnit,
                    itemCode = currentState.pendingItemCode,
                    projectId = projectId
                )
                val insertedId = repository.insertItem(newItem)
                // A Stock-named project becomes permanently stock-focused as
                // soon as its first inventory row has been saved.
                projectRepository.activateStockModeIfEligible(projectId)
                val savedItem = repository.getItemById(insertedId)
                recordModeUse()
                loadRecentScans()
                _uiState.update {
                    it.copy(
                        showQuantityDialog = false,
                        pendingBarcode     = "",
                        pendingExpiryDate  = "",
                        pendingProductName = null,
                        pendingProductNameArabic = null,
                        pendingUnit = null,
                        pendingItemCode = null,
                        pendingEmbeddedQty = null,
                        detectedBarcode    = "",
                        scannerInactive    = false
                    )
                }
                savedItem?.let(::showSavedConfirmation)
                startInactivityTimer()
            }
        }
    }

    /**
     * Resolves the duplicate dialog. [mergeMode] ADD sums the new quantity
     * onto the existing item; REPLACE overwrites it with the new quantity.
     */
    fun resolveDuplicate(mergeMode: com.nearexpiry.manager.domain.model.MergeMode) {
        viewModelScope.launch {
            val state = _uiState.value
            val existing = repository.getItemById(state.duplicateItemId) ?: return@launch
            val newQuantity = if (mergeMode == com.nearexpiry.manager.domain.model.MergeMode.ADD)
                existing.quantity + state.duplicateNewQty
            else
                state.duplicateNewQty
            val updatedItem = existing.copy(
                quantity = newQuantity,
                updatedAt = System.currentTimeMillis(),
                productName = existing.productName ?: state.pendingProductName,
                productNameArabic = existing.productNameArabic ?: state.pendingProductNameArabic,
                unit = existing.unit ?: state.pendingUnit,
                itemCode = existing.itemCode ?: state.pendingItemCode
            )
            repository.updateItem(updatedItem.toEntity())
            recordModeUse()
            loadRecentScans()
            _uiState.update {
                it.copy(
                    showDuplicateDialog = false,
                    pendingBarcode      = "",
                    pendingExpiryDate   = "",
                    pendingProductName = null,
                    pendingProductNameArabic = null,
                    pendingUnit = null,
                    pendingItemCode = null,
                    pendingEmbeddedQty = null,
                    detectedBarcode     = "",
                    scannerInactive     = false
                )
            }
            showSavedConfirmation(updatedItem)
            startInactivityTimer()
        }
    }

    // ── Edit / Delete for recent scan items ──────────────────────────────────

    fun requestEdit(item: ExpiryItem) {
        _uiState.update {
            it.copy(
                showEditDialog = true,
                editItemId = item.id,
                editBarcode = item.barcode,
                editProductName = item.productName,
                editProductNameArabic = item.productNameArabic,
                editExpiryDate = item.expiryDate,
                editQuantity = item.quantity,
                editUnit = EditableUnitTypes.normalizedOrNull(item.unit.orEmpty()) ?: item.unit ?: "PCS",
                editUnitModified = false,
                editIsDamageItem = _uiState.value.isDamageMode &&
                    !item.damageReason.equals("Expiry", ignoreCase = true)
            )
        }
    }

    fun updateEditExpiryDate(date: String) {
        _uiState.update { it.copy(editExpiryDate = date) }
    }

    fun updateEditQuantity(qty: Double) {
        _uiState.update { it.copy(editQuantity = qty) }
    }

    fun updateEditUnit(value: String) {
        EditableUnitTypes.normalizedOrNull(value)?.let { allowedUnit ->
            _uiState.update { it.copy(editUnit = allowedUnit, editUnitModified = true) }
        }
    }

    fun confirmEdit() {
        viewModelScope.launch {
            val state = _uiState.value
            val existing = repository.getItemById(state.editItemId) ?: return@launch
            val savedUnit = if (!state.editUnitModified) {
                existing.unit
            } else {
                val selectedUnit = EditableUnitTypes.normalizedOrNull(state.editUnit) ?: "PCS"
                // KG is the edit selector's legacy label; do not rewrite catalog KGS data.
                if (selectedUnit == "KG" && existing.unit.equals("KGS", ignoreCase = true)) {
                    existing.unit
                } else {
                    selectedUnit
                }
            }
            val updated = existing.copy(
                expiryDate = state.editExpiryDate,
                quantity = state.editQuantity,
                unit = savedUnit,
                updatedAt = System.currentTimeMillis()
            )
            repository.updateItem(updated.toEntity())
            loadRecentScans()
            _uiState.update { it.copy(showEditDialog = false) }
        }
    }

    fun dismissEditDialog() {
        _uiState.update { it.copy(showEditDialog = false) }
    }

    fun requestDelete(item: ExpiryItem) {
        _uiState.update {
            it.copy(showDeleteConfirmDialog = true, deleteItemId = item.id)
        }
    }

    fun confirmDelete() {
        viewModelScope.launch {
            val state = _uiState.value
            val item = repository.getItemById(state.deleteItemId) ?: return@launch
            repository.deleteItem(item)
            loadRecentScans()
            _uiState.update { it.copy(showDeleteConfirmDialog = false, deleteItemId = 0) }
        }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(showDeleteConfirmDialog = false, deleteItemId = 0) }
    }

    // ── Internal helpers ─────────────────────────────────────────────────────

    private fun showSavedConfirmation(item: ExpiryItem) {
        _uiState.update { it.copy(lastSavedItem = item, showScanConfirmation = true) }
        viewModelScope.launch {
            delay(2_000)
            _uiState.update { state ->
                if (state.lastSavedItem?.id == item.id) {
                    state.copy(showScanConfirmation = false)
                } else {
                    state
                }
            }
        }
    }

    private companion object {
        /** Internal non-expiry marker used only for quantity-only Stock entries. */
        const val STOCK_EXPIRY_SENTINEL = "9999-12-31"
    }

    /** Rejects an entry without ever reaching date or quantity entry. */
    private fun rejectScan(message: String) {
        scanErrorSequence += 1
        val resumeManualEntry = currentEntryManual
        soundManager.playWarningTripleBeep()
        _uiState.update {
            it.copy(
                scanError = message,
                scanErrorId = scanErrorSequence,
                showExpiryDialog = false,
                showQuantityDialog = false,
                showDuplicateDialog = false,
                showExistingItemDialog = false,
                showExistingQtyDialog = false,
                showDamageChoiceDialog = false,
                showCartonNumberDialog = false,
                showDamageDuplicateDialog = false,
                showCatalogSearch = false,
                existingEntries = emptyList(),
                existingTargetId = 0,
                pendingBarcode = "",
                pendingExpiryDate = "",
                pendingProductName = null,
                pendingProductNameArabic = null,
                pendingUnit = null,
                pendingItemCode = null,
                pendingEmbeddedQty = null,
                detectedBarcode = "",
                onlineLookupState = OnlineLookupState.IDLE,
                onlineProductName = null,
                onlineProductNameArabic = null,
                showManualMode = resumeManualEntry,
                scannerInactive = resumeManualEntry
            )
        }
        if (!resumeManualEntry) startInactivityTimer()
    }

    /** Unknown Catalog File input keeps the established Barcode Not Found message. */
    private fun rejectBarcodeNotFound() = rejectScan("⚠️ Barcode Not Found")

    /**
     * Applies the selected global Stock Recheck file after Catalog File
     * validation. With no workbook selected, every catalog product is treated
     * as a recheck item, so Stock Mode works without an extra file.
     */
    private suspend fun passesStockRecheckGate(product: ProductInfo): Boolean {
        if (!_uiState.value.isStockMode) return true
        if (!recheckCodeStore.hasSelectedFile()) return true
        if (!recheckCodeStore.containsCatalogItem(product.itemCode, product.barcode)) {
            rejectScan("No Need Recheck For This Item")
            return false
        }
        return true
    }

    private fun loadRecentScans() {
        loadRecentScansJob?.cancel()
        loadRecentScansJob = viewModelScope.launch {
            val projectId = activeProjectManager.getActiveProjectId()
            val allItems = repository.getItemsOnce(projectId)
            val project = projectRepository.getProjectById(projectId)
            val isStockProject = !com.nearexpiry.manager.utils.DamageProjectClassifier.isDamageProject(project?.name) &&
                StockProjectClassifier.isStockProject(project?.isStockMode == true, project?.name)
            val recheckRowsByCode = if (isStockProject) {
                recheckCodeStore.templateOrderedRows().associateBy { it.code }
            } else {
                emptyMap()
            }
            val stockTotalQuantityByItem = if (isStockProject) {
                allItems.associate { item ->
                    val itemCode = recheckCodeStore.normalize(item.itemCode)
                    val barcode = recheckCodeStore.normalize(item.barcode)
                    val damageExpiryQuantity = recheckRowsByCode[itemCode]?.damageExpiryQuantity
                        ?: recheckRowsByCode[barcode]?.damageExpiryQuantity
                        ?: 0.0
                    item.id to (item.quantity + damageExpiryQuantity)
                }
            } else {
                emptyMap()
            }
            val items = allItems.sortedByDescending { it.createdAt }.take(20)
            if (activeProjectManager.getActiveProjectId() == projectId) {
                _uiState.update {
                    it.copy(
                        recentScans = items,
                        stockTotalQuantityByItem = stockTotalQuantityByItem
                    )
                }
            }
        }
    }

    /** Single short vibration (new barcode). */
    private fun vibrateSingle() {
        val vibrator = getVibrator()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(120)
        }
    }

    /** Two short pulses (duplicate barcode). */
    private fun vibrateDouble() {
        val vibrator = getVibrator()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // pattern: [delay, on, off, on] in ms
            val pattern = longArrayOf(0, 120, 100, 120)
            vibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            val pattern = longArrayOf(0, 120, 100, 120)
            vibrator?.vibrate(pattern, -1)
        }
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ContextCompat.getSystemService(context, Vibrator::class.java)
        }
    }
}
