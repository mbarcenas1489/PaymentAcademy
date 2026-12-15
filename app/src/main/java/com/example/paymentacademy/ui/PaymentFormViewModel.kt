package com.example.paymentacademy.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.data.model.MemberTariffValue
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.MemberRepository
import com.example.paymentacademy.domain.PaymentDraft
import com.example.paymentacademy.domain.PaymentRepository
import com.example.paymentacademy.domain.PaymentSetting
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

data class PaymentFormUiState(
  val isLoading: Boolean = true,
  val isSaving: Boolean = false,
  val members: List<Member> = emptyList(),
  val concepts: List<Concept> = emptyList(),
  val paymentSetting: PaymentSetting = PaymentSetting(),
  val memberTariffs: Map<String, MemberTariffValue> = emptyMap(),
  val isSaved: Boolean = false,
  val savedPaymentId: String? = null,
  val memberError: String? = null,
  val conceptError: String? = null,
  val amountError: String? = null,
  val dateError: String? = null,
  val validFromError: String? = null,
  val validUntilError: String? = null,
  val message: String? = null,
)

class PaymentFormViewModel(
  private val paymentRepository: PaymentRepository,
  private val memberRepository: MemberRepository,
  private val conceptRepository: ConceptRepository? = null,
  autoLoad: Boolean = true,
) : ViewModel() {
  private val _uiState = MutableStateFlow(PaymentFormUiState())
  val uiState: StateFlow<PaymentFormUiState> = _uiState.asStateFlow()

  init {
    if (autoLoad) {
      loadInitialData()
    }
  }

  private fun loadInitialData() {
    viewModelScope.launch {
      runCatching {
        coroutineScope {
          val membersDeferred = async { memberRepository.getMembers() }
          val settingDeferred = async {
            runCatching { paymentRepository.getPaymentSetting() }.getOrDefault(PaymentSetting())
          }
          val tariffsDeferred = async {
            runCatching { memberRepository.getMemberTariffs() }.getOrDefault(emptyMap())
          }
          val conceptsDeferred = async {
            runCatching { conceptRepository?.getConcepts(onlyActive = false).orEmpty() }
              .getOrDefault(emptyList())
          }
          LoadedFormContext(
            members = membersDeferred.await(),
            setting = settingDeferred.await(),
            tariffs = tariffsDeferred.await(),
            concepts = conceptsDeferred.await(),
          )
        }
      }.onSuccess { loaded ->
        _uiState.value = PaymentFormUiState(
          isLoading = false,
          members = loaded.members,
          concepts = loaded.concepts,
          paymentSetting = loaded.setting,
          memberTariffs = loaded.tariffs,
        )
      }.onFailure { error ->
        _uiState.value = PaymentFormUiState(
          isLoading = false,
          message = error.message ?: "No fue posible cargar los miembros.",
        )
      }
    }
  }

  fun save(
    paymentId: String?,
    memberId: String?,
    conceptId: String?,
    requiresValidity: Boolean,
    amountText: String,
    pendingAmount: Double = 0.0,
    currency: String = CurrencyFormatter.CURRENCY_NIO,
    paidOn: String,
    paymentType: String,
    paymentMethod: String,
    validFrom: String?,
    validUntil: String?,
    reference: String,
    notes: String,
  ) {
    val amount = amountText.trim().replace(',', '.').toDoubleOrNull()
    val memberError = if (memberId.isNullOrBlank()) "Selecciona un miembro." else null
    val conceptError = if (conceptId.isNullOrBlank()) {
      "Selecciona un tipo de pago o concepto."
    } else null
    val amountError = if (amount == null || amount <= 0.0) "Ingresa un valor mayor que cero." else null
    val dateError = runCatching { LocalDate.parse(paidOn.trim()) }
      .exceptionOrNull()
      ?.let { "Usa una fecha válida." }

    val validFromDate = if (requiresValidity) {
      runCatching { LocalDate.parse(validFrom?.trim().orEmpty()) }.getOrNull()
    } else null
    val validUntilDate = if (requiresValidity) {
      runCatching { LocalDate.parse(validUntil?.trim().orEmpty()) }.getOrNull()
    } else null

    val validFromError = if (requiresValidity && validFromDate == null) {
      "Selecciona una fecha inicial válida."
    } else null
    val validUntilError = when {
      !requiresValidity -> null
      validUntilDate == null -> "Selecciona una fecha final válida."
      validFromDate != null && validUntilDate.isBefore(validFromDate) ->
        "La fecha final debe ser igual o posterior a la inicial."
      else -> null
    }

    if (
      memberError != null || conceptError != null || amountError != null || dateError != null ||
      validFromError != null || validUntilError != null
    ) {
      _uiState.update {
        it.copy(
          isLoading = false,
          memberError = memberError,
          conceptError = conceptError,
          amountError = amountError,
          dateError = dateError,
          validFromError = validFromError,
          validUntilError = validUntilError,
        )
      }
      return
    }

    val draft = PaymentDraft(
      memberId = requireNotNull(memberId),
      conceptId = conceptId,
      amount = requireNotNull(amount),
      pendingAmount = pendingAmount.coerceAtLeast(0.0),
      currency = CurrencyFormatter.normalizeCurrency(currency),
      paidOn = paidOn.trim(),
      paymentType = if (requiresValidity) "monthly_fee" else paymentType,
      paymentMethod = paymentMethod,
      validFrom = if (requiresValidity) validFrom?.trim() else null,
      validUntil = if (requiresValidity) validUntil?.trim() else null,
      reference = reference.trim().ifBlank { null },
      notes = notes.trim().ifBlank { null },
    )
    viewModelScope.launch {
      _uiState.update { it.copy(isSaving = true, message = null) }
      runCatching {
        if (paymentId == null) {
          paymentRepository.createPayment(draft)
        } else {
          paymentRepository.updatePayment(paymentId, draft)
          paymentId
        }
      }.onSuccess { savedPaymentId ->
        _uiState.update {
          it.copy(isSaving = false, isSaved = true, savedPaymentId = savedPaymentId)
        }
      }.onFailure { error ->
        _uiState.update {
          it.copy(
            isSaving = false,
            message = error.message ?: "No fue posible guardar el pago.",
          )
        }
      }
    }
  }

  fun messageShown() {
    _uiState.update { it.copy(message = null) }
  }

  private data class LoadedFormContext(
    val members: List<Member>,
    val setting: PaymentSetting,
    val tariffs: Map<String, MemberTariffValue>,
    val concepts: List<Concept>,
  )
}
