package com.example.paymentacademy

import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.data.model.Member
import com.example.paymentacademy.data.model.MemberPaymentSummary
import com.example.paymentacademy.data.model.PaymentSummary
import com.example.paymentacademy.domain.ConceptDraft
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.ConceptSaleDraft
import com.example.paymentacademy.domain.CurrencyFormatter
import com.example.paymentacademy.domain.InstallmentDraft
import com.example.paymentacademy.domain.MemberRepository
import com.example.paymentacademy.domain.NewMember
import com.example.paymentacademy.domain.OrganizationRole
import com.example.paymentacademy.domain.PaymentDraft
import com.example.paymentacademy.domain.PaymentRepository
import com.example.paymentacademy.domain.PaymentSetting
import com.example.paymentacademy.domain.PendingSyncSummary
import com.example.paymentacademy.domain.SyncAuditReport
import com.example.paymentacademy.data.repository.UpsertPaymentRecord
import com.example.paymentacademy.ui.ConceptSaleFormViewModel
import com.example.paymentacademy.ui.PaymentFormViewModel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConceptSaleValidationTest {

  @Test
  fun `bulk upsert serialization always includes non-null columns even when encodeDefaults is false`() {
    val supabaseLikeJson = Json { encodeDefaults = false }
    val batch = listOf(
      UpsertPaymentRecord(
        id = "p-nio",
        organizationId = "org-1",
        memberId = "m-1",
        conceptId = "c-1",
        quantity = 1,
        unitPrice = null,
        customerName = null,
        amount = 750.0,
        pendingAmount = 0.0,
        currency = "NIO",
        paidOn = "2026-12-15",
        paymentType = "monthly_fee",
        paymentMethod = "cash",
        validFrom = "2026-12-15",
        validUntil = "2027-01-15",
        reference = null,
        notes = null,
        isDelete = false,
      ),
      UpsertPaymentRecord(
        id = "p-usd",
        organizationId = "org-1",
        memberId = "m-1",
        conceptId = "c-2",
        quantity = 2,
        unitPrice = 15.0,
        customerName = null,
        amount = 20.0,
        pendingAmount = 10.0,
        currency = "USD",
        paidOn = "2026-12-15",
        paymentType = "concept",
        paymentMethod = "cash",
        validFrom = null,
        validUntil = null,
        reference = null,
        notes = null,
        isDelete = false,
      ),
    )

    val encoded = supabaseLikeJson.parseToJsonElement(supabaseLikeJson.encodeToString(batch)).jsonArray
    for (item in encoded) {
      val obj = item.jsonObject
      assertTrue("currency must always be present", "currency" in obj)
      assertTrue("pending_amount must always be present", "pending_amount" in obj)
      assertTrue("quantity must always be present", "quantity" in obj)
      assertTrue("IsDelete must always be present", "IsDelete" in obj)
    }
  }

  @Test
  fun `default concepts identify monthly fee and enrollment via system_code`() {
    val monthly = Concept(
      id = "c-monthly",
      organizationId = "org-1",
      name = "Mensualidad",
      systemCode = Concept.SYSTEM_MONTHLY_FEE,
    )
    val enrollment = Concept(
      id = "c-enroll",
      organizationId = "org-1",
      name = "Matrícula",
      systemCode = Concept.SYSTEM_ENROLLMENT,
    )
    val custom = Concept(
      id = "c-custom",
      organizationId = "org-1",
      name = "Clase privada",
    )

    assertTrue(monthly.isMonthlyFee)
    assertTrue(monthly.isSystemDefault)
    assertTrue(enrollment.isEnrollment)
    assertTrue(enrollment.isSystemDefault)
    assertFalse(enrollment.isMonthlyFee)
    assertFalse(custom.isSystemDefault)
  }

  @Test
  fun `payment form requires validity dates only when concept is monthly fee`() {
    val viewModel = PaymentFormViewModel(
      paymentRepository = FakePaymentRepo(),
      memberRepository = FakeMemberRepo(),
      conceptRepository = FakeConceptRepo(),
      autoLoad = false,
    )

    // Mensualidad sin fechas de vigencia -> marca error de vigencia
    viewModel.save(
      paymentId = null,
      memberId = "m-1",
      conceptId = "c-monthly",
      requiresValidity = true,
      amountText = "750",
      paidOn = "2026-12-15",
      paymentType = "monthly_fee",
      paymentMethod = "cash",
      validFrom = "",
      validUntil = "",
      reference = "",
      notes = "",
    )
    assertNotNull(viewModel.uiState.value.validFromError)
    assertNotNull(viewModel.uiState.value.validUntilError)

    // Matrícula (sin vigencia, fecha de pago inválida para probar validación síncrona sin tocar Dispatchers.Main)
    viewModel.save(
      paymentId = null,
      memberId = "m-1",
      conceptId = "c-enroll",
      requiresValidity = false,
      amountText = "350",
      paidOn = "fecha-invalida",
      paymentType = "concept",
      paymentMethod = "cash",
      validFrom = null,
      validUntil = null,
      reference = "",
      notes = "",
    )
    assertNull(viewModel.uiState.value.validFromError)
    assertNull(viewModel.uiState.value.validUntilError)
    assertNotNull(viewModel.uiState.value.dateError)
  }

  @Test
  fun `payment form does not invent a monthly concept when catalog is empty`() {
    val viewModel = PaymentFormViewModel(
      paymentRepository = FakePaymentRepo(),
      memberRepository = FakeMemberRepo(),
      conceptRepository = FakeConceptRepo(),
      autoLoad = false,
    )

    viewModel.save(
      paymentId = null,
      memberId = "m-1",
      conceptId = null,
      requiresValidity = true,
      amountText = "750",
      paidOn = "fecha-invalida",
      paymentType = "monthly_fee",
      paymentMethod = "cash",
      validFrom = "2026-12-15",
      validUntil = "2027-01-15",
      reference = "",
      notes = "",
    )

    assertNotNull(viewModel.uiState.value.conceptError)
  }

  @Test
  fun `concept defaultPriceFor resolves price by selected currency`() {
    val concept = Concept(
      id = "c-1",
      organizationId = "org-1",
      name = "GI",
      kind = Concept.KIND_PRODUCT,
      defaultPriceNio = 2200.0,
      defaultPriceUsd = 60.0,
    )

    assertEquals(2200.0, concept.defaultPriceFor(CurrencyFormatter.CURRENCY_NIO))
    assertEquals(60.0, concept.defaultPriceFor(CurrencyFormatter.CURRENCY_USD))
  }

  @Test
  fun `generic customer with partial payment requires customer name`() {
    val viewModel = ConceptSaleFormViewModel(
      paymentRepository = FakePaymentRepo(),
      memberRepository = FakeMemberRepo(),
      conceptRepository = FakeConceptRepo(),
      autoLoadCatalog = false,
    )

    viewModel.save(
      paymentId = null,
      useGenericCustomer = true,
      selectedMemberId = null,
      customerNameText = "   ",
      selectedConceptId = "concept-1",
      currency = "NIO",
      quantityText = "2",
      unitPriceText = "500",
      amountPaidText = "400",
      paidOnText = "2026-12-11",
      paymentMethod = "cash",
      referenceText = "",
      notesText = "",
    )

    assertNotNull(viewModel.uiState.value.customerNameError)
  }

  @Test
  fun `amount paid exceeding quantity times unit price shows validation error`() {
    val viewModel = ConceptSaleFormViewModel(
      paymentRepository = FakePaymentRepo(),
      memberRepository = FakeMemberRepo(),
      conceptRepository = FakeConceptRepo(),
      autoLoadCatalog = false,
    )

    viewModel.save(
      paymentId = null,
      useGenericCustomer = false,
      selectedMemberId = "member-1",
      customerNameText = "",
      selectedConceptId = "concept-1",
      currency = "USD",
      quantityText = "2",
      unitPriceText = "15",
      amountPaidText = "35",
      paidOnText = "2026-12-11",
      paymentMethod = "cash",
      referenceText = "",
      notesText = "",
    )

    assertNotNull(viewModel.uiState.value.amountPaidError)
    assertNull(viewModel.uiState.value.customerNameError)
  }

  @Test
  fun `payment summary detects concept sales and displays buyer name`() {
    val sale = PaymentSummary(
      id = "p-1",
      organizationId = "org-1",
      memberId = "gen-1",
      memberName = "Cliente general",
      isGenericMember = true,
      conceptId = "c-1",
      conceptName = "Camisa",
      quantity = 2,
      unitPrice = 350.0,
      customerName = "Carlos Pérez",
      amount = 300.0,
      pendingAmount = 400.0,
      currency = "NIO",
      paidOn = "2026-12-11",
      paymentType = "concept",
      paymentMethod = "cash",
      createdAt = "2026-12-11",
    )

    assertTrue(sale.isConceptSale)
    assertEquals("Carlos Pérez", sale.displayCustomerName)
  }

  private class FakeMemberRepo : MemberRepository {
    override suspend fun getMembers(): List<Member> = emptyList()
    override suspend fun ensureGenericMember(): Member = Member(
      id = "generic-1",
      organizationId = "org-1",
      fullName = "Cliente general",
      status = "active",
      joinedOn = "2026-12-11",
      createdAt = "2026-12-11",
      updatedAt = "2026-12-11",
      isGeneric = true,
    )
    override suspend fun createMember(member: NewMember) = Unit
  }

  private class FakeConceptRepo : ConceptRepository {
    override suspend fun getConcepts(onlyActive: Boolean): List<Concept> = emptyList()
    override suspend fun createConcept(draft: ConceptDraft): Concept =
      throw UnsupportedOperationException()
    override suspend fun updateConcept(conceptId: String, draft: ConceptDraft) = Unit
    override suspend fun deleteConcept(conceptId: String) = Unit
  }

  private class FakePaymentRepo : PaymentRepository {
    override suspend fun restoreSession(): Boolean = false
    override suspend fun signIn(email: String, password: String) = Unit
    override suspend fun signOut() = Unit
    override suspend fun getPendingSyncSummary(): PendingSyncSummary = PendingSyncSummary()
    override suspend fun synchronizePendingChanges(): PendingSyncSummary = PendingSyncSummary()
    override suspend fun getCurrentOrganizationRole(): OrganizationRole = OrganizationRole.OWNER
    override suspend fun auditSynchronization(): SyncAuditReport =
      throw UnsupportedOperationException()
    override suspend fun getPayments(
      fromDate: String?,
      toDate: String?,
      memberId: String?,
      resultLimit: Long?,
      onlyConceptSales: Boolean,
      conceptId: String?,
    ): List<PaymentSummary> = emptyList()
    override suspend fun getMemberPaymentSummaries(): List<MemberPaymentSummary> = emptyList()
    override suspend fun getPaymentSetting(): PaymentSetting = PaymentSetting()
    override suspend fun createPayment(payment: PaymentDraft): String = "p-1"
    override suspend fun updatePayment(paymentId: String, payment: PaymentDraft) = Unit
    override suspend fun createConceptSale(sale: ConceptSaleDraft): String = "sale-1"
    override suspend fun updateConceptSale(paymentId: String, sale: ConceptSaleDraft) = Unit
    override suspend fun registerInstallment(
      payment: PaymentSummary,
      installment: InstallmentDraft,
    ): PaymentSummary = payment
    override suspend fun deletePayment(paymentId: String) = Unit
  }
}
