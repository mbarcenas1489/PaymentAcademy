package com.example.paymentacademy.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.ConceptSaleDraft
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.MemberRepository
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
import kotlin.math.roundToInt

data class ConceptSaleFormUiState(
  val isLoading: Boolean = true,
  val isSaving: Boolean = false,
  val members: List<Member> = emptyList(),
  val genericMember: Member? = null,
  val concepts: List<Concept> = emptyList(),
  val organizationRole: OrganizationRole = OrganizationRole.STAFF,
  val isSaved: Boolean = false,
  val savedPaymentId: String? = null,
  val memberError: String? = null,
  val customerNameError: String? = null,
  val conceptError: String? = null,
  val quantityError: String? = null,
  val unitPriceError: String? = null,
  val amountPaidError: String? = null,
  val dateError: String? = null,
  val message: String? = null,
)

class ConceptSaleFormViewModel(
  private val paymentRepository: PaymentRepository,
  private val memberRepository: MemberRepository,
  private val conceptRepository: ConceptRepository,
  autoLoadCatalog: Boolean = true,
) : ViewModel() {
  private val _uiState = MutableStateFlow(ConceptSaleFormUiState())
  val uiState: StateFlow<ConceptSaleFormUiState> = _uiState.asStateFlow()

  init {
    if (autoLoadCatalog) {
      reloadCatalog()
    }
  }

  fun reloadCatalog() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true) }
      runCatching {
        coroutineScope {
          val membersDeferred = async { memberRepository.getMembers() }
          val genericDeferred = async {
            runCatching { memberRepository.ensureGenericMember() }.getOrNull()
          }
          val conceptsDeferred = async { conceptRepository.getConcepts(onlyActive = false) }
          val roleDeferred = async {
            runCatching { paymentRepository.getCurrentOrganizationRole() }
              .getOrDefault(OrganizationRole.STAFF)
          }
          LoadedSaleCatalog(
            members = membersDeferred.await(),
            genericMember = genericDeferred.await(),
            concepts = conceptsDeferred.await(),
            role = roleDeferred.await(),
          )
        }
      }.onSuccess { loaded ->
        _uiState.update {
          it.copy(
            isLoading = false,
            members = loaded.members,
            genericMember = loaded.genericMember,
            concepts = loaded.concepts,
            organizationRole = loaded.role,
          )
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isLoading = false,
            message = error.message ?: "No fue posible cargar los datos de venta.",
          )
        }
      }
    }
  }

  fun save(
    paymentId: String?,
    useGenericCustomer: Boolean,
    selectedMemberId: String?,
    customerNameText: String,
    selectedConceptId: String?,
    currency: String,
    quantityText: String,
    unitPriceText: String,
    amountPaidText: String,
    paidOnText: String,
    paymentMethod: String,
    referenceText: String,
    notesText: String,
  ) {
    val cleanCustomerName = customerNameText.trim()
    val quantity = quantityText.trim().toIntOrNull()
    val unitPrice = unitPriceText.trim().replace(',', '.').toDoubleOrNull()
    val amountPaid = amountPaidText.trim().replace(',', '.').toDoubleOrNull()

    val memberError = if (!useGenericCustomer && selectedMemberId.isNullOrBlank()) {
      "Selecciona un miembro."
    } else null
    val conceptError = if (selectedConceptId.isNullOrBlank()) {
      "Selecciona un concepto."
    } else null
    val quantityError = if (quantity == null || quantity <= 0) {
      "Ingresa una cantidad mayor que cero."
    } else null
    val unitPriceError = if (unitPrice == null || unitPrice <= 0.0) {
      "Ingresa un precio unitario mayor que cero."
    } else null

    val totalSale = if (quantity != null && quantity > 0 && unitPrice != null && unitPrice > 0.0) {
      roundMoney(quantity * unitPrice)
    } else null

    val amountPaidError = when {
      amountPaid == null || amountPaid <= 0.0 -> "Ingresa un abono mayor que cero."
      totalSale != null && amountPaid > totalSale + 0.005 ->
        "El abono no puede superar el total (${CurrencyFormatter.formatCurrency(totalSale, currency)})."
      else -> null
    }

    val pendingAmount = if (totalSale != null && amountPaid != null) {
      roundMoney((totalSale - amountPaid).coerceAtLeast(0.0))
    } else 0.0

    val customerNameError =
      if (useGenericCustomer && pendingAmount > 0.0 && cleanCustomerName.isBlank()) {
        "El nombre del comprador es obligatorio cuando queda saldo pendiente."
      } else null

    val dateError = runCatching { LocalDate.parse(paidOnText.trim()) }
      .exceptionOrNull()
      ?.let { "Selecciona una fecha válida." }

    if (
      memberError != null ||
      customerNameError != null ||
      conceptError != null ||
      quantityError != null ||
      unitPriceError != null ||
      amountPaidError != null ||
      dateError != null
    ) {
      _uiState.update {
        it.copy(
          memberError = memberError,
          customerNameError = customerNameError,
          conceptError = conceptError,
          quantityError = quantityError,
          unitPriceError = unitPriceError,
          amountPaidError = amountPaidError,
          dateError = dateError,
        )
      }
      return
    }

    viewModelScope.launch {
      _uiState.update {
        it.copy(
          isSaving = true,
          memberError = null,
          customerNameError = null,
          conceptError = null,
          quantityError = null,
          unitPriceError = null,
          amountPaidError = null,
          dateError = null,
          message = null,
        )
      }
      runCatching {
        val targetMemberId = if (useGenericCustomer) {
          val ensured = _uiState.value.genericMember ?: memberRepository.ensureGenericMember()
          ensured.id
        } else {
          requireNotNull(selectedMemberId)
        }
        val draft = ConceptSaleDraft(
          memberId = targetMemberId,
          conceptId = requireNotNull(selectedConceptId),
          quantity = requireNotNull(quantity),
          unitPrice = roundMoney(requireNotNull(unitPrice)),
          amountPaid = roundMoney(requireNotNull(amountPaid)),
          pendingAmount = pendingAmount,
          currency = CurrencyFormatter.normalizeCurrency(currency),
          paidOn = paidOnText.trim(),
          paymentMethod = paymentMethod,
          customerName = if (useGenericCustomer) cleanCustomerName.ifBlank { null } else null,
          reference = referenceText.trim().ifBlank { null },
          notes = notesText.trim().ifBlank { null },
        )
        if (paymentId == null) {
          paymentRepository.createConceptSale(draft)
        } else {
          paymentRepository.updateConceptSale(paymentId, draft)
          paymentId
        }
      }.onSuccess { savedId ->
        _uiState.update {
          it.copy(isSaving = false, isSaved = true, savedPaymentId = savedId)
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isSaving = false,
            message = error.message ?: "No fue posible guardar la venta.",
          )
        }
      }
    }
  }

  fun messageShown() {
    _uiState.update { it.copy(message = null) }
  }

  private fun roundMoney(value: Double): Double = (value * 100.0).roundToInt() / 100.0

  private data class LoadedSaleCatalog(
    val members: List<Member>,
    val genericMember: Member?,
    val concepts: List<Concept>,
    val role: OrganizationRole,
  )
}

class ConceptSaleFormViewModelFactory(
  private val paymentRepository: PaymentRepository,
  private val memberRepository: MemberRepository,
  private val conceptRepository: ConceptRepository,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T =
    ConceptSaleFormViewModel(paymentRepository, memberRepository, conceptRepository) as T
}
