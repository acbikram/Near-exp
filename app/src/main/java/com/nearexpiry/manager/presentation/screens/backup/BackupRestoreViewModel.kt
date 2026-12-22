package com.nearexpiry.manager.presentation.screens.backup

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nearexpiry.manager.data.bluetooth.BluetoothTransferManager
import com.nearexpiry.manager.data.bluetooth.CatalogTransferRepository
import com.nearexpiry.manager.data.local.entity.ExpiryItemEntity
import com.nearexpiry.manager.data.local.entity.toEntity
import com.nearexpiry.manager.domain.repository.ExpiryRepository
import com.nearexpiry.manager.domain.repository.ProductCatalogRepository
import com.nearexpiry.manager.domain.repository.ProjectRepository
import com.nearexpiry.manager.domain.model.ProjectRestoreBundle
import com.nearexpiry.manager.utils.ActiveProjectManager
import com.nearexpiry.manager.utils.CsvImporter
import com.nearexpiry.manager.utils.JsonBackup
import com.nearexpiry.manager.utils.LocalFileServer
import com.nearexpiry.manager.utils.AutoBackup
import com.nearexpiry.manager.utils.XlsxReportReader
import com.nearexpiry.manager.utils.RecheckCodeStore
import com.nearexpiry.manager.utils.RecheckExcelReader
import com.nearexpiry.manager.utils.RecheckTemplateStore
import com.nearexpiry.manager.utils.PreferencesManager
import com.nearexpiry.manager.utils.GoogleDriveBackupManager
import com.nearexpiry.manager.utils.PriceTagPairingManager
import com.nearexpiry.manager.utils.PriceTagPairingPayload
import com.nearexpiry.manager.notifications.GoogleDriveBackupUploadWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class BackupRestoreViewModel @Inject constructor(
    private val repository: ExpiryRepository,
    private val csvImporter: CsvImporter,
    private val catalogRepository: ProductCatalogRepository,
    private val projectRepository: ProjectRepository,
    private val activeProjectManager: ActiveProjectManager,
    private val recheckCodeStore: RecheckCodeStore,
    private val recheckTemplateStore: RecheckTemplateStore,
    private val preferencesManager: PreferencesManager,
    private val googleDriveBackupManager: GoogleDriveBackupManager,
    private val priceTagPairingManager: PriceTagPairingManager,
    private val bluetoothTransferManager: BluetoothTransferManager,
    private val catalogTransferRepository: CatalogTransferRepository,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    /** WiFi catalog-pull progress states for the UI. */
    enum class WifiCatalogState { IDLE, DISCOVERING, DOWNLOADING, SUCCESS, ERROR }

    enum class CatalogBluetoothResult { IDLE, SENT, RECEIVED, FAILURE }

    /** Only the user-facing states permitted for the Price Tag PC connection. */
    enum class PriceTagConnectionState {
        NOT_PAIRED,
        QR_SCAN_READY,
        CONFIRMING_PC,
        PAIRING,
        PAIRED,
        TESTING,
        CONNECTION_FAILED
    }

    data class BackupUiState(
        val isLoading: Boolean = false,
        val error: String? = null,
        val success: Boolean = false,
        /** Optional user-owned Google Drive connection and backup status. */
        val googleDriveAccountEmail: String = "",
        val googleDriveBackupEnabled: Boolean = false,
        val googleDriveStatus: String = "",
        val googleDriveBackups: List<GoogleDriveBackupManager.DriveBackupFile> = emptyList(),
        val googleDrivePendingBackupName: String = "",
        /** Last upload failure retained while the local backup waits for retry. */
        val googleDriveLastUploadError: String = "",
        /** True when the selected account must complete the Google Drive consent screen. */
        val googleDriveConsentRequired: Boolean = false,
        /** Incremented when Compose must launch a Google authorization PendingIntent. */
        val googleDriveAuthorizationRequest: Long = 0L,
        val googleDriveLastSuccessName: String = "",
        val googleDriveLastSuccessTime: Long = 0L,
        val googleDriveUploadInProgress: Boolean = false,
        /** Incremented after sign-out to request the Compose account chooser. */
        val googleDriveSwitchRequest: Long = 0L,
        /** Set after a successful CSV import; null otherwise. */
        // ── Universal Restore Database ──────────────────────────────────
        /** Items parsed from a CSV/XLSX restore, awaiting a project choice. */
        val pendingRestoreItems: List<ExpiryItemEntity> = emptyList(),
        /** Rows in the restore file that couldn't be parsed (bad date/qty/code). */
        val pendingRestoreSkipped: Int = 0,
        /** True while the project-picker dialog is shown. */
        val showRestoreProjectPicker: Boolean = false,
        /** Projects to offer in the picker. */
        val restoreProjects: List<com.nearexpiry.manager.domain.model.Project> = emptyList(),
        /** One-shot result: "new:X:merged:Y:qty:Z" for the snackbar. */
        val restoreResult: String? = null,
        /** One-shot: filename of a just-written internal-storage backup. */
        val internalBackupName: String? = null,
        /** Product count after a successful catalog update; null otherwise. */
        val catalogUpdateCount: Int? = null,
        // ── WiFi catalog pull ────────────────────────────────────────────
        val wifiState: WifiCatalogState = WifiCatalogState.IDLE,
        val wifiStatus: String = "",
        val wifiProgress: Float = 0f,
        /** Secure pairing state for the optional Price Tag PC connection. */
        val priceTagConnectionState: PriceTagConnectionState = PriceTagConnectionState.NOT_PAIRED,
        val pairedPriceTagPcName: String = "",
        /** Held only in ViewModel memory until the user confirms pairing. */
        val pendingPriceTagPairing: PriceTagPairingPayload? = null,
        /** Current catalog product count, for the status indicator. */
        val catalogCount: Int = 0,
        val showBluetoothCatalogSyncDialog: Boolean = false,
        val bluetoothCatalogDevices: List<BluetoothTransferManager.PairedDevice> = emptyList(),
        val bluetoothCatalogBusy: Boolean = false,
        val bluetoothCatalogResult: CatalogBluetoothResult = CatalogBluetoothResult.IDLE,
        val bluetoothCatalogError: String? = null,
        val bluetoothCatalogProductCount: Int? = null,
        /** Global Stock Recheck workbook metadata; its codes live in Room. */
        val recheckFileName: String = "",
        /** Distinct POS codes used for Stock scan matching. */
        val recheckCodeCount: Int = 0,
        /** Non-empty POS-code rows found in the selected master template. */
        val recheckSourceCodeRowCount: Int = 0,
        /** Recheck rows with a positive Damage/Expiry quantity in the selected workbook. */
        val recheckDamageExpiryItemCount: Int = 0,
        /** Total positive Damage/Expiry quantity in the selected workbook. */
        val recheckDamageExpiryTotal: Double = 0.0,
        /** One-shot confirmation after the Recheck workbook replaces the old list. */
        val recheckImportResult: String? = null
    )

    private val _uiState = MutableStateFlow(BackupUiState())
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()
    private var pendingGoogleDriveAuthorization: PendingIntent? = null
    private var catalogBluetoothTransferJob: Job? = null

    init {
        refreshCatalogCount()
        refreshRecheckStatus()
        refreshGoogleDriveStatus()
        refreshPriceTagConnection()
    }

    private fun refreshRecheckStatus() {
        viewModelScope.launch {
            val storedCount = runCatching { recheckCodeStore.importedCodeCount() }.getOrDefault(0)
            val storedName = runCatching { preferencesManager.getRecheckFileName() }.getOrDefault("")
            val workbookStatus = runCatching {
                val template = recheckTemplateStore.read()
                if (template != null) withContext(Dispatchers.Default) {
                    RecheckWorkbookStatus.from(RecheckExcelReader.readImport(template))
                } else {
                    RecheckWorkbookStatus(sourceCodeRowCount = storedCount)
                }
            }.getOrDefault(RecheckWorkbookStatus(sourceCodeRowCount = storedCount))
            _uiState.update {
                it.copy(
                    recheckFileName = storedName,
                    recheckCodeCount = storedCount,
                    recheckSourceCodeRowCount = workbookStatus.sourceCodeRowCount,
                    recheckDamageExpiryItemCount = workbookStatus.damageExpiryItemCount,
                    recheckDamageExpiryTotal = workbookStatus.damageExpiryTotal
                )
            }
        }
    }

    private fun refreshPriceTagConnection() {
        viewModelScope.launch {
            val paired = runCatching { priceTagPairingManager.getPairedPc() }.getOrNull()
            _uiState.update {
                it.copy(
                    priceTagConnectionState = if (paired == null) {
                        PriceTagConnectionState.NOT_PAIRED
                    } else {
                        PriceTagConnectionState.PAIRED
                    },
                    pairedPriceTagPcName = paired?.pcName.orEmpty(),
                    pendingPriceTagPairing = null
                )
            }
        }
    }

    /** Called only when the user selects the visible Pair action. */
    fun preparePriceTagQrScan() {
        _uiState.update {
            it.copy(
                priceTagConnectionState = PriceTagConnectionState.QR_SCAN_READY,
                pendingPriceTagPairing = null,
                error = null
            )
        }
    }

    /** Validates the scanned QR but does not pair until the confirmation action. */
    fun handlePriceTagQrScanned(rawPayload: String) {
        viewModelScope.launch {
            val payload = com.nearexpiry.manager.utils.PriceTagProtocol.parsePairingQr(rawPayload).getOrElse {
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.CONNECTION_FAILED,
                        pendingPriceTagPairing = null,
                        error = "This QR code cannot be used for pairing. Please scan a new Price Tag PC code."
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(
                    priceTagConnectionState = PriceTagConnectionState.CONFIRMING_PC,
                    pendingPriceTagPairing = payload,
                    error = null
                )
            }
        }
    }

    fun dismissPriceTagPairing() {
        refreshPriceTagConnection()
    }

    /** Performs the one-time socket exchange only after the user confirms the PC details. */
    fun confirmPriceTagPairing() {
        val payload = _uiState.value.pendingPriceTagPairing ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(priceTagConnectionState = PriceTagConnectionState.PAIRING, error = null) }
            try {
                val paired = priceTagPairingManager.pair(payload)
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.PAIRED,
                        pairedPriceTagPcName = paired.pcName,
                        pendingPriceTagPairing = null
                    )
                }
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.CONNECTION_FAILED,
                        pendingPriceTagPairing = null,
                        error = "Pairing could not be completed. Check the PC is available, then scan a fresh QR code."
                    )
                }
            }
        }
    }

    fun testPairedPriceTagPc() {
        viewModelScope.launch {
            val paired = priceTagPairingManager.getPairedPc()
            if (paired == null) {
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.NOT_PAIRED,
                        pairedPriceTagPcName = ""
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(
                    priceTagConnectionState = PriceTagConnectionState.TESTING,
                    pairedPriceTagPcName = paired.pcName,
                    error = null
                )
            }
            try {
                priceTagPairingManager.testConnection(paired)
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.PAIRED,
                        pairedPriceTagPcName = paired.pcName
                    )
                }
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        priceTagConnectionState = PriceTagConnectionState.CONNECTION_FAILED,
                        pairedPriceTagPcName = paired.pcName,
                        error = "Connection failed. Ensure the paired Price Tag PC is open and reachable."
                    )
                }
            }
        }
    }

    fun forgetPairedPriceTagPc() {
        viewModelScope.launch {
            priceTagPairingManager.forgetPairedPc()
            _uiState.update {
                it.copy(
                    priceTagConnectionState = PriceTagConnectionState.NOT_PAIRED,
                    pairedPriceTagPcName = "",
                    pendingPriceTagPairing = null,
                    error = null
                )
            }
        }
    }

    private data class RecheckWorkbookStatus(
        val sourceCodeRowCount: Int,
        val damageExpiryItemCount: Int = 0,
        val damageExpiryTotal: Double = 0.0
    ) {
        companion object {
            fun from(import: RecheckExcelReader.ImportResult): RecheckWorkbookStatus =
                RecheckWorkbookStatus(
                    sourceCodeRowCount = import.sourceCodeRowCount,
                    damageExpiryItemCount = import.damageExpiryItemCount,
                    damageExpiryTotal = import.damageExpiryTotal
                )
        }
    }

    private fun refreshGoogleDriveStatus() {
        viewModelScope.launch {
            val status = googleDriveBackupManager.status()
            // Google Drive backup is optional by connection, not by a second
            // toggle. Once an account is connected, noon and midnight uploads
            // remain enabled until that account is disconnected or switched.
            if (status.accountEmail != null && !status.backupEnabled) {
                googleDriveBackupManager.setBackupEnabled(true)
            }
            val pendingBackupName = preferencesManager.getGoogleDrivePendingBackupName()
            val lastUploadError = preferencesManager.getGoogleDriveLastUploadError()
            val consentRequired = preferencesManager.isGoogleDriveConsentRequired()
            val lastSuccessName = preferencesManager.getGoogleDriveLastSuccessName()
            val lastSuccessTime = preferencesManager.getGoogleDriveLastSuccessTime()
            _uiState.update {
                it.copy(
                    googleDriveAccountEmail = status.accountEmail.orEmpty(),
                    googleDriveBackupEnabled = status.accountEmail != null,
                    googleDrivePendingBackupName = pendingBackupName,
                    googleDriveLastUploadError = lastUploadError,
                    googleDriveConsentRequired = consentRequired,
                    googleDriveLastSuccessName = lastSuccessName,
                    googleDriveLastSuccessTime = lastSuccessTime,
                    googleDriveStatus = if (status.accountEmail == null) "" else appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_ready)
                )
            }
        }
    }

    fun googleDriveSignInIntent(): Intent = googleDriveBackupManager.signInIntent()

    fun handleGoogleDriveSignIn(data: Intent?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                GoogleDriveBackupUploadWorker.cancelPending(appContext)
                val email = googleDriveBackupManager.handleSignInResult(data)
                preferencesManager.clearGoogleDriveLastUploadError()
                preferencesManager.setGoogleDriveConsentRequired(false)
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveAccountEmail = email,
                        googleDriveBackupEnabled = false,
                        googleDriveStatus = "",
                        googleDriveLastUploadError = "",
                        googleDriveConsentRequired = false,
                        googleDriveLastSuccessName = "",
                        googleDriveLastSuccessTime = 0L
                    )
                }
                requestGoogleDriveAuthorization()
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Google Drive sign-in failed") }
            }
        }
    }

    /** Starts the dedicated Google Drive scope authorization for the selected account. */
    fun requestGoogleDriveAuthorization() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, googleDriveUploadInProgress = false) }
            try {
                when (val authorization = googleDriveBackupManager.requestDriveAuthorization()) {
                    GoogleDriveBackupManager.DriveAuthorizationState.Granted -> {
                        preferencesManager.setGoogleDriveConsentRequired(false)
                        preferencesManager.clearGoogleDriveLastUploadError()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                googleDriveBackupEnabled = true,
                                googleDriveConsentRequired = false,
                                googleDriveLastUploadError = "",
                                googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_permission_granted)
                            )
                        }
                        retryGoogleDriveUpload()
                    }
                    is GoogleDriveBackupManager.DriveAuthorizationState.ConsentRequired -> {
                        pendingGoogleDriveAuthorization = authorization.pendingIntent
                        preferencesManager.setGoogleDriveConsentRequired(true)
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                googleDriveConsentRequired = true,
                                googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_permission_required),
                                googleDriveAuthorizationRequest = it.googleDriveAuthorizationRequest + 1L
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Unable to request Google Drive permission") }
            }
        }
    }

    fun consumeGoogleDriveAuthorizationPendingIntent(): PendingIntent? =
        pendingGoogleDriveAuthorization.also { pendingGoogleDriveAuthorization = null }

    /** Completes user consent, then resumes the already-created local backup if one is pending. */
    fun handleGoogleDriveAuthorizationResult(data: Intent?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                googleDriveBackupManager.handleDriveAuthorizationResult(data)
                preferencesManager.setGoogleDriveConsentRequired(false)
                preferencesManager.clearGoogleDriveLastUploadError()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveBackupEnabled = true,
                        googleDriveConsentRequired = false,
                        googleDriveLastUploadError = "",
                        googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_permission_granted)
                    )
                }
                retryGoogleDriveUpload()
            } catch (e: Exception) {
                preferencesManager.setGoogleDriveConsentRequired(true)
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveConsentRequired = true,
                        googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_permission_required),
                        error = e.message ?: "Google Drive permission was not granted"
                    )
                }
            }
        }
    }

    fun switchGoogleDriveAccount() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                GoogleDriveBackupUploadWorker.cancelPending(appContext)
                googleDriveBackupManager.prepareAccountSwitch()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveAccountEmail = "",
                        googleDriveBackupEnabled = false,
                        googleDriveStatus = "",
                        googleDriveBackups = emptyList(),
                        googleDrivePendingBackupName = "",
                        googleDriveLastUploadError = "",
                        googleDriveConsentRequired = false,
                        googleDriveSwitchRequest = it.googleDriveSwitchRequest + 1L
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Unable to switch Google Drive account") }
            }
        }
    }

    fun disconnectGoogleDrive() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                GoogleDriveBackupUploadWorker.cancelPending(appContext)
                googleDriveBackupManager.disconnect()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveAccountEmail = "",
                        googleDriveBackupEnabled = false,
                        googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_disconnected),
                        googleDriveBackups = emptyList(),
                        googleDrivePendingBackupName = "",
                        googleDriveLastUploadError = "",
                        googleDriveConsentRequired = false,
                        googleDriveLastSuccessName = "",
                        googleDriveLastSuccessTime = 0L
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Unable to disconnect Google Drive") }
            }
        }
    }

    fun loadGoogleDriveBackups() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val backups = googleDriveBackupManager.listBackups()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveBackups = backups,
                        googleDriveStatus = if (backups.isEmpty()) {
                            appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_none)
                        } else {
                            appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_found_format, backups.size)
                        }
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Unable to load Google Drive backups") }
            }
        }
    }

    fun restoreFromGoogleDrive(fileId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false, restoreResult = null) }
            try {
                // Safety comes first. If the selected Drive file is invalid or
                // restoration is later cancelled, the pre-restore local copy
                // remains available in Documents/Near Expiry Backups.
                val safetyBackup = AutoBackup.run(appContext)
                val bytes = googleDriveBackupManager.downloadBackup(fileId)
                if (!looksLikeJson(bytes)) error("Selected Google Drive file is not a Near Expiry backup")
                val text = bytes.toString(Charsets.UTF_8)
                if (JsonBackup.isAllProjectsBackup(text)) {
                    val backup = JsonBackup.importAllProjects(text.byteInputStream())
                    projectRepository.restoreProjectsFromBackup(
                        backup.projects.map { bundle ->
                            ProjectRestoreBundle(
                                name = bundle.project.name,
                                colorHex = bundle.project.colorHex,
                                items = bundle.items,
                                isStockMode = bundle.project.isStockMode
                            )
                        }
                    )
                    activeProjectManager.ensureValidActiveProject()
                } else {
                    val entities = JsonBackup.importFromJson(text.byteInputStream())
                    val projectId = activeProjectManager.getActiveProjectId()
                    repository.replaceProjectItems(projectId, entities)
                    projectRepository.activateStockModeIfEligible(projectId)
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        success = true,
                        internalBackupName = safetyBackup,
                        googleDriveStatus = appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_restored)
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Google Drive restore failed") }
            }
        }
    }

    // ── Bluetooth product catalog sync ──────────────────────────────────────
    fun openBluetoothCatalogSync() {
        _uiState.update {
            it.copy(
                showBluetoothCatalogSyncDialog = true,
                bluetoothCatalogDevices = bluetoothTransferManager.pairedDevices(),
                bluetoothCatalogBusy = false,
                bluetoothCatalogResult = CatalogBluetoothResult.IDLE,
                bluetoothCatalogError = null,
                bluetoothCatalogProductCount = null
            )
        }
    }

    fun closeBluetoothCatalogSync() {
        if (!_uiState.value.bluetoothCatalogBusy) {
            _uiState.update { it.copy(showBluetoothCatalogSyncDialog = false) }
        }
    }

    fun cancelBluetoothCatalogTransfer() {
        if (_uiState.value.bluetoothCatalogBusy) {
            bluetoothTransferManager.cancelActiveTransfer()
            catalogBluetoothTransferJob?.cancel()
            _uiState.update {
                it.copy(
                    bluetoothCatalogBusy = false,
                    bluetoothCatalogResult = CatalogBluetoothResult.IDLE,
                    bluetoothCatalogError = null
                )
            }
        }
    }

    fun refreshBluetoothCatalogDevices() {
        _uiState.update { it.copy(bluetoothCatalogDevices = bluetoothTransferManager.pairedDevices()) }
    }

    fun receiveBluetoothCatalog() {
        if (_uiState.value.bluetoothCatalogBusy) return
        catalogBluetoothTransferJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    bluetoothCatalogBusy = true,
                    bluetoothCatalogResult = CatalogBluetoothResult.IDLE,
                    bluetoothCatalogError = null,
                    bluetoothCatalogProductCount = null
                )
            }
            bluetoothTransferManager.receiveCatalog().fold(
                onSuccess = { model ->
                    runCatching { catalogTransferRepository.mergeCatalog(model) }
                        .onSuccess { count ->
                            _uiState.update {
                                it.copy(
                                    bluetoothCatalogBusy = false,
                                    bluetoothCatalogResult = CatalogBluetoothResult.RECEIVED,
                                    bluetoothCatalogProductCount = count,
                                    catalogCount = count
                                )
                            }
                        }
                        .onFailure { error ->
                            _uiState.update {
                                it.copy(
                                    bluetoothCatalogBusy = false,
                                    bluetoothCatalogResult = CatalogBluetoothResult.FAILURE,
                                    bluetoothCatalogError = error.message ?: "Catalog merge failed"
                                )
                            }
                        }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            bluetoothCatalogBusy = false,
                            bluetoothCatalogResult = CatalogBluetoothResult.FAILURE,
                            bluetoothCatalogError = error.message ?: "Bluetooth catalog receive failed"
                        )
                    }
                }
            )
        }
    }

    fun sendBluetoothCatalog(device: BluetoothTransferManager.PairedDevice) {
        if (_uiState.value.bluetoothCatalogBusy) return
        catalogBluetoothTransferJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    bluetoothCatalogBusy = true,
                    bluetoothCatalogResult = CatalogBluetoothResult.IDLE,
                    bluetoothCatalogError = null,
                    bluetoothCatalogProductCount = null
                )
            }
            runCatching { catalogTransferRepository.exportCatalog() }.fold(
                onSuccess = { model ->
                    bluetoothTransferManager.sendCatalog(device.address, model).fold(
                        onSuccess = {
                            _uiState.update {
                                it.copy(
                                    bluetoothCatalogBusy = false,
                                    bluetoothCatalogResult = CatalogBluetoothResult.SENT,
                                    bluetoothCatalogProductCount = model.catalog.size
                                )
                            }
                        },
                        onFailure = { error ->
                            _uiState.update {
                                it.copy(
                                    bluetoothCatalogBusy = false,
                                    bluetoothCatalogResult = CatalogBluetoothResult.FAILURE,
                                    bluetoothCatalogError = error.message ?: "Bluetooth catalog send failed"
                                )
                            }
                        }
                    )
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            bluetoothCatalogBusy = false,
                            bluetoothCatalogResult = CatalogBluetoothResult.FAILURE,
                            bluetoothCatalogError = error.message ?: "Could not prepare product catalog"
                        )
                    }
                }
            )
        }
    }

    /** Reloads the catalog product count for the status indicator. */
    fun refreshCatalogCount() {
        viewModelScope.launch {
            val count = runCatching { catalogRepository.catalogProductCount() }.getOrDefault(0)
            _uiState.update { it.copy(catalogCount = count) }
        }
    }

    fun backupToUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false) }
            try {
                val projectId = activeProjectManager.getActiveProjectId()
                val items = repository.getItemsOnce(projectId)
                val entities: List<ExpiryItemEntity> = items.map { it.toEntity() }
                val contentResolver: ContentResolver = context.contentResolver
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    JsonBackup.exportToJson(outputStream, entities)
                }
                _uiState.update { it.copy(isLoading = false, success = true) }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    fun restoreFromUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false) }
            try {
                val contentResolver = context.contentResolver
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    val entities = JsonBackup.importFromJson(inputStream)
                    val projectId = activeProjectManager.getActiveProjectId()
                    // Restore replaces only the active project's items, and
                    // forces the restored rows into the active project. The
                    // archive/delete/insert sequence is one Room transaction.
                    repository.replaceProjectItems(projectId, entities)
                }
                _uiState.update { it.copy(isLoading = false, success = true) }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }


    /** Backs up EVERY project and its items into one JSON file. */
    fun backupAllProjects(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false) }
            try {
                val projects = projectRepository.getAllProjectsOnce()
                val bundles = projects.map { p ->
                    val items = repository.getItemsOnce(p.id).map { it.toEntity() }
                    com.nearexpiry.manager.utils.ProjectBackup(
                        project = com.nearexpiry.manager.data.local.entity.ProjectEntity(
                            id = p.id, name = p.name, colorHex = p.colorHex, createdAt = p.createdAt
                        ),
                        items = items
                    )
                }
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    JsonBackup.exportAllProjects(out, bundles)
                }
                _uiState.update { it.copy(isLoading = false, success = true) }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    /**
     * Restore Database — one entry point for every backup type, auto-detected
     * from the file's bytes:
     *  • JSON app backup (single- or all-projects) → existing smart restore.
     *  • Company report .xlsx ("Make Excel File")  → parse rows, ask project.
     *  • Exported CSV                              → parse rows, ask project.
     * CSV/XLSX rows are merged into the chosen project: same item code +
     * expiry + unit → quantities added; otherwise inserted as new items.
     */
    fun restoreSmart(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false, restoreResult = null) }
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use {
                    it.readBytes()
                } ?: throw IllegalStateException("Could not read file")

                when {
                    // ── XLSX (zip container starts with "PK") ─────────────
                    bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> {
                        val rows = XlsxReportReader.parse(bytes)
                        if (rows.isEmpty()) throw IllegalStateException(
                            "No items found — is this a Near-Expiry report file?")
                        // Fill Arabic names from the catalog where possible.
                        val entities = XlsxReportReader.toEntities(rows, projectId = 0)
                            .map { enrichFromCatalog(it) }
                        startProjectPicker(entities)
                    }

                    // ── JSON backup (first char is an opening brace/bracket) ─
                    looksLikeJson(bytes) -> {
                        val text = bytes.toString(Charsets.UTF_8)
                        if (JsonBackup.isAllProjectsBackup(text)) {
                            val backup = JsonBackup.importAllProjects(text.byteInputStream())
                            projectRepository.restoreProjectsFromBackup(
                                backup.projects.map { bundle ->
                                    ProjectRestoreBundle(
                                        name = bundle.project.name,
                                        colorHex = bundle.project.colorHex,
                                        items = bundle.items,
                                        isStockMode = bundle.project.isStockMode
                                    )
                                }
                            )
                            activeProjectManager.ensureValidActiveProject()
                        } else {
                            val entities = JsonBackup.importFromJson(text.byteInputStream())
                            val projectId = activeProjectManager.getActiveProjectId()
                            repository.replaceProjectItems(projectId, entities)
                            projectRepository.activateStockModeIfEligible(projectId)
                        }
                        _uiState.update { it.copy(isLoading = false, success = true) }
                    }

                    // ── CSV (anything else) ───────────────────────────────
                    else -> {
                        val parsed = csvImporter.parseCsv(bytes.inputStream())
                        if (parsed.imported.isEmpty()) throw IllegalStateException(
                            "No items found — is this an exported CSV file?")
                        startProjectPicker(parsed.imported, parsed.skipped)
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    /** True if the first non-whitespace byte is an opening brace (123) or bracket (91). */
    private fun looksLikeJson(bytes: ByteArray): Boolean {
        for (i in 0 until minOf(bytes.size, 64)) {
            val c = bytes[i].toInt().toChar()
            if (c.isWhitespace()) continue
            return c.code == 123 || c.code == 91
        }
        return false
    }

    /** Fills missing Arabic/English names + unit from the product catalog. */
    private suspend fun enrichFromCatalog(e: ExpiryItemEntity): ExpiryItemEntity {
        val code = e.itemCode ?: return e
        val product = runCatching { catalogRepository.lookupByItemCode(code) }.getOrNull() ?: return e
        return e.copy(
            productName = e.productName ?: product.name,
            productNameArabic = e.productNameArabic ?: product.nameArabic,
            unit = e.unit ?: product.unit,
            barcode = product.barcode.takeIf { it.isNotBlank() } ?: e.barcode
        )
    }

    /** Shows the project-picker dialog for the parsed [items]. */
    private suspend fun startProjectPicker(items: List<ExpiryItemEntity>, skipped: Int = 0) {
        val projects = projectRepository.getAllProjectsOnce()
        _uiState.update {
            it.copy(
                isLoading = false,
                pendingRestoreItems = items,
                pendingRestoreSkipped = skipped,
                restoreProjects = projects,
                showRestoreProjectPicker = true
            )
        }
    }

    /** User picked an existing project (or [newProjectName] to create one). */
    fun confirmRestoreProject(projectId: Long?, newProjectName: String?) {
        val items = _uiState.value.pendingRestoreItems
        if (items.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(showRestoreProjectPicker = false, isLoading = true) }
            try {
                val result = projectRepository.restoreItemsIntoProject(
                    projectId = projectId,
                    newProjectName = newProjectName,
                    colorHex = "#26C6DA",
                    items = items
                )
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        pendingRestoreItems = emptyList(),
                        restoreResult = "new:${result.inserted}:merged:${result.merged}:qty:${fmtQty(result.quantityAdded)}:skipped:${_uiState.value.pendingRestoreSkipped}"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, pendingRestoreItems = emptyList(), error = e.message)
                }
            }
        }
    }

    fun cancelRestoreProjectPicker() {
        _uiState.update {
            it.copy(showRestoreProjectPicker = false, pendingRestoreItems = emptyList())
        }
    }

    /**
     * Backup Now always writes the local all-project snapshot first. When the
     * user also chooses Drive, the upload is queued with a network constraint,
     * so it proceeds over Wi-Fi or mobile data as soon as connectivity exists.
     */
    fun backupNow(context: Context, uploadToGoogleDrive: Boolean) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    error = null,
                    googleDriveUploadInProgress = uploadToGoogleDrive
                )
            }
            try {
                val name = AutoBackup.run(context)
                var status = appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_internal_done)
                var pendingBackupName = _uiState.value.googleDrivePendingBackupName
                var lastUploadError = _uiState.value.googleDriveLastUploadError
                var consentRequired = _uiState.value.googleDriveConsentRequired
                if (uploadToGoogleDrive) {
                    if (!googleDriveBackupManager.isConnected()) {
                        throw IllegalStateException("Connect Google Drive before selecting it for Backup Now")
                    }
                    googleDriveBackupManager.setBackupEnabled(true)
                    preferencesManager.setGoogleDrivePendingBackupName(name)
                    val upload = GoogleDriveBackupUploadWorker.uploadImmediatelyOrQueue(context, name)
                    if (upload.uploaded) {
                        status = appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_uploaded)
                        pendingBackupName = ""
                        lastUploadError = ""
                        consentRequired = false
                    } else {
                        status = if (upload.authorizationRequired) {
                            appContext.getString(com.nearexpiry.manager.R.string.google_drive_permission_required)
                        } else {
                            appContext.getString(com.nearexpiry.manager.R.string.google_drive_status_upload_queued)
                        }
                        pendingBackupName = name
                        lastUploadError = upload.error.orEmpty()
                        consentRequired = upload.authorizationRequired
                    }
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        internalBackupName = name,
                        googleDriveBackupEnabled = if (uploadToGoogleDrive) true else it.googleDriveBackupEnabled,
                        googleDrivePendingBackupName = pendingBackupName,
                        googleDriveLastUploadError = lastUploadError,
                        googleDriveConsentRequired = consentRequired,
                        googleDriveLastSuccessName = preferencesManager.getGoogleDriveLastSuccessName(),
                        googleDriveLastSuccessTime = preferencesManager.getGoogleDriveLastSuccessTime(),
                        googleDriveUploadInProgress = false,
                        googleDriveStatus = status
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, googleDriveUploadInProgress = false, error = e.message) }
            }
        }
    }

    fun retryGoogleDriveUpload() {
        val backupName = _uiState.value.googleDrivePendingBackupName
        if (backupName.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, googleDriveUploadInProgress = true) }
            try {
                val upload = GoogleDriveBackupUploadWorker.uploadImmediatelyOrQueue(appContext, backupName)
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        googleDriveUploadInProgress = false,
                        googleDrivePendingBackupName = if (upload.uploaded) "" else backupName,
                        googleDriveLastUploadError = upload.error.orEmpty(),
                        googleDriveConsentRequired = upload.authorizationRequired,
                        googleDriveLastSuccessName = preferencesManager.getGoogleDriveLastSuccessName(),
                        googleDriveLastSuccessTime = preferencesManager.getGoogleDriveLastSuccessTime(),
                        googleDriveStatus = appContext.getString(
                            when {
                                upload.uploaded -> com.nearexpiry.manager.R.string.google_drive_status_uploaded
                                upload.authorizationRequired -> com.nearexpiry.manager.R.string.google_drive_permission_required
                                else -> com.nearexpiry.manager.R.string.google_drive_status_upload_queued
                            }
                        )
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, googleDriveUploadInProgress = false, error = e.message ?: "Google Drive retry failed")
                }
            }
        }
    }

    // Retained for callers from older screen states; new UI uses Backup Now.
    fun backupNowToInternal(context: Context) = backupNow(context, uploadToGoogleDrive = false)
    fun backupNowToGoogleDrive(context: Context) = backupNow(context, uploadToGoogleDrive = true)

    fun clearInternalBackupName() {
        _uiState.update { it.copy(internalBackupName = null) }
    }

    fun clearRestoreResult() {
        _uiState.update { it.copy(restoreResult = null) }
    }

    private fun fmtQty(q: Double): String =
        if (q == q.toLong().toDouble()) q.toLong().toString() else String.format(java.util.Locale.US, "%.3f", q)

    /**
     * Replaces the bundled product catalog from a user-selected CSV or
     * products.db file. On success, [BackupUiState.catalogUpdateCount] holds
     * the new product count.
     */
    fun updateCatalog(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false, catalogUpdateCount = null) }
            try {
                val count = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    catalogRepository.updateCatalog(inputStream)
                } ?: 0
                _uiState.update { it.copy(isLoading = false, success = true, catalogUpdateCount = count, catalogCount = count) }
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message ?: "Catalog update failed") }
            }
        }
    }

    /**
     * Imports the user-selected global Stock Recheck workbook. The Catalog File
     * remains untouched and continues to validate all project scans; this list
     * is consulted only after a valid catalog match in a Stock/Recheck project.
     */
    fun importRecheckExcel(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, success = false, recheckImportResult = null) }
            try {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Unable to read the selected Excel file")
                }
                if (bytes.size < 2 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) {
                    error("Please select an .xlsx Stock Recheck Excel file.")
                }
                val import = withContext(Dispatchers.Default) { RecheckExcelReader.readImport(bytes) }
                if (import.rows.isEmpty()) {
                    error("No POS Code, Item Code, or Barcode header with usable codes was found in this Excel file.")
                }
                // Preserve the user-selected workbook before updating Room so a
                // failed file write cannot replace the currently working index.
                recheckTemplateStore.replace(bytes)
                val count = recheckCodeStore.replaceRows(import.rows)
                val workbookStatus = RecheckWorkbookStatus.from(import)
                val fileName = resolveDisplayName(context, uri)
                preferencesManager.setRecheckFileMetadata(fileName, count)
                val importSummary = buildString {
                    append("$count unique Recheck codes loaded from ${import.sourceCodeRowCount} POS Code rows in $fileName.")
                    if (import.duplicateCodeRowCount > 0) {
                        append(" ${import.duplicateCodeRowCount} duplicate POS Code row(s) remain preserved in the Excel template.")
                    }
                    if (import.blankCodeRowCount > 0) {
                        append(" ${import.blankCodeRowCount} non-empty row(s) had no POS Code and were skipped for scan matching.")
                    }
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        recheckFileName = fileName,
                        recheckCodeCount = count,
                        recheckSourceCodeRowCount = workbookStatus.sourceCodeRowCount,
                        recheckDamageExpiryItemCount = workbookStatus.damageExpiryItemCount,
                        recheckDamageExpiryTotal = workbookStatus.damageExpiryTotal,
                        recheckImportResult = importSummary
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, error = e.message ?: "Unable to import the Recheck Excel file")
                }
            }
        }
    }

    /**
     * Removes only the selected Stock Recheck workbook and its scan-matching
     * index. Existing stock projects, scanned inventory, history, and exports
     * remain untouched.
     */
    fun deleteRecheckFile() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, recheckImportResult = null) }
            try {
                val previousTemplate = recheckTemplateStore.read()
                recheckTemplateStore.delete()
                try {
                    recheckCodeStore.clearSelectedFile()
                } catch (e: Exception) {
                    if (previousTemplate != null) recheckTemplateStore.replace(previousTemplate)
                    throw e
                }
                preferencesManager.clearRecheckFileMetadata()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        recheckFileName = "",
                        recheckCodeCount = 0,
                        recheckSourceCodeRowCount = 0,
                        recheckDamageExpiryItemCount = 0,
                        recheckDamageExpiryTotal = 0.0,
                        recheckImportResult = appContext.getString(com.nearexpiry.manager.R.string.recheck_file_deleted)
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, error = e.message ?: "Unable to delete the Stock Recheck File")
                }
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) cursor.getString(nameIndex) else null
            }
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')
        ?: "Recheck File.xlsx"

    fun clearRecheckImportResult() {
        _uiState.update { it.copy(recheckImportResult = null) }
    }

    /**
     * Discovers the PC on the LAN and pulls the latest catalog .db over the
     * PTAGGDB1 protocol — no cable or manual file picking. The PC must be
     * running Price_Tag_Final.py with its WiFi receiver enabled.
     */
    fun pullCatalogFromPc() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(wifiState = WifiCatalogState.DISCOVERING, wifiProgress = 0f, wifiStatus = "")
            }
            val pairedPc = priceTagPairingManager.getPairedPc()
            val pc = pairedPc?.toPcInfo() ?: run {
                val pcs = LocalFileServer.discoverPcs()
                if (pcs.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            wifiState = WifiCatalogState.ERROR,
                            wifiStatus = "No PC found. Make sure the Price Tag app is open with WiFi receiver on, and you're on the same WiFi."
                        )
                    }
                    return@launch
                }
                pcs.first()
            }
            _uiState.update {
                it.copy(wifiState = WifiCatalogState.DOWNLOADING, wifiStatus = "Downloading from ${pc.name}…")
            }
            try {
                val dbBytes = LocalFileServer.pullCatalogDb(pc, pairedPc?.deviceToken) { received, total ->
                    val pct = if (total > 0) received.toFloat() / total else 0f
                    val mb = received / 1_048_576.0
                    _uiState.update {
                        it.copy(wifiProgress = pct, wifiStatus = String.format(java.util.Locale.US, "%.1f MB received…", mb))
                    }
                }
                val count = withContext(Dispatchers.IO) {
                    val tmp = File(appContext.cacheDir, "products_wifi.db")
                    tmp.writeBytes(dbBytes)
                    val c = tmp.inputStream().use { catalogRepository.updateCatalog(it) }
                    tmp.delete()
                    c
                }
                _uiState.update {
                    it.copy(
                        wifiState = WifiCatalogState.SUCCESS,
                        wifiProgress = 1f,
                        wifiStatus = "",
                        success = true,
                        catalogUpdateCount = count,
                        catalogCount = count
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(wifiState = WifiCatalogState.ERROR, wifiStatus = e.message ?: "Download failed")
                }
            }
        }
    }

    fun resetWifiState() {
        _uiState.update { it.copy(wifiState = WifiCatalogState.IDLE, wifiStatus = "", wifiProgress = 0f) }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun resetSuccess() {
        _uiState.update { it.copy(success = false, catalogUpdateCount = null) }
    }
}
