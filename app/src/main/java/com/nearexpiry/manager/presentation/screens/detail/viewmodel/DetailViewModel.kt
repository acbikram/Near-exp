package com.nearexpiry.manager.presentation.screens.detail.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nearexpiry.manager.data.local.entity.toEntity
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.domain.model.Project
import com.nearexpiry.manager.domain.repository.ExpiryRepository
import com.nearexpiry.manager.domain.repository.ProjectRepository
import com.nearexpiry.manager.presentation.components.EditableUnitTypes
import com.nearexpiry.manager.utils.DamageProjectClassifier
import com.nearexpiry.manager.utils.RecheckCodeStore
import com.nearexpiry.manager.utils.StockProjectClassifier
import com.nearexpiry.manager.utils.normalizeAsciiDigits
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val MIN_QUANTITY = 0.01
private const val MAX_QUANTITY = 99_999.0

@HiltViewModel
class DetailViewModel @Inject constructor(
    private val repository: ExpiryRepository,
    private val projectRepository: ProjectRepository,
    private val itemNavigationContext: com.nearexpiry.manager.utils.ItemNavigationContext,
    private val recheckCodeStore: RecheckCodeStore
) : ViewModel() {

    data class DetailUiState(
        val item: ExpiryItem? = null,
        val projectName: String = "",
        val isStockMode: Boolean = false,
        /** Existing Damage/Exp Qty resolved from the matching Recheck template row. */
        val damageExpiryQuantity: Double = 0.0,
        val expiryDate: String = "",
        /** Editable UOM / Unit Type; preserves original unit until explicitly changed. */
        val unitText: String = "",
        val unitModified: Boolean = false,
        /** Raw text shown in the quantity field, kept separate from the validated value. */
        val quantityText: String = "0",
        /** Non-null while [quantityText] is not a valid 1..99999 quantity; blocks saving. */
        val quantityError: String? = null,
        val error: String? = null,
        val navigateBack: Boolean = false,
        val isLoading: Boolean = false,
        val isSaving: Boolean = false,
        /** Sr No. — this item's rank by scan order within its project, 1-based. */
        val srNo: Int? = null,
        /** Whether swipe left/right has somewhere to go, for the swipe hint UI. */
        val hasNext: Boolean = false,
        val hasPrevious: Boolean = false,
        /** Projects available as a destination for the open item. */
        val otherProjects: List<Project> = emptyList(),
        val showMoveDialog: Boolean = false
    )

    private val _uiState = MutableStateFlow(DetailUiState())
    val uiState: StateFlow<DetailUiState> = _uiState.asStateFlow()

    fun loadItem(itemId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val item = repository.getItemById(itemId)
                val srNo = item?.let {
                    repository.getSerialNumber(it.projectId, it.effectiveOrder, it.id)
                }
                val project = item?.let { projectRepository.getProjectById(it.projectId) }
                val projectName = project?.name.orEmpty()
                val isStockMode = !DamageProjectClassifier.isDamageProject(project?.name) &&
                    StockProjectClassifier.isStockProject(project?.isStockMode == true, project?.name)
                val damageExpiryQuantity = if (isStockMode && item != null) {
                    recheckCodeStore.matchingTemplateRow(item.itemCode, item.barcode)?.damageExpiryQuantity ?: 0.0
                } else {
                    0.0
                }
                _uiState.update {
                    it.copy(
                        item = item,
                        projectName = projectName,
                        isStockMode = isStockMode,
                        damageExpiryQuantity = damageExpiryQuantity,
                        expiryDate = item?.expiryDate ?: "",
                        unitText = EditableUnitTypes.normalizedOrNull(item?.unit.orEmpty()) ?: item?.unit ?: "PCS",
                        unitModified = false,
                        quantityText = (item?.quantity ?: 0.0).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() },
                        quantityError = null,
                        isLoading = false,
                        srNo = srNo,
                        hasNext = itemNavigationContext.nextOf(itemId) != null,
                        hasPrevious = itemNavigationContext.previousOf(itemId) != null
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message, isLoading = false) }
            }
        }
    }

    /** Swipe left: moves to the next item in the list the user was browsing. No-op at the end. */
    fun goToNext() {
        val currentId = _uiState.value.item?.id ?: return
        val nextId = itemNavigationContext.nextOf(currentId) ?: return
        loadItem(nextId)
    }

    /** Swipe right: moves to the previous item. No-op at the start. */
    fun goToPrevious() {
        val currentId = _uiState.value.item?.id ?: return
        val prevId = itemNavigationContext.previousOf(currentId) ?: return
        loadItem(prevId)
    }

    fun updateExpiryDate(date: String) {
        _uiState.update { it.copy(expiryDate = date) }
    }

    fun updateUnit(value: String) {
        EditableUnitTypes.normalizedOrNull(value)?.let { allowedUnit ->
            _uiState.update { it.copy(unitText = allowedUnit, unitModified = true) }
        }
    }

    fun updateQuantity(rawText: String) {
        val normalized = rawText.normalizeAsciiDigits()
        // Allow ASCII digits and at most one decimal point
        if (normalized.count { char -> char == '.' } > 1 || !normalized.all { char -> char in '0'..'9' || char == '.' }) {
            return
        }
        val parsed = normalized.toDoubleOrNull()
        val error = when {
            normalized.isEmpty() -> "Quantity is required"
            parsed == null || !parsed.isFinite() || parsed < MIN_QUANTITY || parsed > MAX_QUANTITY ->
                "Quantity must be between $MIN_QUANTITY and $MAX_QUANTITY"
            else -> null
        }
        _uiState.update { it.copy(quantityText = normalized, quantityError = error) }
    }

    fun saveChanges() {
        val current = _uiState.value
        val existing = current.item ?: return
        val quantity = current.quantityText.normalizeAsciiDigits().toDoubleOrNull()
        if (current.quantityError != null || quantity == null || !quantity.isFinite()) {
            _uiState.update {
                it.copy(
                    quantityError = it.quantityError
                        ?: "Quantity must be between $MIN_QUANTITY and $MAX_QUANTITY"
                )
            }
            return
        }

        val savedUnit = if (!current.unitModified) {
            existing.unit
        } else {
            val selected = EditableUnitTypes.normalizedOrNull(current.unitText) ?: "PCS"
            if (selected == "KG" && existing.unit.equals("KGS", ignoreCase = true)) existing.unit else selected
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                val updatedItem = existing.copy(
                    expiryDate = current.expiryDate,
                    quantity = quantity,
                    unit = savedUnit,
                    updatedAt = System.currentTimeMillis()
                )
                repository.updateItem(updatedItem.toEntity())
                _uiState.update { it.copy(navigateBack = true, isSaving = false) }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message, isSaving = false) }
            }
        }
    }

    fun requestMove() {
        val item = _uiState.value.item ?: return
        viewModelScope.launch {
            try {
                val targets = projectRepository.getAllProjectsOnce().filter { it.id != item.projectId }
                _uiState.update { it.copy(otherProjects = targets, showMoveDialog = true) }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message) }
            }
        }
    }

    fun dismissMoveDialog() {
        _uiState.update { it.copy(showMoveDialog = false) }
    }

    /** Moves the open item using the repository's transaction-safe merge behavior. */
    fun moveItem(targetProjectId: Long) {
        val item = _uiState.value.item ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                projectRepository.moveItemsToProject(
                    itemIds = listOf(item.id),
                    targetProjectId = targetProjectId,
                    mergeMode = com.nearexpiry.manager.domain.model.MergeMode.ADD
                )
                _uiState.update { it.copy(showMoveDialog = false, navigateBack = true, isSaving = false) }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message, isSaving = false) }
            }
        }
    }

    fun deleteItem() {
        val item = _uiState.value.item ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                repository.deleteItem(item)
                _uiState.update { it.copy(navigateBack = true, isSaving = false) }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message, isSaving = false) }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
}
