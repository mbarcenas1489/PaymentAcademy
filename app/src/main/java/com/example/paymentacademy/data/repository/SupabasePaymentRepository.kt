package com.example.paymentacademy.data.repository

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.work.WorkManager
import com.example.paymentacademy.data.local.DatabaseHelper
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.data.model.MemberPaymentSummary
import com.example.paymentacademy.data.model.MemberTariffValue
import com.example.paymentacademy.data.model.PaymentSummary
import com.example.paymentacademy.domain.ConceptSaleDraft
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.InstallmentDraft
import com.example.paymentacademy.domain.OrganizationRole
import com.example.paymentacademy.domain.PaymentDraft
import com.example.paymentacademy.domain.PaymentRepository
import com.example.paymentacademy.domain.PaymentSetting
import com.example.paymentacademy.domain.PendingSyncSummary
import com.example.paymentacademy.domain.SyncAuditReport
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import java.util.UUID

@Serializable
private data class PaymentEntity(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  @SerialName("member_id") val memberId: String,
  @SerialName("concept_id") val conceptId: String? = null,
  val quantity: Int = 1,
  @SerialName("unit_price") val unitPrice: Double? = null,
  @SerialName("customer_name") val customerName: String? = null,
  val amount: Double,
  @SerialName("pending_amount") val pendingAmount: Double = 0.0,
  val currency: String = "NIO",
  @SerialName("paid_on") val paidOn: String,
  @SerialName("payment_type") val paymentType: String,
  @SerialName("payment_method") val paymentMethod: String,
  @SerialName("valid_from") val validFrom: String? = null,
  @SerialName("valid_until") val validUntil: String? = null,
  val reference: String? = null,
  val notes: String? = null,
  @SerialName("created_at") val createdAt: String,
  @SerialName("IsDelete") val isDelete: Boolean = false,
)

@Serializable
internal data class UpsertPaymentRecord(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  @SerialName("member_id") val memberId: String,
  @SerialName("concept_id") val conceptId: String?,
  val quantity: Int,
  @SerialName("unit_price") val unitPrice: Double?,
  @SerialName("customer_name") val customerName: String?,
  val amount: Double,
  @SerialName("pending_amount") val pendingAmount: Double,
  val currency: String,
  @SerialName("paid_on") val paidOn: String,
  @SerialName("payment_type") val paymentType: String,
  @SerialName("payment_method") val paymentMethod: String,
  @SerialName("valid_from") val validFrom: String?,
  @SerialName("valid_until") val validUntil: String?,
  val reference: String?,
  val notes: String?,
  @SerialName("IsDelete") val isDelete: Boolean,
)

@Serializable
private data class AppConfigurationEntity(
  @SerialName("Id") val id: String? = null,
  @SerialName("SettingName") val settingName: String? = null,
  @SerialName("settingname") val settingNameLower: String? = null,
  @SerialName("setting_name") val settingNameSnake: String? = null,
  val value: JsonElement? = null,
  @SerialName("Value") val valueUpper: JsonElement? = null,
)

class SupabasePaymentRepository(
  private val client: SupabaseClient,
  private val context: Context,
) : PaymentRepository {
  private val dbHelper = DatabaseHelper(context)
  private val organizationScope = OrganizationScope(client, context)

  override suspend fun restoreSession(): Boolean {
    client.auth.awaitInitialization()
    return client.auth.currentSessionOrNull() != null
  }

  override suspend fun signIn(email: String, password: String) {
    val previousPending = withContext(Dispatchers.IO) { getAllPendingSyncSummary() }
    check(!previousPending.hasPendingChanges) {
      "Hay ${previousPending.totalCount} cambios locales pendientes. No se cambiará de cuenta para evitar perderlos."
    }
    client.auth.signInWith(Email) {
      this.email = email
      this.password = password
    }
    cancelSyncWork()
    organizationScope.clear()
    runCatching {
      SupabaseConceptRepository(client, context).sync()
      SupabaseMemberRepository(client, context).sync()
      sync()
    }.onFailure { error ->
      android.util.Log.w("PaymentRepository", "La sincronización inicial se reintentará.", error)
      com.example.paymentacademy.worker.SyncWorker.schedule(context)
    }
  }

  override suspend fun signOut() {
    val pending = withContext(Dispatchers.IO) { getAllPendingSyncSummary() }
    check(!pending.hasPendingChanges) {
      "Hay ${pending.totalCount} cambios pendientes. Sincronízalos antes de cerrar sesión."
    }
    cancelSyncWork()
    try {
      client.auth.signOut()
    } finally {
      organizationScope.clear()
      withContext(Dispatchers.IO) { dbHelper.clearAllData() }
    }
  }

  override suspend fun getPendingSyncSummary(): PendingSyncSummary = withContext(Dispatchers.IO) {
    pendingSyncSummary(organizationScope.activeOrganizationId())
  }

  override suspend fun synchronizePendingChanges(): PendingSyncSummary =
    withContext(Dispatchers.IO) {
      SupabaseConceptRepository(client, context).sync()
      SupabaseMemberRepository(client, context).sync()
      sync()
      pendingSyncSummary(organizationScope.activeOrganizationId())
    }

  override suspend fun getCurrentOrganizationRole(): OrganizationRole =
    runCatching {
      OrganizationRole.fromRemoteValue(organizationScope.activeMembership().role)
    }.getOrDefault(OrganizationRole.STAFF)

  override suspend fun auditSynchronization(): SyncAuditReport = withContext(Dispatchers.IO) {
    val organizationId = organizationScope.activeOrganizationId()
    val remoteMemberIds = client.from("members")
      .select { filter { eq("organization_id", organizationId) } }
      .decodeList<Member>()
      .filter { !it.isDelete && !it.isGeneric }
      .mapTo(mutableSetOf()) { it.id }
    val remotePaymentIds = client.from("payments")
      .select { filter { eq("organization_id", organizationId) } }
      .decodeList<PaymentEntity>()
      .filter { !it.isDelete }
      .mapTo(mutableSetOf()) { it.id }

    val allLocalMemberIds = localIds(
      "members",
      "organization_id = ? AND is_deleted = 0 AND (is_generic IS NULL OR is_generic = 0)",
      arrayOf(organizationId),
    )
    val synchronizedLocalMemberIds = localIds(
      "members",
      "organization_id = ? AND sync_pending = 0 AND is_deleted = 0 AND (is_generic IS NULL OR is_generic = 0)",
      arrayOf(organizationId),
    )
    val allLocalPaymentIds = localIds(
      "payments",
      "organization_id = ? AND is_deleted = 0",
      arrayOf(organizationId),
    )
    val visibleLocalPaymentIds = localIds(
      "payments",
      "organization_id = ? AND is_deleted = 0",
      arrayOf(organizationId),
    )
    val synchronizedVisiblePaymentIds = localIds(
      "payments",
      "organization_id = ? AND sync_pending = 0 AND is_deleted = 0",
      arrayOf(organizationId),
    )
    val pending = pendingSyncSummary(organizationId)

    SyncAuditReport(
      localMemberCount = allLocalMemberIds.size,
      remoteMemberCount = remoteMemberIds.size,
      localPaymentCount = visibleLocalPaymentIds.size,
      remotePaymentCount = remotePaymentIds.size,
      membersMissingLocally = (remoteMemberIds - allLocalMemberIds).size,
      synchronizedMembersMissingRemotely =
        (synchronizedLocalMemberIds - remoteMemberIds).size,
      paymentsMissingLocally = (remotePaymentIds - allLocalPaymentIds).size,
      synchronizedPaymentsMissingRemotely =
        (synchronizedVisiblePaymentIds - remotePaymentIds).size,
      pendingChanges = pending.totalCount,
    )
  }

  override suspend fun getPayments(
    fromDate: String?,
    toDate: String?,
    memberId: String?,
    resultLimit: Long?,
    onlyConceptSales: Boolean,
    conceptId: String?,
  ): List<PaymentSummary> = withContext(Dispatchers.IO) {
    val organizationId = organizationScope.activeOrganizationId()
    com.example.paymentacademy.worker.SyncWorker.schedule(context)

    val list = mutableListOf<PaymentSummary>()
    val db = dbHelper.readableDatabase
    val setting = ensureLocalPaymentSetting()
    val memberTariffs = SupabaseMemberRepository.readLocalMemberTariffs(dbHelper)
    var selection = "p.organization_id = ? AND p.is_deleted = 0 AND (m.is_deleted IS NULL OR m.is_deleted = 0)"
    val args = mutableListOf(organizationId)

    if (fromDate != null) {
      selection += " AND p.paid_on >= ?"
      args.add(fromDate)
    }
    if (toDate != null) {
      selection += " AND p.paid_on <= ?"
      args.add(toDate)
    }
    if (memberId != null) {
      selection += " AND p.member_id = ?"
      args.add(memberId)
    }
    if (onlyConceptSales) {
      selection += " AND (p.valid_from IS NULL OR p.valid_from = '' OR p.payment_type = 'concept')"
    }
    if (conceptId != null) {
      selection += " AND p.concept_id = ?"
      args.add(conceptId)
    }

    var query = """
        SELECT p.*, m.full_name as member_name, m.document_number as member_document,
               m.is_generic as member_is_generic, c.name as concept_name
        FROM payments p
        LEFT JOIN members m
          ON p.member_id = m.id AND p.organization_id = m.organization_id
        LEFT JOIN concepts c
          ON p.concept_id = c.id AND p.organization_id = c.organization_id
        WHERE $selection
        ORDER BY p.paid_on DESC, p.created_at DESC
    """
    if (resultLimit != null) query += " LIMIT $resultLimit"

    db.rawQuery(query, args.toTypedArray()).use { cursor ->
      while (cursor.moveToNext()) {
        val mId = cursor.getString(cursor.getColumnIndexOrThrow("member_id"))
        val amount = cursor.getDouble(cursor.getColumnIndexOrThrow("amount"))
        val rawPending = cursor.getColumnIndex("pending_amount")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getDouble) ?: 0.0
        val currency = cursor.getColumnIndex("currency")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getString)
          .let(CurrencyFormatter::normalizeCurrency)
        val rowConceptId = cursor.getColumnIndex("concept_id")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getString)
        val rowConceptName = cursor.getColumnIndex("concept_name")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getString)
        val rowQuantity = cursor.getColumnIndex("quantity")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getInt) ?: 1
        val rowUnitPrice = cursor.getColumnIndex("unit_price")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getDouble)
        val rowCustomerName = cursor.getColumnIndex("customer_name")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let(cursor::getString)
        val isGenericMember = cursor.getColumnIndex("member_is_generic")
          .takeIf { it >= 0 && !cursor.isNull(it) }
          ?.let { cursor.getInt(it) == 1 } ?: false
        val paymentType = cursor.getString(cursor.getColumnIndexOrThrow("payment_type"))
        val rowValidFrom = cursor.getString(cursor.getColumnIndexOrThrow("valid_from"))
        val rowValidUntil = cursor.getString(cursor.getColumnIndexOrThrow("valid_until"))
        val hasValidity = !rowValidFrom.isNullOrBlank() && !rowValidUntil.isNullOrBlank() && paymentType != "concept"
        val isConcept = !hasValidity

        list.add(
          PaymentSummary(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            organizationId = cursor.getString(cursor.getColumnIndexOrThrow("organization_id")),
            memberId = mId,
            memberName = cursor.getString(cursor.getColumnIndexOrThrow("member_name")) ?: "Desconocido",
            memberDocument = cursor.getString(cursor.getColumnIndexOrThrow("member_document")),
            isGenericMember = isGenericMember,
            conceptId = rowConceptId,
            conceptName = rowConceptName,
            quantity = rowQuantity.coerceAtLeast(1),
            unitPrice = rowUnitPrice,
            customerName = rowCustomerName,
            amount = amount,
            pendingAmount = resolveEffectivePendingAmount(
              amount = amount,
              rawPending = rawPending,
              currency = currency,
              setting = setting,
              memberTariff = memberTariffs[mId],
              isConceptSale = isConcept,
            ),
            currency = currency,
            paidOn = cursor.getString(cursor.getColumnIndexOrThrow("paid_on")),
            paymentType = paymentType,
            paymentMethod = cursor.getString(cursor.getColumnIndexOrThrow("payment_method")),
            validFrom = cursor.getString(cursor.getColumnIndexOrThrow("valid_from")),
            validUntil = cursor.getString(cursor.getColumnIndexOrThrow("valid_until")),
            reference = cursor.getString(cursor.getColumnIndexOrThrow("reference")),
            notes = cursor.getString(cursor.getColumnIndexOrThrow("notes")),
            createdAt = cursor.getString(cursor.getColumnIndexOrThrow("created_at")),
            isDelete = false,
            isSyncPending = cursor.getInt(cursor.getColumnIndexOrThrow("sync_pending")) == 1,
          ),
        )
      }
    }
    list
  }

  override suspend fun getMemberPaymentSummaries(): List<MemberPaymentSummary> = withContext(Dispatchers.IO) {
    val organizationId = organizationScope.activeOrganizationId()
    com.example.paymentacademy.worker.SyncWorker.schedule(context)

    val setting = ensureLocalPaymentSetting()
    val memberTariffs = SupabaseMemberRepository.readLocalMemberTariffs(dbHelper)
    val list = mutableListOf<MemberPaymentSummary>()
    val query = """
        SELECT m.id as member_id, m.organization_id, m.full_name, m.document_number, m.email, m.phone, m.status as member_status, m.notes as member_notes,
               p.id as last_payment_id, p.amount as last_amount, p.pending_amount as last_pending_amount, p.currency as last_currency,
               p.paid_on as last_paid_on, p.payment_type as last_payment_type,
               p.payment_method as last_payment_method, p.valid_from as last_valid_from, p.valid_until as last_valid_until
        FROM members m
        LEFT JOIN payments p ON p.id = (
            SELECT id FROM payments
            WHERE organization_id = m.organization_id
              AND member_id = m.id
              AND is_deleted = 0
              AND valid_from IS NOT NULL AND valid_from != ''
              AND valid_until IS NOT NULL AND valid_until != ''
              AND payment_type != 'concept'
            ORDER BY valid_until DESC, created_at DESC LIMIT 1
        )
        WHERE m.organization_id = ? AND m.is_deleted = 0 AND (m.is_generic IS NULL OR m.is_generic = 0)
        ORDER BY m.full_name ASC
    """

    dbHelper.readableDatabase.rawQuery(query, arrayOf(organizationId)).use { cursor ->
      while (cursor.moveToNext()) {
        val mId = cursor.getString(cursor.getColumnIndexOrThrow("member_id"))
        val pendingIdx = cursor.getColumnIndex("last_pending_amount")
        val currencyIdx = cursor.getColumnIndex("last_currency")
        val notesIdx = cursor.getColumnIndex("member_notes")
        val lastAmount = if (!cursor.isNull(cursor.getColumnIndexOrThrow("last_amount"))) {
          cursor.getDouble(cursor.getColumnIndexOrThrow("last_amount"))
        } else {
          null
        }
        val rawPending = if (pendingIdx >= 0 && !cursor.isNull(pendingIdx)) {
          cursor.getDouble(pendingIdx)
        } else {
          0.0
        }
        val lastCurrency = if (currencyIdx >= 0 && !cursor.isNull(currencyIdx)) {
          CurrencyFormatter.normalizeCurrency(cursor.getString(currencyIdx))
        } else {
          CurrencyFormatter.CURRENCY_NIO
        }
        val effectivePending = if (lastAmount != null) {
          resolveEffectivePendingAmount(
            amount = lastAmount,
            rawPending = rawPending,
            currency = lastCurrency,
            setting = setting,
            memberTariff = memberTariffs[mId],
            isConceptSale = false,
          )
        } else {
          null
        }
        list.add(
          MemberPaymentSummary(
            memberId = mId,
            organizationId = cursor.getString(cursor.getColumnIndexOrThrow("organization_id")),
            fullName = cursor.getString(cursor.getColumnIndexOrThrow("full_name")),
            documentNumber = cursor.getString(cursor.getColumnIndexOrThrow("document_number")),
            email = cursor.getString(cursor.getColumnIndexOrThrow("email")),
            phone = cursor.getString(cursor.getColumnIndexOrThrow("phone")),
            memberStatus = cursor.getString(cursor.getColumnIndexOrThrow("member_status")),
            notes = if (notesIdx >= 0 && !cursor.isNull(notesIdx)) cursor.getString(notesIdx) else null,
            lastPaymentId = cursor.getString(cursor.getColumnIndexOrThrow("last_payment_id")),
            lastAmount = lastAmount,
            lastPendingAmount = effectivePending,
            lastCurrency = lastCurrency,
            lastPaidOn = cursor.getString(cursor.getColumnIndexOrThrow("last_paid_on")),
            lastPaymentType = cursor.getString(cursor.getColumnIndexOrThrow("last_payment_type")),
            lastPaymentMethod = cursor.getString(cursor.getColumnIndexOrThrow("last_payment_method")),
            lastValidFrom = cursor.getString(cursor.getColumnIndexOrThrow("last_valid_from")),
            lastValidUntil = cursor.getString(cursor.getColumnIndexOrThrow("last_valid_until")),
          ),
        )
      }
    }
    list
  }

  override suspend fun getPaymentSetting(): PaymentSetting = withContext(Dispatchers.IO) {
    runCatching { syncDownAppConfiguration() }
    readLocalPaymentSetting() ?: PaymentSetting()
  }

  private suspend fun ensureLocalPaymentSetting(): PaymentSetting {
    runCatching { syncDownAppConfiguration() }
    return readLocalPaymentSetting() ?: PaymentSetting()
  }

  private fun readLocalPaymentSetting(): PaymentSetting? {
    val db = dbHelper.readableDatabase
    db.query(
      "app_configuration",
      arrayOf("value_json"),
      "LOWER(setting_name) IN (?, ?)",
      arrayOf("playmentsetting", "paymentsetting"),
      null,
      null,
      null,
    ).use { cursor ->
      if (cursor.moveToFirst()) {
        val raw = cursor.getString(0)
        if (!raw.isNullOrBlank()) {
          return parsePaymentSettingJson(raw)
        }
      }
    }
    return null
  }

  private fun resolveEffectivePendingAmount(
    amount: Double,
    rawPending: Double,
    currency: String,
    setting: PaymentSetting,
    memberTariff: MemberTariffValue? = null,
    isConceptSale: Boolean = false,
  ): Double {
    if (rawPending <= 0.0) return 0.0
    if (isConceptSale) return rawPending.coerceAtLeast(0.0)
    val configuredTotal = memberTariff?.monthlyTariffFor(currency)
      ?: setting.monthlyTariffFor(currency)
    if (amount >= configuredTotal) return 0.0
    return (configuredTotal - amount).coerceAtLeast(0.0)
  }

  private fun parsePaymentSettingJson(rawJson: String): PaymentSetting = runCatching {
    val normalized = rawJson.trim().let {
      if (it.startsWith("\"") && it.endsWith("\"")) {
        JSONTokener(it).nextValue().toString()
      } else {
        it
      }
    }
    val obj = JSONObject(normalized)
    val monthDollar = obj.optDouble(
      "AmountMonthDollar",
      obj.optDouble(
        "amountMonthDollar",
        obj.optDouble("AmountMonth", obj.optDouble("amountMonth", 20.0)),
      ),
    )
    val monthCordoba = obj.optDouble(
      "AmountMonthCordoba",
      obj.optDouble("amountMonthCordoba", 750.0),
    )
    val biweek = obj.optDouble("AmountBiweek", obj.optDouble("amountBiweek", 10.0))
    val day = obj.optDouble("AmountDay", obj.optDouble("amountDay", 3.0))
    PaymentSetting(
      amountMonthDollar = if (monthDollar > 0) monthDollar else 20.0,
      amountMonthCordoba = if (monthCordoba > 0) monthCordoba else 750.0,
      amountBiweek = if (biweek > 0) biweek else 10.0,
      amountDay = if (day > 0) day else 3.0,
    )
  }.getOrDefault(PaymentSetting())

  override suspend fun createPayment(payment: PaymentDraft): String = withContext(Dispatchers.IO) {
    val orgId = organizationScope.activeOrganizationId()
    val hasValidity = !payment.validFrom.isNullOrBlank() && !payment.validUntil.isNullOrBlank()
    if (hasValidity) {
      ensureValidityAvailableLocal(payment, organizationId = orgId)
    }

    val newId = UUID.randomUUID().toString()
    val today = LocalDate.now().toString()
    val pendingVal = payment.pendingAmount.coerceAtLeast(0.0)
    val normalizedCurrency = CurrencyFormatter.normalizeCurrency(payment.currency)
    val initialNote = if (pendingVal > 0.0) {
      val auditLine =
        "[Abono inicial el ${payment.paidOn}: ${CurrencyFormatter.formatCurrency(payment.amount, normalizedCurrency)} | Saldo pendiente: ${CurrencyFormatter.formatCurrency(pendingVal, normalizedCurrency)}]"
      if (!payment.notes.isNullOrBlank()) "${payment.notes.trim()}\n$auditLine" else auditLine
    } else {
      payment.notes
    }

    val values = ContentValues().apply {
      put("id", newId)
      put("organization_id", orgId)
      put("member_id", payment.memberId)
      if (!payment.conceptId.isNullOrBlank()) put("concept_id", payment.conceptId) else putNull("concept_id")
      put("quantity", 1)
      putNull("unit_price")
      putNull("customer_name")
      put("amount", payment.amount)
      put("pending_amount", pendingVal)
      put("currency", normalizedCurrency)
      put("paid_on", payment.paidOn)
      put("payment_type", if (hasValidity) payment.paymentType else "concept")
      put("payment_method", payment.paymentMethod)
      if (hasValidity) {
        put("valid_from", payment.validFrom)
        put("valid_until", payment.validUntil)
      } else {
        putNull("valid_from")
        putNull("valid_until")
      }
      put("reference", payment.reference)
      put("notes", initialNote)
      put("created_at", today)
      put("sync_pending", 1)
      put("is_deleted", 0)
    }
    dbHelper.writableDatabase.insert("payments", null, values)

    com.example.paymentacademy.worker.SyncWorker.schedule(context)
    newId
  }

  override suspend fun updatePayment(paymentId: String, payment: PaymentDraft) = withContext(Dispatchers.IO) {
    check(getCurrentOrganizationRole().canManagePayments) {
      "Tu rol no permite editar pagos."
    }
    val organizationId = organizationScope.activeOrganizationId()
    val hasValidity = !payment.validFrom.isNullOrBlank() && !payment.validUntil.isNullOrBlank()
    if (hasValidity) {
      ensureValidityAvailableLocal(payment, paymentId, organizationId)
    }
    val normalizedCurrency = CurrencyFormatter.normalizeCurrency(payment.currency)

    val values = ContentValues().apply {
      put("member_id", payment.memberId)
      if (!payment.conceptId.isNullOrBlank()) put("concept_id", payment.conceptId) else putNull("concept_id")
      put("quantity", 1)
      putNull("unit_price")
      putNull("customer_name")
      put("amount", payment.amount)
      put("pending_amount", payment.pendingAmount.coerceAtLeast(0.0))
      put("currency", normalizedCurrency)
      put("paid_on", payment.paidOn)
      put("payment_type", if (hasValidity) payment.paymentType else "concept")
      put("payment_method", payment.paymentMethod)
      if (hasValidity) {
        put("valid_from", payment.validFrom)
        put("valid_until", payment.validUntil)
      } else {
        putNull("valid_from")
        putNull("valid_until")
      }
      put("reference", payment.reference)
      put("notes", payment.notes)
      put("sync_pending", 1)
    }
    val rows = dbHelper.writableDatabase.update(
      "payments",
      values,
      "id = ? AND organization_id = ?",
      arrayOf(paymentId, organizationId),
    )
    if (rows == 0) error("No tienes permiso para editar este pago o no existe localmente.")

    com.example.paymentacademy.worker.SyncWorker.schedule(context)
  }

  override suspend fun createConceptSale(sale: ConceptSaleDraft): String = withContext(Dispatchers.IO) {
    val orgId = organizationScope.activeOrganizationId()
    require(sale.quantity > 0) { "La cantidad debe ser mayor a cero." }
    require(sale.unitPrice > 0.0) { "El precio unitario debe ser mayor a cero." }
    require(sale.amountPaid > 0.0) { "El monto abonado hoy debe ser mayor a cero." }

    val newId = UUID.randomUUID().toString()
    val today = LocalDate.now().toString()
    val pendingVal = sale.pendingAmount.coerceAtLeast(0.0)
    val normalizedCurrency = CurrencyFormatter.normalizeCurrency(sale.currency)
    val cleanCustomerName = sale.customerName?.trim()?.ifBlank { null }
    val initialNote = if (pendingVal > 0.0) {
      val auditLine =
        "[Abono inicial el ${sale.paidOn}: ${CurrencyFormatter.formatCurrency(sale.amountPaid, normalizedCurrency)} | Saldo pendiente: ${CurrencyFormatter.formatCurrency(pendingVal, normalizedCurrency)}]"
      if (!sale.notes.isNullOrBlank()) "${sale.notes.trim()}\n$auditLine" else auditLine
    } else {
      sale.notes?.trim()?.ifBlank { null }
    }

    val values = ContentValues().apply {
      put("id", newId)
      put("organization_id", orgId)
      put("member_id", sale.memberId)
      put("concept_id", sale.conceptId)
      put("quantity", sale.quantity)
      put("unit_price", sale.unitPrice)
      if (cleanCustomerName != null) put("customer_name", cleanCustomerName) else putNull("customer_name")
      put("amount", sale.amountPaid)
      put("pending_amount", pendingVal)
      put("currency", normalizedCurrency)
      put("paid_on", sale.paidOn)
      put("payment_type", "concept")
      put("payment_method", sale.paymentMethod)
      putNull("valid_from")
      putNull("valid_until")
      put("reference", sale.reference?.trim()?.ifBlank { null })
      put("notes", initialNote)
      put("created_at", today)
      put("sync_pending", 1)
      put("is_deleted", 0)
    }
    dbHelper.writableDatabase.insert("payments", null, values)

    com.example.paymentacademy.worker.SyncWorker.schedule(context)
    newId
  }

  override suspend fun updateConceptSale(paymentId: String, sale: ConceptSaleDraft) =
    withContext(Dispatchers.IO) {
      check(getCurrentOrganizationRole().canManagePayments) {
        "Tu rol no permite editar ventas."
      }
      val organizationId = organizationScope.activeOrganizationId()
      require(sale.quantity > 0) { "La cantidad debe ser mayor a cero." }
      require(sale.unitPrice > 0.0) { "El precio unitario debe ser mayor a cero." }
      require(sale.amountPaid > 0.0) { "El monto abonado debe ser mayor a cero." }

      val normalizedCurrency = CurrencyFormatter.normalizeCurrency(sale.currency)
      val cleanCustomerName = sale.customerName?.trim()?.ifBlank { null }
      val values = ContentValues().apply {
        put("member_id", sale.memberId)
        put("concept_id", sale.conceptId)
        put("quantity", sale.quantity)
        put("unit_price", sale.unitPrice)
        if (cleanCustomerName != null) put("customer_name", cleanCustomerName) else putNull("customer_name")
        put("amount", sale.amountPaid)
        put("pending_amount", sale.pendingAmount.coerceAtLeast(0.0))
        put("currency", normalizedCurrency)
        put("paid_on", sale.paidOn)
        put("payment_type", "concept")
        put("payment_method", sale.paymentMethod)
        putNull("valid_from")
        putNull("valid_until")
        put("reference", sale.reference?.trim()?.ifBlank { null })
        put("notes", sale.notes?.trim()?.ifBlank { null })
        put("sync_pending", 1)
      }
      val rows = dbHelper.writableDatabase.update(
        "payments",
        values,
        "id = ? AND organization_id = ?",
        arrayOf(paymentId, organizationId),
      )
      if (rows == 0) error("No tienes permiso para editar esta venta o no existe localmente.")

      com.example.paymentacademy.worker.SyncWorker.schedule(context)
    }

  override suspend fun registerInstallment(
    payment: PaymentSummary,
    installment: InstallmentDraft,
  ): PaymentSummary = withContext(Dispatchers.IO) {
    check(getCurrentOrganizationRole().canManagePayments) {
      "Tu rol no permite registrar abonos."
    }
    val organizationId = organizationScope.activeOrganizationId()
    val currentPending = payment.pendingAmount
    val instAmount = installment.installmentAmount
    val normalizedCurrency = CurrencyFormatter.normalizeCurrency(payment.currency)
    check(instAmount > 0.0) { "El monto del abono debe ser mayor a cero." }
    check(instAmount <= currentPending) {
      "El abono no puede superar el saldo pendiente (${CurrencyFormatter.formatCurrency(currentPending, normalizedCurrency)})."
    }

    val newPaidAmount = payment.amount + instAmount
    val newPendingAmount = (currentPending - instAmount).coerceAtLeast(0.0)
    var currentNotes = payment.notes
    var currentReference = payment.reference
    if (currentNotes == null || currentReference == null) {
      dbHelper.readableDatabase.query(
        "payments",
        arrayOf("notes", "reference"),
        "id = ? AND organization_id = ?",
        arrayOf(payment.id, organizationId),
        null,
        null,
        null,
      ).use { cursor ->
        if (cursor.moveToFirst()) {
          if (currentNotes == null) currentNotes = cursor.getString(0)
          if (currentReference == null) currentReference = cursor.getString(1)
        }
      }
    }
    val auditLine =
      "[Abono el ${installment.paidOn}: +${CurrencyFormatter.formatCurrency(instAmount, normalizedCurrency)} (${installment.paymentMethod}) | Saldo restante: ${CurrencyFormatter.formatCurrency(newPendingAmount, normalizedCurrency)}]" +
        (if (!installment.notes.isNullOrBlank()) " - ${installment.notes.trim()}" else "")
    val updatedNotes = if (!currentNotes.isNullOrBlank()) {
      "${currentNotes.trim()}\n$auditLine"
    } else {
      auditLine
    }
    val updatedReference = installment.reference?.trim()?.ifBlank { null } ?: currentReference

    val values = ContentValues().apply {
      put("amount", newPaidAmount)
      put("pending_amount", newPendingAmount)
      put("currency", normalizedCurrency)
      put("paid_on", installment.paidOn)
      put("payment_method", installment.paymentMethod)
      put("reference", updatedReference)
      put("notes", updatedNotes)
      put("sync_pending", 1)
    }

    val rows = dbHelper.writableDatabase.update(
      "payments",
      values,
      "id = ? AND organization_id = ?",
      arrayOf(payment.id, organizationId),
    )
    if (rows == 0) error("No fue posible registrar el abono localmente.")

    com.example.paymentacademy.worker.SyncWorker.schedule(context)
    payment.copy(
      amount = newPaidAmount,
      pendingAmount = newPendingAmount,
      currency = normalizedCurrency,
      paidOn = installment.paidOn,
      paymentMethod = installment.paymentMethod,
      reference = updatedReference,
      notes = updatedNotes,
      isSyncPending = true,
    )
  }

  override suspend fun deletePayment(paymentId: String) = withContext(Dispatchers.IO) {
    check(getCurrentOrganizationRole().canManagePayments) {
      "Tu rol no permite eliminar pagos."
    }
    val organizationId = organizationScope.activeOrganizationId()
    val values = ContentValues().apply {
      put("is_deleted", 1)
      put("sync_pending", 1)
    }
    val rows = dbHelper.writableDatabase.update(
      "payments",
      values,
      "id = ? AND organization_id = ?",
      arrayOf(paymentId, organizationId),
    )
    if (rows == 0) error("No tienes permiso para eliminar este pago o no existe localmente.")

    com.example.paymentacademy.worker.SyncWorker.schedule(context)
  }

  suspend fun sync() {
    val organizationId = organizationScope.activeOrganizationId()
    syncUpPayments(organizationId)
    syncDownPayments(organizationId)
    runCatching { syncDownAppConfiguration() }
  }

  private suspend fun syncDownAppConfiguration() {
    val rows = runCatching {
      client.from("AppConfiguration").select().decodeList<AppConfigurationEntity>()
    }.getOrElse {
      runCatching {
        client.from("appconfiguration").select().decodeList<AppConfigurationEntity>()
      }.getOrDefault(emptyList())
    }
    if (rows.isEmpty()) return
    val db = dbHelper.writableDatabase
    for (row in rows) {
      val name = row.settingName ?: row.settingNameLower ?: row.settingNameSnake ?: continue
      val rawValue = row.value ?: row.valueUpper ?: continue
      val jsonStr = if (rawValue is JsonPrimitive && rawValue.isString) {
        rawValue.content
      } else {
        rawValue.toString()
      }
      val values = ContentValues().apply {
        put("setting_name", name)
        put("value_json", jsonStr)
      }
      db.insertWithOnConflict("app_configuration", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
  }

  private suspend fun syncDownPayments(organizationId: String) {
    val remotePayments = client.from("payments")
      .select { filter { eq("organization_id", organizationId) } }
      .decodeList<PaymentEntity>()
    val db = dbHelper.writableDatabase
    val pendingLocalIds = mutableSetOf<String>()
    db.query(
      "payments",
      arrayOf("id"),
      "organization_id = ? AND sync_pending = 1",
      arrayOf(organizationId),
      null,
      null,
      null,
    ).use { cursor ->
      while (cursor.moveToNext()) {
        pendingLocalIds.add(cursor.getString(0))
      }
    }

    db.beginTransaction()
    try {
      for (payment in remotePayments) {
        if (payment.id in pendingLocalIds) continue
        val values = ContentValues().apply {
          put("id", payment.id)
          put("organization_id", payment.organizationId)
          put("member_id", payment.memberId)
          if (payment.conceptId != null) put("concept_id", payment.conceptId) else putNull("concept_id")
          put("quantity", payment.quantity.coerceAtLeast(1))
          if (payment.unitPrice != null) put("unit_price", payment.unitPrice) else putNull("unit_price")
          if (payment.customerName != null) put("customer_name", payment.customerName) else putNull("customer_name")
          put("amount", payment.amount)
          put("pending_amount", payment.pendingAmount)
          put("currency", CurrencyFormatter.normalizeCurrency(payment.currency))
          put("paid_on", payment.paidOn)
          put("payment_type", payment.paymentType)
          put("payment_method", payment.paymentMethod)
          if (payment.validFrom != null) put("valid_from", payment.validFrom) else putNull("valid_from")
          if (payment.validUntil != null) put("valid_until", payment.validUntil) else putNull("valid_until")
          put("reference", payment.reference)
          put("notes", payment.notes)
          put("created_at", payment.createdAt)
          put("sync_pending", 0)
          put("is_deleted", if (payment.isDelete) 1 else 0)
        }
        db.insertWithOnConflict("payments", null, values, SQLiteDatabase.CONFLICT_REPLACE)
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  private suspend fun syncUpPayments(organizationId: String) {
    val db = dbHelper.readableDatabase

    val cursor = db.query(
      "payments",
      null,
      "organization_id = ? AND sync_pending = 1",
      arrayOf(organizationId),
      null,
      null,
      null,
    )
    val upserts = mutableListOf<UpsertPaymentRecord>()
    val upsertIds = mutableListOf<String>()

    cursor.use {
      while (it.moveToNext()) {
        val pendingCol = it.getColumnIndex("pending_amount")
        val currencyCol = it.getColumnIndex("currency")
        val isDeletedCol = it.getColumnIndex("is_deleted")
        val conceptCol = it.getColumnIndex("concept_id")
        val quantityCol = it.getColumnIndex("quantity")
        val unitPriceCol = it.getColumnIndex("unit_price")
        val customerNameCol = it.getColumnIndex("customer_name")
        val validFromCol = it.getColumnIndex("valid_from")
        val validUntilCol = it.getColumnIndex("valid_until")

        val isDeleted = if (isDeletedCol >= 0 && !it.isNull(isDeletedCol)) it.getInt(isDeletedCol) == 1 else false
        val conceptId = if (conceptCol >= 0 && !it.isNull(conceptCol)) it.getString(conceptCol)?.ifBlank { null } else null
        val paymentType = it.getString(it.getColumnIndexOrThrow("payment_type"))
        val rawValidFrom = if (validFromCol >= 0 && !it.isNull(validFromCol)) it.getString(validFromCol)?.ifBlank { null } else null
        val rawValidUntil = if (validUntilCol >= 0 && !it.isNull(validUntilCol)) it.getString(validUntilCol)?.ifBlank { null } else null
        val hasValidity = rawValidFrom != null && rawValidUntil != null && paymentType != "concept"

        upsertIds.add(it.getString(it.getColumnIndexOrThrow("id")))
        upserts.add(
          UpsertPaymentRecord(
            id = it.getString(it.getColumnIndexOrThrow("id")),
            organizationId = it.getString(it.getColumnIndexOrThrow("organization_id")),
            memberId = it.getString(it.getColumnIndexOrThrow("member_id")),
            conceptId = conceptId,
            quantity = if (quantityCol >= 0 && !it.isNull(quantityCol)) it.getInt(quantityCol).coerceAtLeast(1) else 1,
            unitPrice = if (unitPriceCol >= 0 && !it.isNull(unitPriceCol)) it.getDouble(unitPriceCol) else null,
            customerName = if (customerNameCol >= 0 && !it.isNull(customerNameCol)) it.getString(customerNameCol) else null,
            amount = it.getDouble(it.getColumnIndexOrThrow("amount")),
            pendingAmount = if (pendingCol >= 0 && !it.isNull(pendingCol)) it.getDouble(pendingCol) else 0.0,
            currency = if (currencyCol >= 0 && !it.isNull(currencyCol)) {
              CurrencyFormatter.normalizeCurrency(it.getString(currencyCol))
            } else {
              CurrencyFormatter.CURRENCY_NIO
            },
            paidOn = it.getString(it.getColumnIndexOrThrow("paid_on")),
            paymentType = if (hasValidity) paymentType else "concept",
            paymentMethod = it.getString(it.getColumnIndexOrThrow("payment_method")),
            validFrom = if (hasValidity) rawValidFrom else null,
            validUntil = if (hasValidity) rawValidUntil else null,
            reference = it.getString(it.getColumnIndexOrThrow("reference")),
            notes = it.getString(it.getColumnIndexOrThrow("notes")),
            isDelete = isDeleted,
          ),
        )
      }
    }

    if (upserts.isNotEmpty()) {
      try {
        runCatching {
          client.from("payments").upsert(upserts)
        }.recoverCatching {
          // Respaldo si aún no se aplicó 010 en Supabase (009 exige concept_id = null cuando hay vigencia)
          val fallback = upserts.map { rec ->
            if (rec.validFrom != null && rec.validUntil != null) rec.copy(conceptId = null) else rec
          }
          client.from("payments").upsert(fallback)
        }.getOrThrow()
        val writeDb = dbHelper.writableDatabase
        for (id in upsertIds) {
          val values = ContentValues().apply { put("sync_pending", 0) }
          writeDb.update(
            "payments",
            values,
            "id = ? AND organization_id = ?",
            arrayOf(id, organizationId),
          )
        }
      } catch (e: Exception) {
        android.util.Log.e("PaymentRepository", "Error syncing upserts", e)
        throw e
      }
    }
  }

  private fun ensureValidityAvailableLocal(
    payment: PaymentDraft,
    excludedPaymentId: String? = null,
    organizationId: String,
  ) {
    val validFrom = payment.validFrom?.takeIf { it.isNotBlank() } ?: return
    val validUntil = payment.validUntil?.takeIf { it.isNotBlank() } ?: return
    val db = dbHelper.readableDatabase
    var selection =
      "organization_id = ? AND member_id = ? AND valid_from IS NOT NULL AND valid_from != '' " +
        "AND valid_until IS NOT NULL AND valid_until != '' AND payment_type != 'concept' " +
        "AND valid_from <= ? AND valid_until >= ? AND is_deleted = 0"
    val args = mutableListOf(organizationId, payment.memberId, validUntil, validFrom)

    if (excludedPaymentId != null) {
      selection += " AND id != ?"
      args.add(excludedPaymentId)
    }

    db.query("payments", arrayOf("id"), selection, args.toTypedArray(), null, null, null).use { cursor ->
      if (cursor.count > 0) {
        error("Ya existe un pago para este miembro dentro del período de vigencia seleccionado.")
      }
    }
  }

  private companion object {
    const val SYNC_WORK_NAME = "PaymentAcademySync"
  }

  private suspend fun cancelSyncWork() {
    withContext(Dispatchers.IO) {
      WorkManager.getInstance(context).cancelUniqueWork(SYNC_WORK_NAME).result.get()
    }
  }

  private fun pendingSyncSummary(organizationId: String): PendingSyncSummary = PendingSyncSummary(
    memberCount = countRows(
      table = "members",
      selection = "organization_id = ? AND sync_pending = 1",
      selectionArgs = arrayOf(organizationId),
    ) + countRows(
      table = "member_configuration",
      selection = "sync_pending = 1",
    ),
    paymentCount = countRows(
      table = "payments",
      selection = "organization_id = ? AND sync_pending = 1",
      selectionArgs = arrayOf(organizationId),
    ),
    conceptCount = countRows(
      table = "concepts",
      selection = "organization_id = ? AND sync_pending = 1",
      selectionArgs = arrayOf(organizationId),
    ),
  )

  private fun getAllPendingSyncSummary(): PendingSyncSummary = PendingSyncSummary(
    memberCount = countRows("members", "sync_pending = 1") +
      countRows("member_configuration", "sync_pending = 1"),
    paymentCount = countRows("payments", "sync_pending = 1"),
    conceptCount = countRows("concepts", "sync_pending = 1"),
  )

  private fun countRows(
    table: String,
    selection: String,
    selectionArgs: Array<String>? = null,
  ): Int {
    dbHelper.readableDatabase.query(
      table,
      arrayOf("COUNT(*)"),
      selection,
      selectionArgs,
      null,
      null,
      null,
    ).use { cursor ->
      return if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
  }

  private fun localIds(
    table: String,
    selection: String,
    selectionArgs: Array<String>,
  ): Set<String> {
    val ids = mutableSetOf<String>()
    dbHelper.readableDatabase.query(
      table,
      arrayOf("id"),
      selection,
      selectionArgs,
      null,
      null,
      null,
    ).use { cursor ->
      while (cursor.moveToNext()) {
        ids += cursor.getString(0)
      }
    }
    return ids
  }
}
