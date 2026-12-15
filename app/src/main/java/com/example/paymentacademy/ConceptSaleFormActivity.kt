package com.example.paymentacademy

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.data.remote.SupabaseProvider
import com.example.paymentacademy.data.repository.SupabaseConceptRepository
import com.example.paymentacademy.data.repository.SupabaseMemberRepository
import com.example.paymentacademy.data.repository.SupabasePaymentRepository
import com.example.paymentacademy.databinding.ActivityConceptSaleFormBinding
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.receipt.PaymentReceiptData
import com.example.paymentacademy.receipt.PaymentReceiptSharer
import com.example.paymentacademy.ui.ConceptSaleFormUiState
import com.example.paymentacademy.ui.ConceptSaleFormViewModel
import com.example.paymentacademy.ui.ConceptSaleFormViewModelFactory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

class ConceptSaleFormActivity : AppCompatActivity() {
  private lateinit var binding: ActivityConceptSaleFormBinding
  private val viewModel: ConceptSaleFormViewModel by viewModels {
    ConceptSaleFormViewModelFactory(
      SupabasePaymentRepository(SupabaseProvider.client, applicationContext),
      SupabaseMemberRepository(SupabaseProvider.client, applicationContext),
      SupabaseConceptRepository(SupabaseProvider.client, applicationContext),
    )
  }

  private val paymentId: String? by lazy { intent.getStringExtra(EXTRA_PAYMENT_ID) }
  private var members: List<Member> = emptyList()
  private var selectableConcepts: List<Concept> = emptyList()
  private var selectedMember: Member? = null
  private var selectedConcept: Concept? = null
  private var useGenericCustomer = false
  private var selectedCurrency = CurrencyFormatter.CURRENCY_NIO
  private var amountPaidManuallyEdited = false
  private var programmaticAmountChange = false
  private var initialSelectionRestored = false
  private var savedDialogVisible = false
  private var savedPaymentId: String? = null

  private val openCatalogLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult(),
  ) {
    viewModel.reloadCatalog()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    binding = ActivityConceptSaleFormBinding.inflate(layoutInflater)
    setContentView(binding.root)
    ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }

    binding.saleFormTitle.setText(
      if (paymentId == null) R.string.new_concept_sale_title else R.string.edit_concept_sale_title,
    )
    populateExistingSale()
    configureCustomerTypeToggle()
    configureCurrencyToggle()
    configureMethodAndDate()
    configureInputs()

    binding.openCatalogButton.setOnClickListener {
      openCatalogLauncher.launch(Intent(this, ConceptsActivity::class.java))
    }
    binding.cancelButton.setOnClickListener { finish() }
    binding.saveSaleButton.setOnClickListener { submitSale() }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect(::render)
      }
    }
  }

  private fun populateExistingSale() = with(binding) {
    selectedCurrency = CurrencyFormatter.normalizeCurrency(intent.getStringExtra(EXTRA_CURRENCY))
    useGenericCustomer = intent.getBooleanExtra(EXTRA_IS_GENERIC_MEMBER, false)
    customerNameInput.setText(intent.getStringExtra(EXTRA_CUSTOMER_NAME).orEmpty())
    val qty = intent.getIntExtra(EXTRA_QUANTITY, 1).coerceAtLeast(1)
    quantityInput.setText(qty.toString())

    val unitPrice = intent.getDoubleExtra(EXTRA_UNIT_PRICE, Double.NaN)
    val amountPaid = intent.getDoubleExtra(EXTRA_AMOUNT_PAID, Double.NaN)
    val pendingAmount = intent.getDoubleExtra(EXTRA_PENDING_AMOUNT, 0.0)
    if (!unitPrice.isNaN() && unitPrice > 0.0) {
      unitPriceInput.setText(plainAmount(unitPrice))
    } else if (!amountPaid.isNaN() && amountPaid > 0.0) {
      val inferredTotal = amountPaid + pendingAmount.coerceAtLeast(0.0)
      unitPriceInput.setText(plainAmount(inferredTotal / qty))
    }

    if (!amountPaid.isNaN() && amountPaid > 0.0) {
      programmaticAmountChange = true
      amountPaidInput.setText(plainAmount(amountPaid))
      programmaticAmountChange = false
      amountPaidManuallyEdited = true
    }

    paidOnInput.setText(intent.getStringExtra(EXTRA_PAID_ON) ?: LocalDate.now().toString())
    referenceInput.setText(intent.getStringExtra(EXTRA_REFERENCE).orEmpty())
    notesInput.setText(intent.getStringExtra(EXTRA_NOTES).orEmpty())
  }

  private fun configureCustomerTypeToggle() = with(binding) {
    customerTypeToggle.check(
      if (useGenericCustomer) R.id.customer_generic_button else R.id.customer_member_button,
    )
    applyCustomerTypeVisibility()

    customerTypeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) return@addOnButtonCheckedListener
      useGenericCustomer = checkedId == R.id.customer_generic_button
      applyCustomerTypeVisibility()
      updateTotalsAndBanner()
    }
  }

  private fun applyCustomerTypeVisibility() = with(binding) {
    memberDropdownLayout.visibility = if (useGenericCustomer) View.GONE else View.VISIBLE
    customerNameLayout.visibility = if (useGenericCustomer) View.VISIBLE else View.GONE
    memberDropdownLayout.error = null
    customerNameLayout.error = null
  }

  private fun configureCurrencyToggle() = with(binding) {
    currencyToggleGroup.check(
      if (selectedCurrency == CurrencyFormatter.CURRENCY_USD) {
        R.id.currency_usd_button
      } else {
        R.id.currency_nio_button
      },
    )
    applyCurrencyPrefixes()

    currencyToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) return@addOnButtonCheckedListener
      val prevCurrency = selectedCurrency
      val newCurrency = if (checkedId == R.id.currency_usd_button) {
        CurrencyFormatter.CURRENCY_USD
      } else {
        CurrencyFormatter.CURRENCY_NIO
      }
      if (prevCurrency == newCurrency) return@addOnButtonCheckedListener

      val currentUnitPrice = parseDouble(unitPriceInput.text?.toString())
      val prevConceptDefault = selectedConcept?.defaultPriceFor(prevCurrency)
      selectedCurrency = newCurrency
      applyCurrencyPrefixes()

      val newConceptDefault = selectedConcept?.defaultPriceFor(newCurrency)
      if (newConceptDefault != null && (currentUnitPrice == null || currentUnitPrice == prevConceptDefault)) {
        unitPriceInput.setText(plainAmount(newConceptDefault))
      }
      syncAutoAmountPaidIfApplicable()
      updateTotalsAndBanner()
    }
  }

  private fun applyCurrencyPrefixes() = with(binding) {
    val prefix = "${CurrencyFormatter.currencySymbol(selectedCurrency)} "
    unitPriceLayout.prefixText = prefix
    amountPaidLayout.prefixText = prefix
  }

  private fun configureMethodAndDate() = with(binding) {
    methodInput.setAdapter(
      ArrayAdapter(
        this@ConceptSaleFormActivity,
        android.R.layout.simple_dropdown_item_1line,
        METHOD_VALUES.map(::paymentMethodLabel),
      ),
    )
    methodInput.setText(
      paymentMethodLabel(intent.getStringExtra(EXTRA_METHOD) ?: "cash"),
      false,
    )

    paidOnInput.setOnClickListener {
      val initial = runCatching {
        LocalDate.parse(paidOnInput.text?.toString().orEmpty())
      }.getOrDefault(LocalDate.now())
      DatePickerDialog(
        this@ConceptSaleFormActivity,
        { _, year, month, day ->
          paidOnInput.setText(LocalDate.of(year, month + 1, day).toString())
          paidOnLayout.error = null
        },
        initial.year,
        initial.monthValue - 1,
        initial.dayOfMonth,
      ).show()
    }
    paidOnLayout.setEndIconOnClickListener { paidOnInput.performClick() }
  }

  private fun configureInputs() = with(binding) {
    quantityInput.doAfterTextChanged {
      quantityLayout.error = null
      syncAutoAmountPaidIfApplicable()
      updateTotalsAndBanner()
    }
    unitPriceInput.doAfterTextChanged {
      unitPriceLayout.error = null
      syncAutoAmountPaidIfApplicable()
      updateTotalsAndBanner()
    }
    amountPaidInput.doAfterTextChanged {
      amountPaidLayout.error = null
      if (!programmaticAmountChange) {
        val total = computeTotalSale()
        val typed = parseDouble(it?.toString())
        amountPaidManuallyEdited = typed != null && (total == null || abs(typed - total) > 0.005)
      }
      updateTotalsAndBanner()
    }
    payFullButton.setOnClickListener {
      val total = computeTotalSale() ?: return@setOnClickListener
      amountPaidManuallyEdited = false
      setAmountPaidProgrammatically(total)
      updateTotalsAndBanner()
    }
    customerNameInput.doAfterTextChanged {
      customerNameLayout.error = null
    }
  }

  private fun syncAutoAmountPaidIfApplicable() {
    if (!amountPaidManuallyEdited) {
      val total = computeTotalSale()
      if (total != null && total > 0.0) {
        setAmountPaidProgrammatically(total)
      }
    }
  }

  private fun setAmountPaidProgrammatically(amount: Double) {
    programmaticAmountChange = true
    binding.amountPaidInput.setText(plainAmount(amount))
    programmaticAmountChange = false
  }

  private fun render(state: ConceptSaleFormUiState) = with(binding) {
    progressIndicator.visibility =
      if (state.isLoading || state.isSaving) View.VISIBLE else View.GONE
    openCatalogButton.visibility =
      if (state.organizationRole.canManageConcepts) View.VISIBLE else View.GONE

    if (state.members != members) {
      members = state.members
      bindMembersDropdown()
    }

    val editingConceptId = intent.getStringExtra(EXTRA_CONCEPT_ID)
    val availableConcepts = state.concepts.filter {
      !it.isMonthlyFee && (it.isActive || it.id == editingConceptId)
    }
    if (availableConcepts != selectableConcepts) {
      selectableConcepts = availableConcepts
      bindConceptsDropdown()
    }

    noConceptsBanner.visibility =
      if (!state.isLoading && selectableConcepts.isEmpty()) View.VISIBLE else View.GONE

    if (!state.isLoading && !initialSelectionRestored) {
      initialSelectionRestored = true
      val lockedMemberId = intent.getStringExtra(EXTRA_MEMBER_ID)
      if (!useGenericCustomer && lockedMemberId != null) {
        members.firstOrNull { it.id == lockedMemberId }?.let { member ->
          selectedMember = member
          memberDropdownInput.setText(memberLabel(member), false)
        }
      }
      if (editingConceptId != null) {
        selectableConcepts.firstOrNull { it.id == editingConceptId }?.let { concept ->
          selectedConcept = concept
          conceptDropdownInput.setText(conceptLabel(concept), false)
        }
      }
    }

    updateTotalsAndBanner()
    saveSaleButton.isEnabled = !state.isLoading && !state.isSaving && selectableConcepts.isNotEmpty()
    cancelButton.isEnabled = !state.isSaving

    memberDropdownLayout.error = state.memberError
    customerNameLayout.error = state.customerNameError
    conceptDropdownLayout.error = state.conceptError
    quantityLayout.error = state.quantityError
    unitPriceLayout.error = state.unitPriceError
    amountPaidLayout.error = state.amountPaidError
    paidOnLayout.error = state.dateError

    if (state.isSaved) {
      savedPaymentId = state.savedPaymentId
      setResult(Activity.RESULT_OK)
      showSaleSavedDialog()
      return@with
    }

    state.message?.let {
      Snackbar.make(root, it, Snackbar.LENGTH_LONG).show()
      viewModel.messageShown()
    }
  }

  private fun bindMembersDropdown() {
    val labels = members.map(::memberLabel)
    val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)
    binding.memberDropdownInput.setAdapter(adapter)
    binding.memberDropdownInput.setOnItemClickListener { _, _, position, _ ->
      val chosenLabel = adapter.getItem(position)
      selectedMember = members.firstOrNull { memberLabel(it) == chosenLabel }
      binding.memberDropdownLayout.error = null
    }
    binding.memberDropdownInput.doAfterTextChanged { text ->
      val current = text?.toString()?.trim().orEmpty()
      val matched = members.firstOrNull {
        memberLabel(it).equals(current, ignoreCase = true) ||
          it.fullName.equals(current, ignoreCase = true)
      }
      if (matched != null) {
        selectedMember = matched
        binding.memberDropdownLayout.error = null
      } else if (selectedMember != null && memberLabel(selectedMember!!) != current) {
        selectedMember = null
      }
    }
  }

  private fun bindConceptsDropdown() {
    val labels = selectableConcepts.map(::conceptLabel)
    val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)
    binding.conceptDropdownInput.setAdapter(adapter)
    binding.conceptDropdownInput.setOnItemClickListener { _, _, position, _ ->
      val concept = selectableConcepts.getOrNull(position) ?: return@setOnItemClickListener
      val prevDefault = selectedConcept?.defaultPriceFor(selectedCurrency)
      val currentPrice = parseDouble(binding.unitPriceInput.text?.toString())
      selectedConcept = concept
      binding.conceptDropdownLayout.error = null

      val newDefault = concept.defaultPriceFor(selectedCurrency)
      if (newDefault != null) {
        if (paymentId == null || currentPrice == null || currentPrice == prevDefault) {
          binding.unitPriceInput.setText(plainAmount(newDefault))
        }
      }
      syncAutoAmountPaidIfApplicable()
      updateTotalsAndBanner()
    }
  }

  private fun memberLabel(member: Member): String =
    if (!member.documentNumber.isNullOrBlank()) {
      "${member.fullName} (${member.documentNumber})"
    } else {
      member.fullName
    }

  private fun conceptLabel(concept: Concept): String {
    val defaultPrice = concept.defaultPriceFor(selectedCurrency)
    return if (defaultPrice != null) {
      "${concept.name} · ${CurrencyFormatter.formatCurrency(defaultPrice, selectedCurrency)}"
    } else {
      concept.name
    }
  }

  private fun computeTotalSale(): Double? {
    val qty = binding.quantityInput.text?.toString()?.trim()?.toIntOrNull() ?: return null
    val unit = parseDouble(binding.unitPriceInput.text?.toString()) ?: return null
    if (qty <= 0 || unit <= 0.0) return null
    return ((qty * unit) * 100.0).roundToInt() / 100.0
  }

  private fun computePendingAmount(): Double {
    val total = computeTotalSale() ?: return 0.0
    val paid = parseDouble(binding.amountPaidInput.text?.toString()) ?: return 0.0
    return if (paid > 0.0 && paid < total) {
      (((total - paid) * 100.0).roundToInt() / 100.0).coerceAtLeast(0.0)
    } else {
      0.0
    }
  }

  private fun updateTotalsAndBanner() = with(binding) {
    val total = computeTotalSale() ?: 0.0
    saleTotalLabel.text = getString(
      R.string.sale_total_label,
      CurrencyFormatter.formatCurrency(total, selectedCurrency),
    )

    val amountPaid = parseDouble(amountPaidInput.text?.toString())
    val pending = computePendingAmount()
    customerNameLayout.hint = getString(
      if (useGenericCustomer && pending > 0.0) {
        R.string.sale_customer_name_required_hint
      } else {
        R.string.sale_customer_name_hint
      },
    )

    if (total <= 0.0 || amountPaid == null || amountPaid <= 0.0) {
      partialSaleBanner.visibility = View.GONE
      return@with
    }

    partialSaleBanner.visibility = View.VISIBLE
    if (amountPaid > total + 0.005) {
      partialSaleBanner.setTextColor(getColor(R.color.status_expired_text))
      partialSaleBanner.text =
        "⚠️ El monto abonado supera el total de la venta (${CurrencyFormatter.formatCurrency(total, selectedCurrency)})"
    } else if (pending > 0.0) {
      partialSaleBanner.setTextColor(getColor(R.color.status_upcoming_text))
      partialSaleBanner.text =
        "⚠️ Venta con abono parcial\n" +
          "Total: ${CurrencyFormatter.formatCurrency(total, selectedCurrency)} · " +
          "Abono hoy: ${CurrencyFormatter.formatCurrency(amountPaid, selectedCurrency)} · " +
          "Saldo pendiente: ${CurrencyFormatter.formatCurrency(pending, selectedCurrency)}"
    } else {
      partialSaleBanner.setTextColor(getColor(R.color.status_current_text))
      partialSaleBanner.text =
        "✅ Venta pagada al contado (${CurrencyFormatter.formatCurrency(total, selectedCurrency)})"
    }
  }

  private fun submitSale() {
    viewModel.save(
      paymentId = paymentId,
      useGenericCustomer = useGenericCustomer,
      selectedMemberId = selectedMember?.id,
      customerNameText = binding.customerNameInput.text?.toString().orEmpty(),
      selectedConceptId = selectedConcept?.id,
      currency = selectedCurrency,
      quantityText = binding.quantityInput.text?.toString().orEmpty(),
      unitPriceText = binding.unitPriceInput.text?.toString().orEmpty(),
      amountPaidText = binding.amountPaidInput.text?.toString().orEmpty(),
      paidOnText = binding.paidOnInput.text?.toString().orEmpty(),
      paymentMethod = selectedMethodValue(),
      referenceText = binding.referenceInput.text?.toString().orEmpty(),
      notesText = binding.notesInput.text?.toString().orEmpty(),
    )
  }

  private fun showSaleSavedDialog() {
    if (savedDialogVisible) return
    savedDialogVisible = true
    MaterialAlertDialogBuilder(this)
      .setTitle(R.string.sale_saved_title)
      .setMessage(R.string.sale_saved_message)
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
    val qty = binding.quantityInput.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    val unit = parseDouble(binding.unitPriceInput.text?.toString())
    val paid = parseDouble(binding.amountPaidInput.text?.toString()) ?: 0.0
    val buyerName = if (useGenericCustomer) {
      binding.customerNameInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        ?: getString(R.string.sale_customer_type_generic)
    } else {
      selectedMember?.fullName.orEmpty()
    }
    return PaymentReceiptData(
      memberName = buyerName,
      amount = paid,
      pendingAmount = computePendingAmount(),
      currency = selectedCurrency,
      paidOn = binding.paidOnInput.text?.toString().orEmpty(),
      paymentType = selectedConcept?.name ?: getString(R.string.type_concept),
      paymentMethod = paymentMethodLabel(selectedMethodValue()),
      validFrom = null,
      validUntil = null,
      reference = binding.referenceInput.text?.toString()?.trim()?.ifBlank { null },
      receiptNumber = savedPaymentId,
      memberDocument = if (useGenericCustomer) null else selectedMember?.documentNumber,
      quantity = qty,
      unitPrice = unit,
      isConceptSale = true,
    )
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

  private fun parseDouble(raw: String?): Double? =
    raw?.trim()?.replace(',', '.')?.toDoubleOrNull()

  private fun plainAmount(value: Double): String =
    value.toBigDecimal().stripTrailingZeros().toPlainString()

  companion object {
    const val EXTRA_PAYMENT_ID = "payment_id"
    const val EXTRA_MEMBER_ID = "member_id"
    const val EXTRA_IS_GENERIC_MEMBER = "is_generic_member"
    const val EXTRA_CUSTOMER_NAME = "customer_name"
    const val EXTRA_CONCEPT_ID = "concept_id"
    const val EXTRA_QUANTITY = "quantity"
    const val EXTRA_UNIT_PRICE = "unit_price"
    const val EXTRA_AMOUNT_PAID = "amount_paid"
    const val EXTRA_PENDING_AMOUNT = "pending_amount"
    const val EXTRA_CURRENCY = "currency"
    const val EXTRA_PAID_ON = "paid_on"
    const val EXTRA_METHOD = "payment_method"
    const val EXTRA_REFERENCE = "reference"
    const val EXTRA_NOTES = "notes"
    private val METHOD_VALUES = listOf("cash", "card", "transfer", "online", "other")
  }
}
