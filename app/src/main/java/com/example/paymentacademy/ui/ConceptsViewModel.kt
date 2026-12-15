package com.example.paymentacademy.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.domain.ConceptDraft
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.OrganizationRole
import com.example.paymentacademy.domain.PaymentRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConceptsUiState(
  val isLoading: Boolean = false,
  val concepts: List<Concept> = emptyList(),
  val organizationRole: OrganizationRole = OrganizationRole.STAFF,
  val message: String? = null,
)

class ConceptsViewModel(
  private val conceptRepository: ConceptRepository,
  private val paymentRepository: PaymentRepository? = null,
) : ViewModel() {
  private val _uiState = MutableStateFlow(ConceptsUiState())
  val uiState: StateFlow<ConceptsUiState> = _uiState.asStateFlow()

  init {
    refresh()
  }

  fun refresh() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching { loadData() }
        .onSuccess { (concepts, role) ->
          _uiState.update {
            it.copy(
              isLoading = false,
              concepts = concepts,
              organizationRole = role,
            )
          }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isLoading = false,
              message = error.message ?: "No fue posible cargar los conceptos.",
            )
          }
        }
    }
  }

  fun createConcept(draft: ConceptDraft) {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        conceptRepository.createConcept(draft)
        loadData()
      }.onSuccess { (concepts, role) ->
        _uiState.update {
          it.copy(
            isLoading = false,
            concepts = concepts,
            organizationRole = role,
            message = "Concepto guardado correctamente.",
          )
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible guardar el concepto.",
          )
        }
      }
    }
  }

  fun updateConcept(conceptId: String, draft: ConceptDraft) {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        conceptRepository.updateConcept(conceptId, draft)
        loadData()
      }.onSuccess { (concepts, role) ->
        _uiState.update {
          it.copy(
            isLoading = false,
            concepts = concepts,
            organizationRole = role,
            message = "Concepto actualizado.",
          )
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible actualizar el concepto.",
          )
        }
      }
    }
  }

  fun toggleConceptActive(concept: Concept) {
    updateConcept(
      conceptId = concept.id,
      draft = ConceptDraft(
        name = concept.name,
        kind = concept.kind,
        defaultPriceNio = concept.defaultPriceNio,
        defaultPriceUsd = concept.defaultPriceUsd,
        isActive = !concept.isActive,
      ),
    )
  }

  fun deleteConcept(conceptId: String) {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        conceptRepository.deleteConcept(conceptId)
        loadData()
      }.onSuccess { (concepts, role) ->
        _uiState.update {
          it.copy(
            isLoading = false,
            concepts = concepts,
            organizationRole = role,
            message = "Concepto dado de baja.",
          )
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible eliminar el concepto.",
          )
        }
      }
    }
  }

  fun messageShown() {
    _uiState.update { it.copy(message = null) }
  }

  private suspend fun loadData(): Pair<List<Concept>, OrganizationRole> = coroutineScope {
    val conceptsDeferred = async { conceptRepository.getConcepts(onlyActive = false) }
    val roleDeferred = async {
      runCatching { paymentRepository?.getCurrentOrganizationRole() ?: OrganizationRole.OWNER }
        .getOrDefault(OrganizationRole.STAFF)
    }
    conceptsDeferred.await() to roleDeferred.await()
  }
}

class ConceptsViewModelFactory(
  private val conceptRepository: ConceptRepository,
  private val paymentRepository: PaymentRepository? = null,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T =
    ConceptsViewModel(conceptRepository, paymentRepository) as T
}
