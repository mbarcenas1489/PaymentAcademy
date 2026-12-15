package com.example.paymentacademy.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PaymentSummary(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  @SerialName("member_id") val memberId: String,
  @SerialName("member_name") val memberName: String,
  @SerialName("member_document") val memberDocument: String? = null,
  @SerialName("is_generic_member") val isGenericMember: Boolean = false,
  @SerialName("concept_id") val conceptId: String? = null,
  @SerialName("concept_name") val conceptName: String? = null,
  val quantity: Int = 1,
  @SerialName("unit_price") val unitPrice: Double? = null,
  @SerialName("customer_name") val customerName: String? = null,
  @SerialName("subscription_id") val subscriptionId: String? = null,
  @SerialName("plan_name") val planName: String? = null,
  val amount: Double,
  @SerialName("pending_amount") val pendingAmount: Double = 0.0,
  val currency: String = "NIO",
  @SerialName("paid_on") val paidOn: String,
  @SerialName("payment_type") val paymentType: String = "monthly_fee",
  @SerialName("payment_method") val paymentMethod: String,
  @SerialName("valid_from") val validFrom: String? = null,
  @SerialName("valid_until") val validUntil: String? = null,
  val reference: String? = null,
  val notes: String? = null,
  @SerialName("created_at") val createdAt: String,
  @SerialName("IsDelete") val isDelete: Boolean = false,
  val isSyncPending: Boolean = false,
) {
  val hasValidity: Boolean
    get() = !validFrom.isNullOrBlank() && !validUntil.isNullOrBlank() && paymentType != "concept"

  val isConceptSale: Boolean
    get() = !hasValidity && (!conceptId.isNullOrBlank() || paymentType == "concept" || paymentType == "enrollment")

  val isMultiItemOrGenericSale: Boolean
    get() = isGenericMember || unitPrice != null || quantity > 1

  val displayCustomerName: String
    get() = customerName?.trim()?.takeIf { it.isNotEmpty() } ?: memberName
}

@Serializable
data class NewPaymentRecord(
  @SerialName("organization_id") val organizationId: String,
  @SerialName("member_id") val memberId: String,
  val amount: Double,
  @SerialName("pending_amount") val pendingAmount: Double = 0.0,
  val currency: String = "NIO",
  @SerialName("paid_on") val paidOn: String,
  @SerialName("payment_type") val paymentType: String,
  @SerialName("payment_method") val paymentMethod: String,
  @SerialName("valid_from") val validFrom: String,
  @SerialName("valid_until") val validUntil: String,
  val reference: String? = null,
  val notes: String? = null,
)

@Serializable
data class UpdatePaymentRecord(
  @SerialName("member_id") val memberId: String,
  val amount: Double,
  @SerialName("pending_amount") val pendingAmount: Double = 0.0,
  val currency: String = "NIO",
  @SerialName("paid_on") val paidOn: String,
  @SerialName("payment_type") val paymentType: String,
  @SerialName("payment_method") val paymentMethod: String,
  @SerialName("valid_from") val validFrom: String,
  @SerialName("valid_until") val validUntil: String,
  val reference: String? = null,
  val notes: String? = null,
)

@Serializable
data class PaymentMutationResult(val id: String)
