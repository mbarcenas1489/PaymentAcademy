package com.example.paymentacademy

import android.app.Activity
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.remote.SupabaseProvider
import com.example.paymentacademy.data.repository.SupabaseConceptRepository
import com.example.paymentacademy.data.repository.SupabasePaymentRepository
import com.example.paymentacademy.databinding.ActivityConceptsBinding
import com.example.paymentacademy.databinding.ItemConceptBinding
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.ui.ConceptDialogs
import com.example.paymentacademy.ui.ConceptsUiState
import com.example.paymentacademy.ui.ConceptsViewModel
import com.example.paymentacademy.ui.ConceptsViewModelFactory
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class ConceptsActivity : AppCompatActivity() {
  private lateinit var binding: ActivityConceptsBinding
  private val viewModel: ConceptsViewModel by viewModels {
    ConceptsViewModelFactory(
      SupabaseConceptRepository(SupabaseProvider.client, applicationContext),
      SupabasePaymentRepository(SupabaseProvider.client, applicationContext),
    )
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    binding = ActivityConceptsBinding.inflate(layoutInflater)
    setContentView(binding.root)
    ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }

    binding.backButton.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
    binding.addConceptButton.setOnClickListener {
      ConceptDialogs.showConceptFormDialog(this) { draft ->
        setResult(Activity.RESULT_OK)
        viewModel.createConcept(draft)
      }
    }
    binding.refreshConceptsButton.setOnClickListener { viewModel.refresh() }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect(::render)
      }
    }
  }

  private fun render(state: ConceptsUiState) = with(binding) {
    progressIndicator.visibility = if (state.isLoading) View.VISIBLE else View.GONE
    val canManage = state.organizationRole.canManageConcepts
    addConceptButton.visibility = if (canManage) View.VISIBLE else View.GONE
    addConceptButton.isEnabled = !state.isLoading
    refreshConceptsButton.isEnabled = !state.isLoading
    conceptCount.text = resources.getQuantityString(
      R.plurals.concept_count,
      state.concepts.size,
      state.concepts.size,
    )

    conceptsContainer.removeAllViews()
    if (!state.isLoading && state.concepts.isEmpty()) {
      conceptsContainer.addView(emptyCard(getString(R.string.empty_concepts)))
    } else {
      state.concepts.forEach { concept ->
        val item = ItemConceptBinding.inflate(layoutInflater, conceptsContainer, false)
        item.textConceptName.text = concept.name
        val kindLabel = getString(
          if (concept.kind == Concept.KIND_PRODUCT) {
            R.string.concept_kind_product
          } else {
            R.string.concept_kind_service
          },
        )
        item.textConceptKind.text = if (concept.isSystemDefault) {
          "$kindLabel ·${getString(R.string.concept_default_badge)}"
        } else {
          kindLabel
        }

        if (concept.isActive) {
          item.textConceptStatus.setText(R.string.status_active)
          item.textConceptStatus.setTextColor(getColor(R.color.status_current_text))
          item.cardConceptStatus.setCardBackgroundColor(getColor(R.color.status_current_container))
        } else {
          item.textConceptStatus.setText(R.string.status_inactive)
          item.textConceptStatus.setTextColor(getColor(R.color.status_expired_text))
          item.cardConceptStatus.setCardBackgroundColor(getColor(R.color.status_expired_container))
        }

        if (concept.isSyncPending) {
          item.iconSyncStatus.setImageResource(R.drawable.ic_cloud_upload)
          item.iconSyncStatus.imageTintList =
            ColorStateList.valueOf(getColor(R.color.status_expired_text))
        } else {
          item.iconSyncStatus.setImageResource(R.drawable.ic_cloud_done)
          item.iconSyncStatus.imageTintList =
            ColorStateList.valueOf(getColor(R.color.status_current_text))
        }

        val priceParts = buildList {
          concept.defaultPriceNio?.takeIf { it > 0.0 }?.let {
            add(CurrencyFormatter.formatCurrency(it, CurrencyFormatter.CURRENCY_NIO))
          }
          concept.defaultPriceUsd?.takeIf { it > 0.0 }?.let {
            add(CurrencyFormatter.formatCurrency(it, CurrencyFormatter.CURRENCY_USD))
          }
        }
        item.textConceptPrices.text = when {
          concept.isMonthlyFee -> getString(R.string.concept_monthly_uses_tariff)
          priceParts.isEmpty() -> getString(R.string.concept_no_default_price)
          else -> priceParts.joinToString(" · ")
        }

        item.conceptActionsRow.visibility =
          if (canManage && !concept.isMonthlyFee) View.VISIBLE else View.GONE
        item.buttonToggleConcept.visibility =
          if (concept.isSystemDefault) View.GONE else View.VISIBLE
        item.buttonDeleteConcept.visibility =
          if (concept.isSystemDefault) View.GONE else View.VISIBLE
        item.buttonToggleConcept.setText(
          if (concept.isActive) R.string.concept_toggle_deactivate else R.string.concept_toggle_activate,
        )
        item.buttonToggleConcept.setOnClickListener {
          setResult(Activity.RESULT_OK)
          viewModel.toggleConceptActive(concept)
        }
        item.buttonEditConcept.setOnClickListener {
          ConceptDialogs.showConceptFormDialog(this@ConceptsActivity, existing = concept) { draft ->
            setResult(Activity.RESULT_OK)
            viewModel.updateConcept(concept.id, draft)
          }
        }
        item.buttonDeleteConcept.setOnClickListener {
          ConceptDialogs.showDeleteConceptDialog(this@ConceptsActivity, concept.name) {
            setResult(Activity.RESULT_OK)
            viewModel.deleteConcept(concept.id)
          }
        }

        conceptsContainer.addView(item.root)
      }
    }

    state.message?.let { message ->
      Snackbar.make(root, message, Snackbar.LENGTH_LONG).show()
      viewModel.messageShown()
    }
  }

  private fun emptyCard(value: String) = TextView(this).apply {
    text = value
    textSize = 15f
    setTextColor(getColor(R.color.text_secondary))
    setBackgroundResource(R.drawable.payment_item_background)
    setPadding(40, 28, 40, 28)
    val margin = resources.getDimensionPixelSize(R.dimen.payment_item_margin)
    layoutParams = LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT,
      LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { setMargins(0, 0, 0, margin) }
  }
}
