package com.example.paymentacademy.domain

import com.example.paymentacademy.data.model.Concept

data class ConceptDraft(
  val name: String,
  val kind: String = Concept.KIND_SERVICE,
  val defaultPriceNio: Double? = null,
  val defaultPriceUsd: Double? = null,
  val isActive: Boolean = true,
)

interface ConceptRepository {
  suspend fun getConcepts(onlyActive: Boolean = false): List<Concept>
  suspend fun createConcept(draft: ConceptDraft): Concept
  suspend fun updateConcept(conceptId: String, draft: ConceptDraft)
  suspend fun deleteConcept(conceptId: String)
}
