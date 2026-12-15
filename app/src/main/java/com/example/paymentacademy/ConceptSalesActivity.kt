package com.example.paymentacademy

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.PaymentSummary
import com.example.paymentacademy.data.remote.SupabaseProvider
import com.example.paymentacademy.data.repository.SupabaseConceptRepository
import com.example.paymentacademy.data.repository.SupabasePaymentRepository
import com.example.paymentacademy.databinding.ActivityConceptSalesBinding
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.receipt.PaymentReceiptSharer
import com.example.paymentacademy.ui.ConceptSalesUiState
import com.example.paymentacademy.ui.ConceptSalesViewModel
import com.example.paymentacademy.ui.ConceptSalesViewModelFactory
import com.example.paymentacademy.ui.PaymentAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.time.LocalDate

class ConceptSalesActivity : AppCompatActivity() {
  private lateinit var binding: ActivityConceptSalesBinding
  private val viewModel: ConceptSalesViewModel by viewModels {
    ConceptSalesViewModelFactory(
      SupabasePaymentRepository(SupabaseProvider.client, applicationContext),
      SupabaseConceptRepository(SupabaseProvider.client, applicationContext),
    )
  }

  private var filterConcepts: List<Concept> = emptyList()
  private var selectedFilterConceptId: String? = null

  private val salesAdapter = PaymentAdapter(
    onEdit = ::openSaleForm,
    onShareReceipt = ::shareReceipt,
    onDelete = ::confirmDelete,
    onRegisterInstallment = ::showInstallmentDialog,
    canManagePayments = { viewModel.uiState.value.organizationRole.canManagePayments },
  )

  private val saleFormLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult(),
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK) {
      viewModel.refresh()
      Snackbar.make(binding.root, R.string.sale_saved, Snackbar.LENGTH_SHORT).show()
    }
  }

  private val conceptsLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult(),
  ) {
    viewModel.refresh()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    binding = ActivityConceptSalesBinding.inflate(layoutInflater)
    setContentView(binding.root)
    ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }

    binding.salesList.layoutManager = LinearLayoutManager(this)
    binding.salesList.adapter = salesAdapter
    binding.backButton.setOnClickListener { finish() }
    binding.conceptsButton.setOnClickListener {
      conceptsLauncher.launch(Intent(this, ConceptsActivity::class.java))
    }
    configureFilters()

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect(::render)
      }
    }
  }

  private fun configureFilters() = with(binding) {
    saleFromInput.setOnClickListener {
      showDatePicker(saleFromInput.text?.toString().orEmpty()) {
        saleFromInput.setText(it.toString())
      }
    }
    saleFromLayout.setEndIconOnClickListener { saleFromInput.performClick() }

    saleToInput.setOnClickListener {
      showDatePicker(saleToInput.text?.toString().orEmpty()) {
        saleToInput.setText(it.toString())
      }
    }
    saleToLayout.setEndIconOnClickListener { saleToInput.performClick() }

    applySalesFilter.setOnClickListener {
      val from = runCatching { LocalDate.parse(saleFromInput.text?.toString().orEmpty()) }.getOrNull()
      val to = runCatching { LocalDate.parse(saleToInput.text?.toString().orEmpty()) }.getOrNull()
      if (from == null || to == null) {
        Snackbar.make(root, R.string.date_range_error, Snackbar.LENGTH_LONG).show()
      } else {
        viewModel.setFilters(from, to, selectedFilterConceptId)
      }
    }
  }

  private fun render(state: ConceptSalesUiState) = with(binding) {
    progressIndicator.visibility = if (state.isLoading) View.VISIBLE else View.GONE
    applySalesFilter.isEnabled = !state.isLoading
    saleFromInput.setText(state.fromDate.toString())
    saleToInput.setText(state.toDate.toString())

    val nonMonthlyConcepts = state.concepts.filter { !it.isMonthlyFee }
    if (nonMonthlyConcepts != filterConcepts) {
      filterConcepts = nonMonthlyConcepts
      bindConceptFilterDropdown(state.selectedConceptId)
    }

    val countLabel = resources.getQuantityString(
      R.plurals.sale_count,
      state.sales.size,
      state.sales.size,
    )
    val totalNio = state.sales
      .filter { CurrencyFormatter.normalizeCurrency(it.currency) != CurrencyFormatter.CURRENCY_USD }
      .sumOf { it.amount }
    val totalUsd = state.sales
      .filter { CurrencyFormatter.normalizeCurrency(it.currency) == CurrencyFormatter.CURRENCY_USD }
      .sumOf { it.amount }
    salesSummaryText.text =
      "$countLabel · ${CurrencyFormatter.formatCurrency(totalNio, CurrencyFormatter.CURRENCY_NIO)} · ${CurrencyFormatter.formatCurrency(totalUsd, CurrencyFormatter.CURRENCY_USD)}"

    salesAdapter.submitList(state.sales)
    emptySales.visibility =
      if (!state.isLoading && state.sales.isEmpty()) View.VISIBLE else View.GONE

    state.message?.let { message ->
      Snackbar.make(root, message, Snackbar.LENGTH_LONG).show()
      viewModel.messageShown()
    }
  }

  private fun bindConceptFilterDropdown(currentConceptId: String?) {
    val allLabel = getString(R.string.all_concepts_filter)
    val items = listOf(allLabel) + filterConcepts.map { it.name }
    binding.conceptFilterInput.setAdapter(
      ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, items),
    )
    val selectedName = filterConcepts.firstOrNull { it.id == currentConceptId }?.name ?: allLabel
    binding.conceptFilterInput.setText(selectedName, false)
    binding.conceptFilterInput.setOnItemClickListener { _, _, position, _ ->
      selectedFilterConceptId = if (position == 0) null else filterConcepts.getOrNull(position - 1)?.id
    }
  }

  private fun openSaleForm(sale: PaymentSummary?) {
    val intent = Intent(this, ConceptSaleFormActivity::class.java)
    if (sale != null) {
      intent.putExtra(ConceptSaleFormActivity.EXTRA_PAYMENT_ID, sale.id)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_MEMBER_ID, sale.memberId)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_IS_GENERIC_MEMBER, sale.isGenericMember)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_CUSTOMER_NAME, sale.customerName)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_CONCEPT_ID, sale.conceptId)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_QUANTITY, sale.quantity)
      sale.unitPrice?.let { intent.putExtra(ConceptSaleFormActivity.EXTRA_UNIT_PRICE, it) }
      intent.putExtra(ConceptSaleFormActivity.EXTRA_AMOUNT_PAID, sale.amount)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_PENDING_AMOUNT, sale.pendingAmount)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_CURRENCY, sale.currency)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_PAID_ON, sale.paidOn)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_METHOD, sale.paymentMethod)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_REFERENCE, sale.reference)
      intent.putExtra(ConceptSaleFormActivity.EXTRA_NOTES, sale.notes)
    }
    saleFormLauncher.launch(intent)
  }

  private fun showInstallmentDialog(payment: PaymentSummary) {
    val currency = CurrencyFormatter.normalizeCurrency(payment.currency)
    val input = EditText(this).apply {
      inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
      setText(payment.pendingAmount.toBigDecimal().stripTrailingZeros().toPlainString())
      hint = "Monto a abonar (${CurrencyFormatter.currencySymbol(currency)})"
    }
    val container = FrameLayout(this).apply {
      val pad = (20 * resources.displayMetrics.density).toInt()
      setPadding(pad, pad / 2, pad, 0)
      addView(input)
    }

    MaterialAlertDialogBuilder(this)
      .setTitle(R.string.register_installment)
      .setMessage(
        "Cliente: ${payment.displayCustomerName}\n" +
          "Concepto: ${payment.conceptName ?: getString(R.string.type_concept)}\n" +
          "Abonado hasta hoy: ${CurrencyFormatter.formatCurrency(payment.amount, currency)}\n" +
          "Saldo pendiente: ${CurrencyFormatter.formatCurrency(payment.pendingAmount, currency)}",
      )
      .setView(container)
      .setNegativeButton(R.string.cancel, null)
      .setPositiveButton("Guardar abono") { _, _ ->
        val amount = input.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
        if (amount == null || amount <= 0.0 || amount > payment.pendingAmount) {
          Snackbar.make(
            binding.root,
            "Ingresa un abono válido (máx. ${CurrencyFormatter.formatCurrency(payment.pendingAmount, currency)})",
            Snackbar.LENGTH_LONG,
          ).show()
        } else {
          viewModel.registerInstallment(payment, amount) { updated ->
            shareReceipt(updated)
          }
        }
      }
      .show()
  }

  private fun confirmDelete(payment: PaymentSummary) {
    MaterialAlertDialogBuilder(this)
      .setTitle(R.string.delete_payment_title)
      .setMessage(getString(R.string.delete_payment_message, payment.displayCustomerName))
      .setNegativeButton(R.string.cancel, null)
      .setPositiveButton(R.string.delete) { _, _ -> viewModel.deleteSale(payment.id) }
      .show()
  }

  private fun shareReceipt(payment: PaymentSummary) {
    val shared = runCatching { PaymentReceiptSharer.share(this, payment) }.getOrDefault(false)
    if (!shared) {
      Snackbar.make(binding.root, R.string.receipt_share_error, Snackbar.LENGTH_LONG).show()
    }
  }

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
}
