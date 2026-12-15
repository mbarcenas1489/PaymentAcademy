package com.example.paymentacademy.data.model

import com.example.paymentacademy.domain.CurrencyFormatter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Concept(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  val name: String,
  val kind: String = KIND_SERVICE,
  @SerialName("system_code") val systemCode: String? = null,
  @SerialName("default_price_nio") val defaultPriceNio: Double? = null,
  @SerialName("default_price_usd") val defaultPriceUsd: Double? = null,
  @SerialName("is_active") val isActive: Boolean = true,
  @SerialName("IsDelete") val isDelete: Boolean = false,
  @SerialName("created_at") val createdAt: String = "",
  @SerialName("updated_at") val updatedAt: String = "",
  val isSyncPending: Boolean = false,
) {
  val isMonthlyFee: Boolean
    get() = systemCode == SYSTEM_MONTHLY_FEE ||
      name.trim().equals("Mensualidad", ignoreCase = true)

  val isEnrollment: Boolean
    get() = systemCode == SYSTEM_ENROLLMENT ||
      name.trim().equals("Matrícula", ignoreCase = true) ||
      name.trim().equals("Matricula", ignoreCase = true)

  val isSystemDefault: Boolean
    get() = isMonthlyFee || isEnrollment

  fun defaultPriceFor(currency: String?): Double? =
    if (CurrencyFormatter.normalizeCurrency(currency) == CurrencyFormatter.CURRENCY_USD) {
      defaultPriceUsd?.takeIf { it > 0.0 }
    } else {
      defaultPriceNio?.takeIf { it > 0.0 }
    }

  companion object {
    const val KIND_SERVICE = "service"
    const val KIND_PRODUCT = "product"
    const val SYSTEM_MONTHLY_FEE = "monthly_fee"
    const val SYSTEM_ENROLLMENT = "enrollment"
  }
}
