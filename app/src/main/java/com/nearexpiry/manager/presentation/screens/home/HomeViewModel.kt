package com.nearexpiry.manager.presentation.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.domain.repository.ExpiryRepository
import com.nearexpiry.manager.domain.repository.ProjectRepository
import com.nearexpiry.manager.utils.ActiveProjectManager
import com.nearexpiry.manager.utils.ExpiryDateUtils
import com.nearexpiry.manager.utils.ItemNavigationContext
import com.nearexpiry.manager.utils.RecheckCodeStore
import com.nearexpiry.manager.utils.StockProjectClassifier
import com.nearexpiry.manager.utils.DamageProjectClassifier
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: ExpiryRepository,
    private val projectRepository: ProjectRepository,
    private val activeProjectManager: ActiveProjectManager,
    private val itemNavigationContext: ItemNavigationContext,
    private val recheckCodeStore: RecheckCodeStore
) : ViewModel() {

    data class HomeUiState(
        val totalRecords: Int = 0,
        val uniqueProducts: Int = 0,
        val totalQuantity: Double = 0.0,
        /** Dates before today only. */
        val expiredCount: Int = 0,
        /** Today only. */
        val expiringToday: Int = 0,
        /** Tomorrow through seven days from today, inclusive. */
        val expiring1to7Days: Int = 0,
        /** Eight through thirty days from today, inclusive. */
        val expiring8to30Days: Int = 0,
        /** All items expiring within 7 days from today (including expired), soonest first. */
        val expiringSoonItems: List<ExpiryItem> = emptyList(),
        /** Most recently scanned items, used by permanent Stock projects. */
        val recentScanItems: List<ExpiryItem> = emptyList(),
        /** Stock-only totals: entered Physical Qty plus Recheck Damage/Exp Qty. */
        val stockTotalQuantityByItem: Map<Long, Double> = emptyMap(),
        /** Aggregate Damage/Exp Qty from matching Recheck rows for scanned Stock items. */
        val stockDamageExpiryQuantity: Double = 0.0,
        val damageItemCount: Int = 0,
        val damageQuantity: Double = 0.0,
        val expiryItemCount: Int = 0,
        val expiryQuantity: Double = 0.0,
        val isDamageMode: Boolean = false,
        val isStockMode: Boolean = false,
        val activeProjectName: String = "",
        /** Colour tag of the active project (hex), used to tint the dashboard project name. */
        val activeProjectColorHex: String = "",
        val error: String? = null
    )

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    init {
        observeItems()
        observeActiveProjectName()
    }

    private fun observeActiveProjectName() {
        viewModelScope.launch {
            activeProjectManager.activeProjectIdFlow
                .catch { error ->
                    _uiState.update { it.copy(error = error.message ?: "Could not load the active project") }
                }
                .collect { id ->
                    // A project lookup can force Room to open or migrate an
                    // older on-device database after Home has already drawn.
                    // Keep the dashboard usable if that optional header lookup
                    // fails instead of letting the ViewModel coroutine crash.
                    runCatching { projectRepository.getProjectById(id) }
                        .onSuccess { project ->
                            _uiState.update {
                                it.copy(
                                    activeProjectName = project?.name ?: "",
                                    activeProjectColorHex = project?.colorHex ?: "",
                                    isStockMode = !DamageProjectClassifier.isDamageProject(project?.name) && StockProjectClassifier.isStockProject(
                                        project?.isStockMode == true, project?.name
                                    ),
                                    isDamageMode = DamageProjectClassifier.isDamageProject(project?.name)
                                )
                            }
                        }
                        .onFailure { error ->
                            _uiState.update {
                                it.copy(error = error.message ?: "Could not load the active project")
                            }
                        }
                }
        }
    }

    /**
     * Recomputes the dashboard whenever items change OR the active project
     * changes. flatMapLatest swaps to the new project's item stream on switch.
     */
    private fun observeItems() {
        viewModelScope.launch {
            activeProjectManager.activeProjectIdFlow
                .flatMapLatest { projectId ->
                    repository.getAllItems(projectId).map { items -> projectId to items }
                }
                .catch { e -> _uiState.update { it.copy(error = e.message) } }
                .collect { (projectId, allItems) ->
                    // Keep malformed legacy data or an edge-case date value
                    // from escaping this startup collector as a fatal
                    // ViewModel coroutine exception.
                    runCatching {
                        val today = LocalDate.now()

                        val project = projectRepository.getProjectById(projectId)
                        val isDamageProject = DamageProjectClassifier.isDamageProject(project?.name)
                        val isStockProject = !isDamageProject && StockProjectClassifier.isStockProject(
                            project?.isStockMode == true, project?.name
                        )
                        val recheckRowsByCode = if (isStockProject) {
                            recheckCodeStore.templateOrderedRows().associateBy { it.code }
                        } else {
                            emptyMap()
                        }
                        val stockDamageExpiryByItem = if (isStockProject) {
                            allItems.associate { item ->
                                val itemCode = recheckCodeStore.normalize(item.itemCode)
                                val barcode = recheckCodeStore.normalize(item.barcode)
                                item.id to (
                                    recheckRowsByCode[itemCode]?.damageExpiryQuantity
                                        ?: recheckRowsByCode[barcode]?.damageExpiryQuantity
                                        ?: 0.0
                                )
                            }
                        } else {
                            emptyMap()
                        }
                        val stockTotalQuantityByItem = if (isStockProject) {
                            allItems.associate { item ->
                                item.id to (item.quantity + (stockDamageExpiryByItem[item.id] ?: 0.0))
                            }
                        } else {
                            emptyMap()
                        }
                        val stockDamageExpiryQuantity = stockDamageExpiryByItem.values.sum()
                        val damageItems = allItems.filter { it.damageReason != null && !it.damageReason.equals("Expiry", ignoreCase = true) }
                        val expiryItems = allItems.filter { it.damageReason.equals("Expiry", ignoreCase = true) }
                        val totalRecords = allItems.size
                        val uniqueProducts = allItems.map { it.barcode }.distinct().size
                        val totalQuantity = if (isStockProject) {
                            stockTotalQuantityByItem.values.sum()
                        } else {
                            allItems.sumOf { it.quantity }
                        }
                        val tomorrow = today.plusDays(1)
                        val daySeven = today.plusDays(7)
                        val dayEight = today.plusDays(8)
                        val dayThirty = today.plusDays(30)
                        val dates = allItems.associateWith { ExpiryDateUtils.parseOrNull(it.expiryDate) }

                        val expiredCount = allItems.count { dates[it]?.isBefore(today) == true }
                        val expiringToday = allItems.count { dates[it] == today }
                        val expiring1to7Days = allItems.count {
                            val date = dates[it]
                            date != null && !date.isBefore(tomorrow) && !date.isAfter(daySeven)
                        }
                        val expiring8to30Days = allItems.count {
                            val date = dates[it]
                            date != null && !date.isBefore(dayEight) && !date.isAfter(dayThirty)
                        }

                        // Items requiring attention through the next seven days,
                        // including already-expired records, shown soonest first.
                        val expiringSoonItems = allItems
                            .filter { date ->
                                val expiry = dates[date]
                                expiry != null && !expiry.isAfter(daySeven)
                            }
                            .sortedBy { dates[it] }
                        val recentScanItems = allItems.sortedByDescending { it.createdAt }.take(20)

                        _uiState.update {
                            it.copy(
                                totalRecords = totalRecords,
                                uniqueProducts = uniqueProducts,
                                totalQuantity = totalQuantity,
                                expiredCount = expiredCount,
                                expiringToday = expiringToday,
                                expiring1to7Days = expiring1to7Days,
                                expiring8to30Days = expiring8to30Days,
                                expiringSoonItems = expiringSoonItems,
                                recentScanItems = recentScanItems,
                                stockTotalQuantityByItem = stockTotalQuantityByItem,
                                stockDamageExpiryQuantity = stockDamageExpiryQuantity,
                                damageItemCount = damageItems.size,
                                damageQuantity = damageItems.sumOf { it.quantity },
                                expiryItemCount = expiryItems.size,
                                expiryQuantity = expiryItems.sumOf { it.quantity },
                                isDamageMode = isDamageProject,
                                isStockMode = isStockProject,
                                error = null
                            )
                        }
                    }.onFailure { error ->
                        _uiState.update {
                            it.copy(error = error.message ?: "Could not load dashboard data")
                        }
                    }
                }
        }
    }

    /** Sets swipe order in Detail to match the current Home list. */
    fun prepareItemNavigation() {
        val state = _uiState.value
        val items = if (state.isStockMode || state.isDamageMode) state.recentScanItems else state.expiringSoonItems
        itemNavigationContext.set(items.map { it.id })
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
}
