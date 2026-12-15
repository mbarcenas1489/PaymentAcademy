package com.example.paymentacademy.data.repository

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.paymentacademy.data.local.DatabaseHelper
import com.example.paymentacademy.data.model.Concept
import com.example.paymentacademy.domain.ConceptDraft
import com.example.paymentacademy.domain.ConceptRepository
import com.example.paymentacademy.domain.OrganizationRole
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.util.UUID

@Serializable
internal data class UpsertConceptRecord(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  val name: String,
  val kind: String,
  @SerialName("system_code") val systemCode: String?,
  @SerialName("default_price_nio") val defaultPriceNio: Double?,
  @SerialName("default_price_usd") val defaultPriceUsd: Double?,
  @SerialName("is_active") val isActive: Boolean,
  @SerialName("IsDelete") val isDelete: Boolean,
)

@Serializable
internal data class LegacyUpsertConceptRecord(
  val id: String,
  @SerialName("organization_id") val organizationId: String,
  val name: String,
  val kind: String,
  @SerialName("default_price_nio") val defaultPriceNio: Double?,
  @SerialName("default_price_usd") val defaultPriceUsd: Double?,
  @SerialName("is_active") val isActive: Boolean,
  @SerialName("IsDelete") val isDelete: Boolean,
)

class SupabaseConceptRepository(
  private val client: SupabaseClient,
  private val context: Context,
) : ConceptRepository {
  private val dbHelper = DatabaseHelper(context)
  private val organizationScope = OrganizationScope(client, context)

  override suspend fun getConcepts(onlyActive: Boolean): List<Concept> =
    withContext(Dispatchers.IO) {
      val organizationId = organizationScope.activeOrganizationId()
      if (readLocalConcepts(organizationId, onlyActive = false).isEmpty()) {
        runCatching { syncDown(organizationId) }
      }
      com.example.paymentacademy.worker.SyncWorker.schedule(context)
      readLocalConcepts(organizationId, onlyActive)
    }

  private fun readLocalConcepts(organizationId: String, onlyActive: Boolean): List<Concept> {
    val list = mutableListOf<Concept>()
    var selection = "organization_id = ? AND is_deleted = 0"
    if (onlyActive) {
      selection += " AND is_active = 1"
    }
    val orderBy =
      "CASE system_code " +
        "WHEN 'monthly_fee' THEN 0 " +
        "WHEN 'enrollment' THEN 1 " +
        "ELSE 2 END, name COLLATE NOCASE ASC"

    dbHelper.readableDatabase.query(
      "concepts",
      null,
      selection,
      arrayOf(organizationId),
      null,
      null,
      orderBy,
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val sysCol = cursor.getColumnIndex("system_code")
        val nioCol = cursor.getColumnIndex("default_price_nio")
        val usdCol = cursor.getColumnIndex("default_price_usd")
        val activeCol = cursor.getColumnIndex("is_active")
        list.add(
          Concept(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            organizationId = cursor.getString(cursor.getColumnIndexOrThrow("organization_id")),
            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
            kind = cursor.getString(cursor.getColumnIndexOrThrow("kind")) ?: Concept.KIND_SERVICE,
            systemCode = if (sysCol >= 0 && !cursor.isNull(sysCol)) cursor.getString(sysCol) else null,
            defaultPriceNio = if (nioCol >= 0 && !cursor.isNull(nioCol)) cursor.getDouble(nioCol) else null,
            defaultPriceUsd = if (usdCol >= 0 && !cursor.isNull(usdCol)) cursor.getDouble(usdCol) else null,
            isActive = if (activeCol >= 0 && !cursor.isNull(activeCol)) cursor.getInt(activeCol) == 1 else true,
            isDelete = false,
            createdAt = cursor.getString(cursor.getColumnIndexOrThrow("created_at")).orEmpty(),
            updatedAt = cursor.getString(cursor.getColumnIndexOrThrow("updated_at")).orEmpty(),
            isSyncPending = cursor.getInt(cursor.getColumnIndexOrThrow("sync_pending")) == 1,
          ),
        )
      }
    }
    return list.sortedWith(
      compareBy<Concept> {
        when {
          it.isMonthlyFee -> 0
          it.isEnrollment -> 1
          else -> 2
        }
      }.thenBy { it.name.lowercase() },
    )
  }

  override suspend fun createConcept(draft: ConceptDraft): Concept = withContext(Dispatchers.IO) {
    ensureCanManageConcepts()
    val organizationId = organizationScope.activeOrganizationId()
    val cleanName = draft.name.trim()
    require(cleanName.isNotEmpty()) { "El nombre del concepto es obligatorio." }

    val newId = UUID.randomUUID().toString()
    val today = LocalDate.now().toString()
    val normalizedKind = normalizeKind(draft.kind)
    val systemCode = inferSystemCode(cleanName)
    val values = ContentValues().apply {
      put("id", newId)
      put("organization_id", organizationId)
      put("name", cleanName)
      put("kind", normalizedKind)
      if (systemCode != null) put("system_code", systemCode) else putNull("system_code")
      if (draft.defaultPriceNio != null) put("default_price_nio", draft.defaultPriceNio) else putNull("default_price_nio")
      if (draft.defaultPriceUsd != null) put("default_price_usd", draft.defaultPriceUsd) else putNull("default_price_usd")
      put("is_active", if (draft.isActive) 1 else 0)
      put("created_at", today)
      put("updated_at", today)
      put("sync_pending", 1)
      put("is_deleted", 0)
    }
    dbHelper.writableDatabase.insert("concepts", null, values)

    val synced = runCatching { syncUp(organizationId) }.isSuccess
    com.example.paymentacademy.worker.SyncWorker.schedule(context)
    Concept(
      id = newId,
      organizationId = organizationId,
      name = cleanName,
      kind = normalizedKind,
      systemCode = systemCode,
      defaultPriceNio = draft.defaultPriceNio,
      defaultPriceUsd = draft.defaultPriceUsd,
      isActive = draft.isActive,
      createdAt = today,
      updatedAt = today,
      isSyncPending = !synced,
    )
  }

  override suspend fun updateConcept(conceptId: String, draft: ConceptDraft) =
    withContext(Dispatchers.IO) {
      ensureCanManageConcepts()
      val organizationId = organizationScope.activeOrganizationId()
      val cleanName = draft.name.trim()
      require(cleanName.isNotEmpty()) { "El nombre del concepto es obligatorio." }

      val existing = readLocalConcepts(organizationId, onlyActive = false)
        .firstOrNull { it.id == conceptId }
      val enforcedActive = if (existing?.isSystemDefault == true) true else draft.isActive
      val enforcedName = if (existing?.isMonthlyFee == true) DEFAULT_MONTHLY_NAME else cleanName
      val systemCode = existing?.systemCode ?: inferSystemCode(enforcedName)

      val today = LocalDate.now().toString()
      val values = ContentValues().apply {
        put("name", enforcedName)
        put("kind", if (existing?.isSystemDefault == true) Concept.KIND_SERVICE else normalizeKind(draft.kind))
        if (systemCode != null) put("system_code", systemCode) else putNull("system_code")
        if (draft.defaultPriceNio != null) put("default_price_nio", draft.defaultPriceNio) else putNull("default_price_nio")
        if (draft.defaultPriceUsd != null) put("default_price_usd", draft.defaultPriceUsd) else putNull("default_price_usd")
        put("is_active", if (enforcedActive) 1 else 0)
        put("updated_at", today)
        put("sync_pending", 1)
      }
      val rows = dbHelper.writableDatabase.update(
        "concepts",
        values,
        "id = ? AND organization_id = ?",
        arrayOf(conceptId, organizationId),
      )
      if (rows == 0) error("No fue posible encontrar el concepto localmente.")

      runCatching { syncUp(organizationId) }
      com.example.paymentacademy.worker.SyncWorker.schedule(context)
    }

  override suspend fun deleteConcept(conceptId: String) = withContext(Dispatchers.IO) {
    ensureCanManageConcepts()
    val organizationId = organizationScope.activeOrganizationId()
    val existing = readLocalConcepts(organizationId, onlyActive = false)
      .firstOrNull { it.id == conceptId }
    check(existing?.isSystemDefault != true) {
      "Los conceptos por defecto (Mensualidad y Matrícula) no se pueden eliminar."
    }

    val today = LocalDate.now().toString()
    val values = ContentValues().apply {
      put("is_deleted", 1)
      put("updated_at", today)
      put("sync_pending", 1)
    }
    val rows = dbHelper.writableDatabase.update(
      "concepts",
      values,
      "id = ? AND organization_id = ?",
      arrayOf(conceptId, organizationId),
    )
    if (rows == 0) error("No fue posible encontrar el concepto localmente.")

    runCatching { syncUp(organizationId) }
    com.example.paymentacademy.worker.SyncWorker.schedule(context)
  }

  suspend fun sync() {
    val organizationId = organizationScope.activeOrganizationId()
    syncUp(organizationId)
    syncDown(organizationId)
  }

  private suspend fun syncUp(organizationId: String) {
    val pending = mutableListOf<UpsertConceptRecord>()
    val pendingIds = mutableListOf<String>()
    dbHelper.readableDatabase.query(
      "concepts",
      null,
      "organization_id = ? AND sync_pending = 1",
      arrayOf(organizationId),
      null,
      null,
      null,
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val id = cursor.getString(cursor.getColumnIndexOrThrow("id"))
        val sysCol = cursor.getColumnIndex("system_code")
        val nioCol = cursor.getColumnIndex("default_price_nio")
        val usdCol = cursor.getColumnIndex("default_price_usd")
        val activeCol = cursor.getColumnIndex("is_active")
        val delCol = cursor.getColumnIndex("is_deleted")
        pendingIds.add(id)
        pending.add(
          UpsertConceptRecord(
            id = id,
            organizationId = cursor.getString(cursor.getColumnIndexOrThrow("organization_id")),
            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
            kind = normalizeKind(cursor.getString(cursor.getColumnIndexOrThrow("kind"))),
            systemCode = if (sysCol >= 0 && !cursor.isNull(sysCol)) cursor.getString(sysCol) else null,
            defaultPriceNio = if (nioCol >= 0 && !cursor.isNull(nioCol)) cursor.getDouble(nioCol) else null,
            defaultPriceUsd = if (usdCol >= 0 && !cursor.isNull(usdCol)) cursor.getDouble(usdCol) else null,
            isActive = if (activeCol >= 0 && !cursor.isNull(activeCol)) cursor.getInt(activeCol) == 1 else true,
            isDelete = if (delCol >= 0 && !cursor.isNull(delCol)) cursor.getInt(delCol) == 1 else false,
          ),
        )
      }
    }

    if (pending.isEmpty()) return

    // Reconciliar conceptos base (monthly_fee / enrollment) creados localmente con los remotos
    val systemPending = pending.filter { !it.systemCode.isNullOrBlank() }
    if (systemPending.isNotEmpty()) {
      val remoteConcepts = runCatching {
        client.from("concepts")
          .select { filter { eq("organization_id", organizationId) } }
          .decodeList<Concept>()
      }.getOrDefault(emptyList())

      for (localSys in systemPending) {
        val remoteMatch = remoteConcepts.firstOrNull { remote ->
          remote.systemCode == localSys.systemCode ||
            (localSys.systemCode == Concept.SYSTEM_MONTHLY_FEE && remote.isMonthlyFee) ||
            (localSys.systemCode == Concept.SYSTEM_ENROLLMENT && remote.isEnrollment)
        }
        if (remoteMatch != null && remoteMatch.id != localSys.id) {
          reconcileConceptIdLocally(organizationId, localSys.id, remoteMatch)
          pending.removeAll { it.id == localSys.id }
          pendingIds.remove(localSys.id)
        }
      }
    }

    if (pending.isNotEmpty()) {
      runCatching {
        client.from("concepts").upsert(pending)
      }.recoverCatching {
        // Respaldo si aún no se ha ejecutado 010_default_payment_concepts.sql en Supabase
        val legacy = pending.map {
          LegacyUpsertConceptRecord(
            id = it.id,
            organizationId = it.organizationId,
            name = it.name,
            kind = it.kind,
            defaultPriceNio = it.defaultPriceNio,
            defaultPriceUsd = it.defaultPriceUsd,
            isActive = it.isActive,
            isDelete = it.isDelete,
          )
        }
        client.from("concepts").upsert(legacy)
      }.getOrThrow()

      val writeDb = dbHelper.writableDatabase
      for (id in pendingIds) {
        val values = ContentValues().apply { put("sync_pending", 0) }
        writeDb.update(
          "concepts",
          values,
          "id = ? AND organization_id = ?",
          arrayOf(id, organizationId),
        )
      }
    }
  }

  private fun reconcileConceptIdLocally(
    organizationId: String,
    oldLocalId: String,
    remoteConcept: Concept,
  ) {
    val writeDb = dbHelper.writableDatabase
    writeDb.beginTransaction()
    try {
      val rePoint = ContentValues().apply { put("concept_id", remoteConcept.id) }
      writeDb.update(
        "payments",
        rePoint,
        "concept_id = ? AND organization_id = ?",
        arrayOf(oldLocalId, organizationId),
      )
      writeDb.delete(
        "concepts",
        "id = ? AND organization_id = ?",
        arrayOf(oldLocalId, organizationId),
      )
      saveRemoteConceptLocally(remoteConcept, writeDb)
      writeDb.setTransactionSuccessful()
    } finally {
      writeDb.endTransaction()
    }
  }

  private fun saveRemoteConceptLocally(concept: Concept, db: SQLiteDatabase) {
    val inferredSystemCode = concept.systemCode ?: when {
      concept.isMonthlyFee -> Concept.SYSTEM_MONTHLY_FEE
      concept.isEnrollment -> Concept.SYSTEM_ENROLLMENT
      else -> null
    }
    val values = ContentValues().apply {
      put("id", concept.id)
      put("organization_id", concept.organizationId)
      put("name", concept.name)
      put("kind", normalizeKind(concept.kind))
      if (inferredSystemCode != null) put("system_code", inferredSystemCode) else putNull("system_code")
      if (concept.defaultPriceNio != null) {
        put("default_price_nio", concept.defaultPriceNio)
      } else {
        putNull("default_price_nio")
      }
      if (concept.defaultPriceUsd != null) {
        put("default_price_usd", concept.defaultPriceUsd)
      } else {
        putNull("default_price_usd")
      }
      put("is_active", if (concept.isActive) 1 else 0)
      put("created_at", concept.createdAt)
      put("updated_at", concept.updatedAt)
      put("sync_pending", 0)
      put("is_deleted", if (concept.isDelete) 1 else 0)
    }
    db.insertWithOnConflict("concepts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
  }

  private suspend fun syncDown(organizationId: String) {
    val remoteConcepts = client.from("concepts")
      .select { filter { eq("organization_id", organizationId) } }
      .decodeList<Concept>()

    val db = dbHelper.writableDatabase
    val localConcepts = readLocalConcepts(organizationId, onlyActive = false)
    val pendingLocalIds = localConcepts.filter { it.isSyncPending }.mapTo(mutableSetOf()) { it.id }

    db.beginTransaction()
    try {
      for (remote in remoteConcepts) {
        if (remote.id in pendingLocalIds) continue
        // Si existía un concepto base local sin sincronizar (ej. rol staff) con otro ID, reconciliarlo
        val duplicateLocalDefault = localConcepts.firstOrNull { local ->
          local.id != remote.id &&
            !local.isSyncPending &&
            ((remote.isMonthlyFee && local.isMonthlyFee) || (remote.isEnrollment && local.isEnrollment))
        }
        if (duplicateLocalDefault != null) {
          val rePoint = ContentValues().apply { put("concept_id", remote.id) }
          db.update(
            "payments",
            rePoint,
            "concept_id = ? AND organization_id = ?",
            arrayOf(duplicateLocalDefault.id, organizationId),
          )
          db.delete(
            "concepts",
            "id = ? AND organization_id = ?",
            arrayOf(duplicateLocalDefault.id, organizationId),
          )
        }
        saveRemoteConceptLocally(remote, db)
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  private suspend fun ensureCanManageConcepts() {
    val role = runCatching {
      OrganizationRole.fromRemoteValue(organizationScope.activeMembership().role)
    }.getOrDefault(OrganizationRole.STAFF)
    check(role.canManageConcepts) {
      "Tu rol no permite administrar el catálogo de conceptos."
    }
  }

  private fun normalizeKind(kind: String?): String =
    if (kind == Concept.KIND_PRODUCT) Concept.KIND_PRODUCT else Concept.KIND_SERVICE

  private fun inferSystemCode(name: String): String? = when {
    name.trim().equals(DEFAULT_MONTHLY_NAME, ignoreCase = true) -> Concept.SYSTEM_MONTHLY_FEE
    name.trim().equals(DEFAULT_ENROLLMENT_NAME, ignoreCase = true) ||
      name.trim().equals("Matricula", ignoreCase = true) -> Concept.SYSTEM_ENROLLMENT
    else -> null
  }

  private companion object {
    const val DEFAULT_MONTHLY_NAME = "Mensualidad"
    const val DEFAULT_ENROLLMENT_NAME = "Matrícula"
  }
}
