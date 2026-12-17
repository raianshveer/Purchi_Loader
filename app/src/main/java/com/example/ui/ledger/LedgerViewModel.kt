package com.example.ui.ledger

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ExtractedPurchiData
import com.example.data.LedgerDataSource
import com.example.data.LedgerEntryInput
import com.example.data.PurchiAiExtractor
import com.example.data.model.LedgerEntry
import com.example.data.model.WeightUnit
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface AiExtractionState {
    data object Idle : AiExtractionState
    data object Analyzing : AiExtractionState
    data class Success(val data: ExtractedPurchiData) : AiExtractionState
    data class Error(val message: String) : AiExtractionState
}

enum class SortOrder {
    DATE_NEWEST,
    DATE_OLDEST,
    NAME_AZ,
    AMOUNT_HIGHEST
}

data class LedgerSummary(
    val totalEntries: Int,
    val totalValue: Double,
    val weightSummaryText: String
)

data class LedgerDashboardData(
    val allEntries: List<LedgerEntry>,
    val filteredEntries: List<LedgerEntry>,
    val summary: LedgerSummary
)

class LedgerViewModel(
    appContext: Context,
    private val repository: LedgerDataSource,
    private val currentUserId: String
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedUnit = MutableStateFlow<WeightUnit?>(null)
    val selectedUnit: StateFlow<WeightUnit?> = _selectedUnit.asStateFlow()

    private val _sortOrder = MutableStateFlow(SortOrder.DATE_NEWEST)
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val aiExtractor = PurchiAiExtractor(appContext)
    private var aiJob: Job? = null

    private val _aiState = MutableStateFlow<AiExtractionState>(AiExtractionState.Idle)
    val aiState: StateFlow<AiExtractionState> = _aiState.asStateFlow()

    private val rawEntriesState: StateFlow<UiState<List<LedgerEntry>>> =
        repository.observeEntries(currentUserId)
            .map<List<LedgerEntry>, UiState<List<LedgerEntry>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                Log.w(TAG, "Error observing entries", rootError)
                emit(UiState.Error(rootError.localizedMessage ?: "Failed to load entries"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = UiState.Loading
            )

    val dashboardState: StateFlow<UiState<LedgerDashboardData>> = combine(
        rawEntriesState,
        _searchQuery,
        _selectedUnit,
        _sortOrder
    ) { rawState, query, unitFilter, sort ->
        when (rawState) {
            is UiState.Loading -> UiState.Loading
            is UiState.Error -> UiState.Error(rawState.message)
            is UiState.Success -> {
                val all = rawState.data
                val trimmedQuery = query.trim().lowercase()
                val filtered = all.filter { entry ->
                    val matchesUnit = unitFilter == null || entry.resolvedUnit == unitFilter
                    val matchesQuery = trimmedQuery.isEmpty() ||
                        entry.name.lowercase().contains(trimmedQuery) ||
                        entry.entryDate.contains(trimmedQuery) ||
                        (entry.notes?.lowercase()?.contains(trimmedQuery) == true)
                    matchesUnit && matchesQuery
                }
                val sorted = when (sort) {
                    SortOrder.DATE_NEWEST -> filtered
                    SortOrder.DATE_OLDEST -> filtered.sortedWith(
                        compareBy<LedgerEntry> { it.entryDate }
                            .thenBy { it.createdAt ?: Timestamp(0, 0) }
                    )
                    SortOrder.NAME_AZ -> filtered.sortedBy { it.name.lowercase() }
                    SortOrder.AMOUNT_HIGHEST -> filtered.sortedByDescending { it.totalAmount }
                }
                UiState.Success(
                    LedgerDashboardData(
                        allEntries = all,
                        filteredEntries = sorted,
                        summary = computeSummary(sorted)
                    )
                )
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = UiState.Loading
    )

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSelectedUnit(unit: WeightUnit?) {
        _selectedUnit.value = unit
    }

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    fun analyzePhoto(localPhotoPath: String, todayIsoDate: String) {
        aiJob?.cancel()
        aiJob = viewModelScope.launch {
            _aiState.value = AiExtractionState.Analyzing
            try {
                val result = aiExtractor.extractFromLocalFile(localPhotoPath, todayIsoDate)
                result.onSuccess { extracted ->
                    _aiState.value = AiExtractionState.Success(extracted)
                }.onFailure { err ->
                    _aiState.value = AiExtractionState.Error(
                        err.localizedMessage ?: "Could not read details from photo."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected AI extraction error", e)
                _aiState.value = AiExtractionState.Error(
                    e.localizedMessage ?: "Could not read details from photo."
                )
            }
        }
    }

    fun clearAiState() {
        aiJob?.cancel()
        aiJob = null
        _aiState.value = AiExtractionState.Idle
    }

    fun saveEntry(
        editingEntryId: String?,
        input: LedgerEntryInput,
        onResult: (Result<Unit>) -> Unit
    ) {
        if (_isSaving.value) return
        viewModelScope.launch {
            _isSaving.value = true
            try {
                val result = if (editingEntryId.isNullOrBlank()) {
                    repository.addEntry(currentUserId, input)
                } else {
                    repository.updateEntry(currentUserId, editingEntryId, input)
                }
                onResult(result)
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun deleteEntry(entryId: String, onResult: (Result<Unit>) -> Unit) {
        if (_isSaving.value) return
        viewModelScope.launch {
            _isSaving.value = true
            try {
                val result = repository.deleteEntry(currentUserId, entryId)
                onResult(result)
            } finally {
                _isSaving.value = false
            }
        }
    }

    private fun computeSummary(entries: List<LedgerEntry>): LedgerSummary {
        if (entries.isEmpty()) {
            return LedgerSummary(
                totalEntries = 0,
                totalValue = 0.0,
                weightSummaryText = "0 quintal"
            )
        }
        val totalValue = entries.sumOf { it.totalAmount }
        val groupedByUnit = entries.groupBy { it.resolvedUnit }
        val weightText = if (groupedByUnit.size == 1) {
            val (unit, list) = groupedByUnit.entries.first()
            "${formatDecimal(list.sumOf { it.weight })} ${unit.label}"
        } else {
            groupedByUnit.entries
                .sortedByDescending { it.value.size }
                .take(2)
                .joinToString(" + ") { (unit, list) ->
                    "${formatDecimal(list.sumOf { it.weight })} ${unit.label}"
                }
        }
        return LedgerSummary(
            totalEntries = entries.size,
            totalValue = totalValue,
            weightSummaryText = weightText
        )
    }

    private companion object {
        const val TAG = "LedgerVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
