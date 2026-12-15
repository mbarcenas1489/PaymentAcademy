package com.example.paymentacademy

import android.app.Activity
import android.app.DatePickerDialog
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.data.model.MemberTariffValue
import com.example.paymentacademy.data.remote.SupabaseProvider
import com.example.paymentacademy.data.repository.SupabaseConceptRepository
import com.example.paymentacademy.data.repository.SupabaseMemberRepository
import com.example.paymentacademy.data.repository.SupabasePaymentRepository
import com.example.paymentacademy.databinding.ActivityPaymentFormBinding
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.PaymentSetting
import com.example.paymentacademy.receipt.PaymentReceiptData
import com.example.paymentacademy.receipt.PaymentReceiptSharer
import com.example.paymentacademy.ui.MemberSelectionAdapter
import com.example.paymentacademy.ui.PaymentFormUiState
import com.example.paymentacademy.ui.PaymentFormViewModel
import com.example.paymentacademy.ui.PaymentFormViewModelFactory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.time.LocalDate

class PaymentFormActivity : AppCompatActivity() {
  private lateinit var binding: ActivityPaymentFormBinding
  private val viewModel: PaymentFormViewModel by viewModels {
    PaymentFormViewModelFactory(
      SupabasePaymentRepository(SupabaseProvider.client, applicationContext),
      SupabaseMemberRepository(SupabaseProvider.client, applicationContext),
      SupabaseConceptRepository(SupabaseProvider.client, applicationContext),
    )
  }
  private val paymentId: String? by lazy { intent.getStringExtra(EXTRA_PAYMENT_ID) }
  private val lockedMemberId: String? by lazy { intent.getStringExtra(EXTRA_MEMBER_ID) }
  private val initialConceptId: String? by lazy { intent.getStringExtra(EXTRA_CONCEPT_ID) }
  private val initialPaymentType: String? by lazy { intent.getStringExtra(EXTRA_PAYMENT_TYPE) }

  private var currentStep = STEP_MEMBER
  private var allMembers: List<Member> = emptyList()
  private var availableConcepts: List<Concept> = emptyList()
  private var selectedMember: Member? = null
  private var selectedConcept: Concept? = null
  private var initialConceptApplied = false
  private var membersLoaded = false
  private var savedDialogVisible = false
  private var savedPaymentId: String? = null
  private var paymentSetting: PaymentSetting = PaymentSetting()
  private var memberTariffs: Map<String, MemberTariffValue> = emptyMap()
  private var selectedCurrency: String = CurrencyFormatter.CURRENCY_NIO
  private var defaultAmountApplied = false
  private val memberAdapter = MemberSelectionAdapter(::selectMember)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    binding = ActivityPaymentFormBinding.inflate(layoutInflater)
    setContentView(binding.root)
    ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }

    binding.formTitle.setText(
      if (paymentId == null) R.string.new_payment_title else R.string.edit_payment_title,
    )
    binding.membersList.layoutManager = LinearLayoutManager(this)
    binding.membersList.adapter = memberAdapter
    populateExistingPayment()
    configureCurrencySelector()
    configureMethodDropdown()
    configureDatePickers()
    configureNavigation()
    binding.memberSearchInput.doAfterTextChanged { filterMembers(it?.toString().orEmpty()) }
    binding.amountInput.doAfterTextChanged { updatePartialPaymentBanner() }
    binding.monthlyTariffLabel.setOnClickListener {
      expectedTargetAmount()?.let { binding.amountInput.setText(plainAmount(it)) }
    }
    binding.cancelButton.setOnClickListener { finish() }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect(::render)
      }
    }
    showStep(activeSteps().first())
  }

  private fun isMonthlyFeeSelected(): Boolean = selectedConcept?.isMonthlyFee == true

  private fun activeSteps(): List<Int> = buildList {
    if (lockedMemberId == null) add(STEP_MEMBER)
    add(STEP_DETAILS)
    if (isMonthlyFeeSelected()) add(STEP_VALIDITY)
    add(STEP_OPTIONAL)
  }

  private fun configureCurrencySelector() = with(binding) {
    val initialButtonId = if (selectedCurrency == CurrencyFormatter.CURRENCY_USD) {
      R.id.currency_usd_button
    } else {
      R.id.currency_nio_button
    }
    currencyToggleGroup.check(initialButtonId)
    applyCurrencyUi()

    currencyToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) return@addOnButtonCheckedListener
      val previousCurrency = selectedCurrency
      val newCurrency = if (checkedId == R.id.currency_usd_button) {
        CurrencyFormatter.CURRENCY_USD
      } else {
        CurrencyFormatter.CURRENCY_NIO
      }
      if (previousCurrency == newCurrency) return@addOnButtonCheckedListener
      val currentVal = parseAmount()
      val previousDefault = expectedTargetAmount(previousCurrency)
      selectedCurrency = newCurrency
      applyCurrencyUi()
      val newDefault = expectedTargetAmount(newCurrency)
      if (newDefault != null && (currentVal == null || currentVal == previousDefault)) {
        amountInput.setText(plainAmount(newDefault))
      }
      updatePartialPaymentBanner()
    }
  }

  private fun applyCurrencyUi() = with(binding) {
    amountLayout.prefixText = "${CurrencyFormatter.currencySymbol(selectedCurrency)} "
    val expected = expectedTargetAmount()
    if (isMonthlyFeeSelected() && expected != null) {
      monthlyTariffLabel.visibility = View.VISIBLE
      val hasCustom = hasMemberCustomTariff(selectedCurrency)
      val badgeLabel = if (hasCustom) "Tarifa Miembro" else "Tarifa Global"
      monthlyTariffLabel.text =
        "$badgeLabel: ${CurrencyFormatter.formatCurrency(expected, selectedCurrency)}"
    } else if (expected != null) {
      monthlyTariffLabel.visibility = View.VISIBLE
      monthlyTariffLabel.text =
        "Precio sugerido: ${CurrencyFormatter.formatCurrency(expected, selectedCurrency)}"
    } else {
      monthlyTariffLabel.visibility = View.GONE
    }
  }

  private fun hasMemberCustomTariff(
    currency: String = selectedCurrency,
    member: Member? = selectedMember,
  ): Boolean = member?.id?.let { memberTariffs[it]?.monthlyTariffFor(currency) != null } == true

  private fun expectedMonthlyAmount(
    currency: String = selectedCurrency,
    member: Member? = selectedMember,
  ): Double = member?.id?.let { memberTariffs[it]?.monthlyTariffFor(currency) }
    ?: paymentSetting.monthlyTariffFor(currency)

  private fun expectedTargetAmount(
    currency: String = selectedCurrency,
    member: Member? = selectedMember,
    concept: Concept? = selectedConcept,
  ): Double? {
    val activeConcept = concept
    return if (activeConcept?.isMonthlyFee == true) {
      expectedMonthlyAmount(currency, member)
    } else {
      activeConcept?.defaultPriceFor(currency)
    }
  }

  private fun plainAmount(value: Double): String =
    value.toBigDecimal().stripTrailingZeros().toPlainString()

  private fun configureNavigation() {
    binding.previousButton.setOnClickListener {
      val steps = activeSteps()
      val idx = steps.indexOf(currentStep)
      if (idx > 0) showStep(steps[idx - 1])
    }
    binding.nextButton.setOnClickListener {
      if (!validateStep(currentStep)) return@setOnClickListener
      val steps = activeSteps()
      val idx = steps.indexOf(currentStep)
      if (idx in 0 until steps.lastIndex) {
        showStep(steps[idx + 1])
      }
    }
    binding.savePaymentButton.setOnClickListener { savePayment() }
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        val steps = activeSteps()
        val idx = steps.indexOf(currentStep)
        if (idx > 0) showStep(steps[idx - 1]) else finish()
      }
    })
  }

  private fun showStep(step: Int) = with(binding) {
    val steps = activeSteps()
    currentStep = if (step in steps) step else steps.first()
    stepMemberContainer.visibility = if (currentStep == STEP_MEMBER) View.VISIBLE else View.GONE
    stepDetailsContainer.visibility = if (currentStep == STEP_DETAILS) View.VISIBLE else View.GONE
    stepValidityContainer.visibility = if (currentStep == STEP_VALIDITY) View.VISIBLE else View.GONE
    stepOptionalContainer.visibility = if (currentStep == STEP_OPTIONAL) View.VISIBLE else View.GONE
    refreshStepControls()
    if (currentStep == STEP_OPTIONAL) updateReview()
  }

  private fun refreshStepControls() = with(binding) {
    val steps = activeSteps()
    if (currentStep !in steps) {
      currentStep = steps.first()
    }
    val idx = steps.indexOf(currentStep).coerceAtLeast(0)
    val visibleStep = idx + 1
    val totalVisible = steps.size
    previousButton.visibility = if (idx == 0) View.INVISIBLE else View.VISIBLE
    nextButton.visibility = if (idx == steps.lastIndex) View.GONE else View.VISIBLE
    savePaymentButton.visibility = if (idx == steps.lastIndex) View.VISIBLE else View.GONE
    stepProgress.max = totalVisible
    stepIndicator.text = getString(R.string.step_of, visibleStep, totalVisible)
    stepProgress.setProgressCompat(visibleStep, true)
  }

  private fun validateStep(step: Int): Boolean = when (step) {
    STEP_MEMBER -> {
      val valid = selectedMember != null
      binding.memberSearchLayout.error = if (valid) null else getString(R.string.select_member_error)
      if (!valid) binding.membersList.scrollToPosition(0)
      valid
    }
    STEP_DETAILS -> {
      val conceptValid = selectedConcept != null
      val amount = parseAmount()
      val dateValid = runCatching {
        LocalDate.parse(binding.paidOnInput.text?.toString().orEmpty())
      }.isSuccess
      binding.typeLayout.error = if (conceptValid) null else "Selecciona un tipo de pago."
      binding.amountLayout.error = if (amount == null || amount <= 0) {
        getString(R.string.amount_error)
      } else null
      binding.paidOnLayout.error = if (dateValid) null else getString(R.string.date_error)
      conceptValid && amount != null && amount > 0 && dateValid
    }
    STEP_VALIDITY -> {
      if (!isMonthlyFeeSelected()) {
        true
      } else {
        val from = runCatching {
          LocalDate.parse(binding.validFromInput.text?.toString().orEmpty())
        }.getOrNull()
        val until = runCatching {
          LocalDate.parse(binding.validUntilInput.text?.toString().orEmpty())
        }.getOrNull()
        binding.validFromLayout.error = if (from == null) getString(R.string.valid_from_error) else null
        binding.validUntilLayout.error = when {
          until == null -> getString(R.string.valid_until_error)
          from != null && until.isBefore(from) -> getString(R.string.validity_order_error)
          else -> null
        }
        from != null && until != null && !until.isBefore(from)
      }
    }
    else -> true
  }

  private fun savePayment() {
    if (!validateStep(STEP_DETAILS)) {
      showStep(STEP_DETAILS)
      return
    }
    val requiresValidity = isMonthlyFeeSelected()
    if (requiresValidity && !validateStep(STEP_VALIDITY)) {
      showStep(STEP_VALIDITY)
      return
    }
    viewModel.save(
      paymentId = paymentId,
      memberId = selectedMember?.id,
      conceptId = selectedConcept?.id,
      requiresValidity = requiresValidity,
      amountText = binding.amountInput.text?.toString().orEmpty(),
      pendingAmount = computePendingAmount(),
      currency = selectedCurrency,
      paidOn = binding.paidOnInput.text?.toString().orEmpty(),
      paymentType = if (requiresValidity) "monthly_fee" else "concept",
      paymentMethod = selectedMethodValue(),
      validFrom = if (requiresValidity) binding.validFromInput.text?.toString().orEmpty() else null,
      validUntil = if (requiresValidity) binding.validUntilInput.text?.toString().orEmpty() else null,
      reference = binding.referenceInput.text?.toString().orEmpty(),
      notes = binding.notesInput.text?.toString().orEmpty(),
    )
  }

  private fun selectMember(member: Member) {
    val previousExpected = expectedTargetAmount(selectedCurrency, selectedMember)
    val globalExpected = paymentSetting.monthlyTariffFor(selectedCurrency)
    val currentVal = parseAmount()
    selectedMember = member
    memberAdapter.selectedMemberId = member.id
    binding.selectedMemberLabel.text = getString(R.string.selected_member, member.fullName)
    binding.selectedMemberLabel.visibility = View.VISIBLE
    binding.detailsMemberLabel.text = member.fullName
    binding.memberSearchLayout.error = null
    applyCurrencyUi()
    val newExpected = expectedTargetAmount()
    if (
      paymentId == null &&
      isMonthlyFeeSelected() &&
      newExpected != null &&
      (currentVal == null || currentVal == previousExpected || currentVal == globalExpected)
    ) {
      binding.amountInput.setText(plainAmount(newExpected))
    }
    updatePartialPaymentBanner()
  }

  private fun bindConceptsDropdown(concepts: List<Concept>) {
    val filtered = concepts.filter { it.isActive || it.id == initialConceptId }
    if (filtered == availableConcepts && initialConceptApplied) return
    availableConcepts = filtered

    val adapter = ArrayAdapter(
      this,
      android.R.layout.simple_dropdown_item_1line,
      availableConcepts.map { it.name },
    )
    binding.typeInput.setAdapter(adapter)

    if (!initialConceptApplied && availableConcepts.isNotEmpty()) {
      initialConceptApplied = true
      val resolved = when {
        !initialConceptId.isNullOrBlank() ->
          availableConcepts.firstOrNull { it.id == initialConceptId }
        initialPaymentType == "enrollment" ->
          availableConcepts.firstOrNull { it.isEnrollment }
        initialPaymentType != null && initialPaymentType != "monthly_fee" ->
          availableConcepts.firstOrNull { !it.isMonthlyFee }
        else ->
          availableConcepts.firstOrNull { it.isMonthlyFee }
      } ?: availableConcepts.first()

      selectedConcept = resolved
      binding.typeInput.setText(resolved.name, false)
      applyCurrencyUi()
      refreshStepControls()
    } else if (selectedConcept != null) {
      val updatedMatch = availableConcepts.firstOrNull { it.id == selectedConcept?.id }
        ?: availableConcepts.firstOrNull {
          (selectedConcept?.isMonthlyFee == true && it.isMonthlyFee) ||
            (selectedConcept?.isEnrollment == true && it.isEnrollment)
        }
      if (updatedMatch != null) {
        selectedConcept = updatedMatch
        binding.typeInput.setText(updatedMatch.name, false)
      }
    }

    binding.typeInput.setOnItemClickListener { _, _, position, _ ->
      val chosen = availableConcepts.getOrNull(position) ?: return@setOnItemClickListener
      onConceptSelected(chosen)
    }
  }

  private fun onConceptSelected(chosen: Concept) {
    val previousExpected = expectedTargetAmount()
    val currentVal = parseAmount()
    selectedConcept = chosen
    binding.typeLayout.error = null
    applyCurrencyUi()
    refreshStepControls()

    if (paymentId == null) {
      val newExpected = expectedTargetAmount()
      if (newExpected != null && (currentVal == null || currentVal == previousExpected)) {
        binding.amountInput.setText(plainAmount(newExpected))
      } else if (newExpected == null && previousExpected != null && currentVal == previousExpected) {
        binding.amountInput.setText("")
      }
    }
    updatePartialPaymentBanner()
  }

  private fun filterMembers(query: String) {
    val normalized = query.trim().lowercase()
    val filtered = if (normalized.isBlank()) allMembers else allMembers.filter { member ->
      listOf(member.fullName, member.documentNumber, member.phone, member.email)
        .filterNotNull()
        .any { it.lowercase().contains(normalized) }
    }
    memberAdapter.submitList(filtered)
    binding.emptyMemberSearch.visibility = if (membersLoaded && filtered.isEmpty()) {
      View.VISIBLE
    } else {
      View.GONE
    }
    binding.emptyMemberSearch.text = getString(
      if (allMembers.isEmpty()) R.string.no_active_members else R.string.no_members_found,
    )
  }

  private fun populateExistingPayment() = with(binding) {
    selectedCurrency = CurrencyFormatter.normalizeCurrency(intent.getStringExtra(EXTRA_CURRENCY))
    val amount = intent.getDoubleExtra(EXTRA_AMOUNT, Double.NaN)
    if (!amount.isNaN()) amountInput.setText(plainAmount(amount))
    paidOnInput.setText(intent.getStringExtra(EXTRA_PAID_ON) ?: LocalDate.now().toString())
    val defaultStart = intent.getStringExtra(EXTRA_VALID_FROM) ?: LocalDate.now().toString()
    validFromInput.setText(defaultStart)
    validUntilInput.setText(
      intent.getStringExtra(EXTRA_VALID_UNTIL)
        ?: runCatching { LocalDate.parse(defaultStart).plusMonths(1).toString() }
          .getOrDefault(LocalDate.now().plusMonths(1).toString()),
    )
    referenceInput.setText(intent.getStringExtra(EXTRA_REFERENCE).orEmpty())
    notesInput.setText(intent.getStringExtra(EXTRA_NOTES).orEmpty())
  }

  private fun configureMethodDropdown() {
    binding.methodInput.setAdapter(
      ArrayAdapter(
        this,
        android.R.layout.simple_dropdown_item_1line,
        METHOD_VALUES.map(::paymentMethodLabel),
      ),
    )
    binding.methodInput.setText(
      paymentMethodLabel(intent.getStringExtra(EXTRA_METHOD) ?: "cash"),
      false,
    )
  }

  private fun configureDatePickers() = with(binding) {
    paidOnInput.setOnClickListener {
      showDatePicker(paidOnInput.text?.toString().orEmpty()) { date ->
        paidOnInput.setText(date.toString())
        paidOnLayout.error = null
      }
    }
    paidOnLayout.setEndIconOnClickListener { paidOnInput.performClick() }
    validFromInput.setOnClickListener {
      showDatePicker(validFromInput.text?.toString().orEmpty()) { date ->
        validFromInput.setText(date.toString())
        validUntilInput.setText(date.plusMonths(1).toString())
        validFromLayout.error = null
        validUntilLayout.error = null
      }
    }
    validFromLayout.setEndIconOnClickListener { validFromInput.performClick() }
    validUntilInput.setOnClickListener {
      showDatePicker(validUntilInput.text?.toString().orEmpty()) { date ->
        validUntilInput.setText(date.toString())
        validUntilLayout.error = null
      }
    }
    validUntilLayout.setEndIconOnClickListener { validUntilInput.performClick() }
  }

  private fun render(state: PaymentFormUiState) = with(binding) {
    progressIndicator.visibility = if (state.isLoading || state.isSaving) View.VISIBLE else View.GONE
    membersLoaded = !state.isLoading
    val previousExpected = expectedTargetAmount()
    paymentSetting = state.paymentSetting
    memberTariffs = state.memberTariffs

    if (state.concepts.isNotEmpty()) {
      bindConceptsDropdown(state.concepts)
    }

    if (state.members != allMembers) {
      allMembers = state.members
      if (selectedMember == null && lockedMemberId != null) {
        state.members.firstOrNull { it.id == lockedMemberId }?.let(::selectMember)
      }
    }
    applyCurrencyUi()
    val currentAmount = parseAmount()
    val newExpected = expectedTargetAmount()
    if (
      !state.isLoading &&
      paymentId == null &&
      newExpected != null &&
      (!defaultAmountApplied || currentAmount == null || currentAmount == previousExpected)
    ) {
      defaultAmountApplied = true
      amountInput.setText(plainAmount(newExpected))
    } else if (!state.isLoading) {
      defaultAmountApplied = true
    }
    updatePartialPaymentBanner()
    filterMembers(memberSearchInput.text?.toString().orEmpty())

    val memberReady = state.members.isNotEmpty() &&
      (lockedMemberId == null || selectedMember != null)
    nextButton.isEnabled = !state.isLoading && !state.isSaving && memberReady
    savePaymentButton.isEnabled = nextButton.isEnabled
    previousButton.isEnabled = !state.isSaving
    cancelButton.isEnabled = !state.isSaving

    typeLayout.error = state.conceptError
    amountLayout.error = state.amountError
    paidOnLayout.error = state.dateError
    validFromLayout.error = state.validFromError
    validUntilLayout.error = state.validUntilError
    if (state.isSaved) {
      savedPaymentId = state.savedPaymentId
      setResult(Activity.RESULT_OK)
      showPaymentSavedDialog()
      return@with
    }
    state.message?.let {
      Snackbar.make(root, it, Snackbar.LENGTH_LONG).show()
      viewModel.messageShown()
    }
  }

  private fun showPaymentSavedDialog() {
    if (savedDialogVisible) return
    savedDialogVisible = true
    MaterialAlertDialogBuilder(this)
      .setTitle(R.string.payment_saved_title)
      .setMessage(R.string.payment_saved_message)
      .setNegativeButton(R.string.done) { _, _ -> finish() }
      .setPositiveButton(R.string.send_whatsapp) { _, _ ->
        val data = currentReceiptData()
        val shared = runCatching { PaymentReceiptSharer.share(this, data) }.getOrDefault(false)
        if (shared) {
          finish()
        } else {
          savedDialogVisible = false
          Snackbar.make(binding.root, R.string.receipt_share_error, Snackbar.LENGTH_LONG).show()
        }
      }
      .setOnCancelListener { finish() }
      .show()
  }

  private fun currentReceiptData(): PaymentReceiptData {
    val requiresValidity = isMonthlyFeeSelected()
    return PaymentReceiptData(
      memberName = selectedMember?.fullName.orEmpty(),
      amount = requireNotNull(parseAmount()),
      pendingAmount = computePendingAmount(),
      currency = selectedCurrency,
      paidOn = binding.paidOnInput.text?.toString().orEmpty(),
      paymentType = selectedConceptLabel(),
      paymentMethod = paymentMethodLabel(selectedMethodValue()),
      validFrom = if (requiresValidity) binding.validFromInput.text?.toString().orEmpty() else null,
      validUntil = if (requiresValidity) binding.validUntilInput.text?.toString().orEmpty() else null,
      reference = binding.referenceInput.text?.toString()?.trim()?.ifBlank { null },
      receiptNumber = savedPaymentId,
      memberDocument = selectedMember?.documentNumber,
      isConceptSale = false,
    )
  }

  private fun updateReview() {
    val amountVal = parseAmount()
    val pendingVal = computePendingAmount()
    val expected = expectedTargetAmount()
    val amountStr = amountVal?.let { CurrencyFormatter.formatCurrency(it, selectedCurrency) }
      ?: binding.amountInput.text.toString()
    val summaryAmountLine = if (pendingVal > 0.0 && expected != null) {
      "$amountStr (Abono parcial · Saldo pendiente: ${CurrencyFormatter.formatCurrency(pendingVal, selectedCurrency)} de ${CurrencyFormatter.formatCurrency(expected, selectedCurrency)})"
    } else {
      amountStr
    }
    binding.reviewSummary.text = if (isMonthlyFeeSelected()) {
      getString(
        R.string.payment_review,
        selectedMember?.fullName.orEmpty(),
        summaryAmountLine,
        selectedConceptLabel(),
        binding.validFromInput.text?.toString().orEmpty(),
        binding.validUntilInput.text?.toString().orEmpty(),
      )
    } else {
      getString(
        R.string.payment_review_no_validity,
        selectedMember?.fullName.orEmpty(),
        summaryAmountLine,
        selectedConceptLabel(),
        binding.paidOnInput.text?.toString().orEmpty(),
      )
    }
  }

  private fun computePendingAmount(): Double {
    val amount = parseAmount() ?: return 0.0
    val expected = expectedTargetAmount() ?: return 0.0
    return if (amount > 0.0 && amount < expected) {
      (expected - amount).coerceAtLeast(0.0)
    } else {
      0.0
    }
  }

  private fun updatePartialPaymentBanner() {
    val amount = parseAmount()
    if (amount == null || amount <= 0.0) {
      binding.partialPaymentBanner.visibility = View.GONE
      return
    }
    val expected = expectedTargetAmount()
    val pending = computePendingAmount()
    binding.partialPaymentBanner.visibility = View.VISIBLE
    if (pending > 0.0 && expected != null) {
      val valueLabel = if (isMonthlyFeeSelected()) "Valor mensual" else "Valor del concepto"
      binding.partialPaymentBanner.setTextColor(getColor(R.color.status_upcoming_text))
      binding.partialPaymentBanner.text =
        "⚠️ Abono parcial detectado automáticamente\n" +
          "$valueLabel: ${CurrencyFormatter.formatCurrency(expected, selectedCurrency)} · " +
          "Abono hoy: ${CurrencyFormatter.formatCurrency(amount, selectedCurrency)} · " +
          "Saldo pendiente: ${CurrencyFormatter.formatCurrency(pending, selectedCurrency)}"
    } else {
      val displayTotal = expected ?: amount
      val label = if (isMonthlyFeeSelected()) "Pago mensual completo" else "Pago completo"
      binding.partialPaymentBanner.setTextColor(getColor(R.color.status_current_text))
      binding.partialPaymentBanner.text =
        "✅ $label (${CurrencyFormatter.formatCurrency(displayTotal, selectedCurrency)})"
    }
  }

  private fun selectedConceptLabel(): String =
    selectedConcept?.name
      ?: binding.typeInput.text?.toString()?.takeIf { it.isNotBlank() }
      .orEmpty()

  private fun parseAmount(): Double? =
    binding.amountInput.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()

  private fun showDatePicker(currentValue: String, onSelected: (LocalDate) -> Unit) {
    val initial = runCatching { LocalDate.parse(currentValue) }.getOrDefault(LocalDate.now())
    DatePickerDialog(
      this,
      { _, year, month, day -> onSelected(LocalDate.of(year, month + 1, day)) },
      initial.year,
      initial.monthValue - 1,
      initial.dayOfMonth,
    ).show()
  }

  private fun selectedMethodValue(): String {
    val label = binding.methodInput.text?.toString().orEmpty()
    return METHOD_VALUES.firstOrNull { paymentMethodLabel(it) == label } ?: "other"
  }

  private fun paymentMethodLabel(method: String): String = when (method) {
    "cash" -> getString(R.string.method_cash)
    "card" -> getString(R.string.method_card)
    "transfer" -> getString(R.string.method_transfer)
    "online" -> getString(R.string.method_online)
    else -> getString(R.string.method_other)
  }

  companion object {
    const val EXTRA_PAYMENT_ID = "payment_id"
    const val EXTRA_MEMBER_ID = "member_id"
    const val EXTRA_CONCEPT_ID = "concept_id"
    const val EXTRA_AMOUNT = "amount"
    const val EXTRA_CURRENCY = "currency"
    const val EXTRA_PAID_ON = "paid_on"
    const val EXTRA_PAYMENT_TYPE = "payment_type"
    const val EXTRA_METHOD = "payment_method"
    const val EXTRA_VALID_FROM = "valid_from"
    const val EXTRA_VALID_UNTIL = "valid_until"
    const val EXTRA_REFERENCE = "reference"
    const val EXTRA_NOTES = "notes"
    private const val STEP_MEMBER = 1
    private const val STEP_DETAILS = 2
    private const val STEP_VALIDITY = 3
    private const val STEP_OPTIONAL = 4
    private val METHOD_VALUES = listOf("cash", "card", "transfer", "online", "other")
  }
}
