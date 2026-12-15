package com.example.paymentacademy.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.example.paymentacademy.R
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.domain.ConceptDraft
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

object ConceptDialogs {
  private val KIND_PAIRS = listOf(
    Concept.KIND_SERVICE to R.string.concept_kind_service,
    Concept.KIND_PRODUCT to R.string.concept_kind_product,
  )

  fun showConceptFormDialog(
    context: Context,
    existing: Concept? = null,
    onSave: (ConceptDraft) -> Unit,
  ) {
    val density = context.resources.displayMetrics.density
    val pad = (20 * density).toInt()
    val spacing = (12 * density).toInt()

    val container = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, (12 * density).toInt(), pad, 0)
    }

    val nameLayout = TextInputLayout(context).apply {
      hint = context.getString(R.string.concept_name_hint)
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      )
    }
    val nameInput = TextInputEditText(nameLayout.context).apply {
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      maxLines = 1
      setText(existing?.name.orEmpty())
    }
    nameLayout.addView(nameInput)
    container.addView(nameLayout)

    val kindLabels = KIND_PAIRS.map { context.getString(it.second) }
    val currentKindLabel = KIND_PAIRS.firstOrNull { it.first == existing?.kind }
      ?.let { context.getString(it.second) }
      ?: context.getString(R.string.concept_kind_service)

    val kindLayout = TextInputLayout(
      context,
      null,
      com.google.android.material.R.attr.textInputOutlinedExposedDropdownMenuStyle,
    ).apply {
      hint = context.getString(R.string.concept_kind_hint)
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = spacing }
    }
    val kindAutoComplete = MaterialAutoCompleteTextView(kindLayout.context).apply {
      inputType = InputType.TYPE_NULL
      setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, kindLabels))
      setText(currentKindLabel, false)
    }
    kindLayout.addView(kindAutoComplete)
    container.addView(kindLayout)

    val priceNioLayout = TextInputLayout(context).apply {
      hint = context.getString(R.string.concept_price_nio_hint)
      prefixText = "C$ "
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = spacing }
    }
    val priceNioInput = TextInputEditText(priceNioLayout.context).apply {
      inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
      maxLines = 1
      existing?.defaultPriceNio?.let { setText(plainAmount(it)) }
    }
    priceNioLayout.addView(priceNioInput)
    container.addView(priceNioLayout)

    val priceUsdLayout = TextInputLayout(context).apply {
      hint = context.getString(R.string.concept_price_usd_hint)
      prefixText = "$ "
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = spacing }
    }
    val priceUsdInput = TextInputEditText(priceUsdLayout.context).apply {
      inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
      maxLines = 1
      existing?.defaultPriceUsd?.let { setText(plainAmount(it)) }
    }
    priceUsdLayout.addView(priceUsdInput)
    container.addView(priceUsdLayout)

    val activeSwitch = MaterialSwitch(context).apply {
      text = context.getString(R.string.concept_active_switch)
      isChecked = existing?.isActive ?: true
      setTextColor(ContextCompat.getColor(context, R.color.text_primary))
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = spacing }
    }
    container.addView(activeSwitch)

    val isDefaultConcept = existing?.isSystemDefault == true
    if (isDefaultConcept) {
      kindLayout.visibility = android.view.View.GONE
      activeSwitch.visibility = android.view.View.GONE
    }

    val scrollView = ScrollView(context).apply {
      addView(container)
    }

    val dialog = MaterialAlertDialogBuilder(context)
      .setTitle(if (existing == null) R.string.new_concept else R.string.edit_concept_title)
      .setView(scrollView)
      .setNegativeButton(R.string.cancel, null)
      .setPositiveButton(R.string.save_changes, null)
      .create()

    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val cleanName = nameInput.text?.toString()?.trim().orEmpty()
        nameLayout.error = if (cleanName.isBlank()) "El nombre es obligatorio." else null

        val rawNio = priceNioInput.text?.toString()?.trim()?.replace(',', '.').orEmpty()
        val rawUsd = priceUsdInput.text?.toString()?.trim()?.replace(',', '.').orEmpty()
        val parsedNio = if (rawNio.isBlank()) null else rawNio.toDoubleOrNull()
        val parsedUsd = if (rawUsd.isBlank()) null else rawUsd.toDoubleOrNull()

        priceNioLayout.error =
          if (rawNio.isNotBlank() && (parsedNio == null || parsedNio < 0.0)) "Monto inválido" else null
        priceUsdLayout.error =
          if (rawUsd.isNotBlank() && (parsedUsd == null || parsedUsd < 0.0)) "Monto inválido" else null

        if (nameLayout.error != null || priceNioLayout.error != null || priceUsdLayout.error != null) {
          return@setOnClickListener
        }

        val selectedKindLabel = kindAutoComplete.text?.toString().orEmpty()
        val selectedKind = KIND_PAIRS.firstOrNull {
          context.getString(it.second) == selectedKindLabel
        }?.first ?: Concept.KIND_SERVICE

        onSave(
          ConceptDraft(
            name = cleanName,
            kind = selectedKind,
            defaultPriceNio = parsedNio?.takeIf { it > 0.0 },
            defaultPriceUsd = parsedUsd?.takeIf { it > 0.0 },
            isActive = activeSwitch.isChecked,
          ),
        )
        dialog.dismiss()
      }
    }
    dialog.show()
  }

  fun showDeleteConceptDialog(
    context: Context,
    conceptName: String,
    onConfirmDelete: () -> Unit,
  ) {
    val dialog = MaterialAlertDialogBuilder(context)
      .setTitle(R.string.delete_concept_title)
      .setMessage(context.getString(R.string.delete_concept_message, conceptName))
      .setNegativeButton(R.string.cancel, null)
      .setPositiveButton(R.string.delete_concept_confirm) { _, _ ->
        onConfirmDelete()
      }
      .create()

    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
        setTextColor(ContextCompat.getColor(context, R.color.status_expired_text))
        backgroundTintList = ColorStateList.valueOf(
          ContextCompat.getColor(context, R.color.status_expired_container),
        )
      }
    }
    dialog.show()
  }

  private fun plainAmount(value: Double): String =
    value.toBigDecimal().stripTrailingZeros().toPlainString()
}
