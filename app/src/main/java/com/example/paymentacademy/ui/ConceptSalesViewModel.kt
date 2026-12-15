package com.example.paymentacademy.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.PaymentSummary
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.InstallmentDraft
import com.example.paymentacademy.domain.OrganizationRole
import com.example.paymentacademy.domain.PaymentRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

data class ConceptSalesUiState(
  val isLoading: Boolean = false,
  val fromDate: LocalDate = LocalDate.now().withDayOfMonth(1),
  val toDate: LocalDate = LocalDate.now().withDayOfMonth(LocalDate.now().lengthOfMonth()),
  val selectedConceptId: String? = null,
  val concepts: List<Concept> = emptyList(),
  val sales: List<PaymentSummary> = emptyList(),
  val organizationRole: OrganizationRole = OrganizationRole.STAFF,
  val message: String? = null,
)

class ConceptSalesViewModel(
  private val paymentRepository: PaymentRepository,
  private val conceptRepository: ConceptRepository,
) : ViewModel() {
  private val _uiState = MutableStateFlow(ConceptSalesUiState(isLoading = true))
  val uiState: StateFlow<ConceptSalesUiState> = _uiState.asStateFlow()

  init {
    refresh()
  }

  fun refresh() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching { loadSales() }
        .onSuccess { (sales, concepts, role) ->
          _uiState.update {
            it.copy(
              isLoading = false,
              sales = sales,
              concepts = concepts,
              organizationRole = role,
            )
          }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isLoading = false,
              message = error.message ?: "No fue posible cargar las ventas.",
            )
          }
        }
    }
  }

  fun setFilters(fromDate: LocalDate, toDate: LocalDate, conceptId: String?) {
    if (toDate.isBefore(fromDate)) {
      _uiState.update { it.copy(message = "La fecha final no puede ser anterior a la inicial.") }
      return
    }
    _uiState.update {
      it.copy(fromDate = fromDate, toDate = toDate, selectedConceptId = conceptId)
    }
    refresh()
  }

  fun registerInstallment(
    payment: PaymentSummary,
    installmentAmount: Double,
    onCompleted: (PaymentSummary) -> Unit = {},
  ) {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        val updated = paymentRepository.registerInstallment(
          payment,
          InstallmentDraft(
            paymentId = payment.id,
            installmentAmount = installmentAmount,
            paidOn = LocalDate.now().toString(),
            paymentMethod = payment.paymentMethod,
          ),
        )
        loadSales() to updated
      }.onSuccess { (loaded, updated) ->
        val (sales, concepts, role) = loaded
        _uiState.update {
          it.copy(
            isLoading = false,
            sales = sales,
            concepts = concepts,
            organizationRole = role,
            message = if (updated.pendingAmount <= 0.0) {
              "¡Abono registrado! El saldo pendiente ha quedado en ${CurrencyFormatter.formatCurrency(0.0, updated.currency)}."
            } else {
              "Abono registrado correctamente."
            },
          )
        }
        onCompleted(updated)
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible registrar el abono.",
          )
        }
      }
    }
  }

  fun deleteSale(paymentId: String) {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        paymentRepository.deletePayment(paymentId)
        loadSales()
      }.onSuccess { (sales, concepts, role) ->
        _uiState.update {
          it.copy(
            isLoading = false,
            sales = sales,
            concepts = concepts,
            organizationRole = role,
            message = "Venta eliminada correctamente.",
          )
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible eliminar la venta.",
          )
        }
      }
    }
  }

  fun messageShown() {
    _uiState.update { it.copy(message = null) }
  }

  private suspend fun loadSales(): Triple<List<PaymentSummary>, List<Concept>, OrganizationRole> =
    coroutineScope {
      val current = _uiState.value
      val salesDeferred = async {
        paymentRepository.getPayments(
          fromDate = current.fromDate.toString(),
          toDate = current.toDate.toString(),
          onlyConceptSales = true,
          conceptId = current.selectedConceptId,
        )
      }
      val conceptsDeferred = async { conceptRepository.getConcepts(onlyActive = false) }
      val roleDeferred = async {
        runCatching { paymentRepository.getCurrentOrganizationRole() }
          .getOrDefault(OrganizationRole.STAFF)
      }
      Triple(salesDeferred.await(), conceptsDeferred.await(), roleDeferred.await())
    }
}

class ConceptSalesViewModelFactory(
  private val paymentRepository: PaymentRepository,
  private val conceptRepository: ConceptRepository,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T =
    ConceptSalesViewModel(paymentRepository, conceptRepository) as T
}
