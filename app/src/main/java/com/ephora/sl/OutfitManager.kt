package com.ephora.sl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Bloque 2 (8.24): ponerse/quitarse ropa clásica, attachments mesh/HUDs y
 * outfits completos, contra el inventario REAL (InventoryManager).
 *
 * - Lo puesto: contenido del Current Outfit (COF, FolderType 46). Cada
 *   entrada es el item_id tal cual (los links del COF valen para el sim).
 * - Wearables clásicos: AgentIsNowWearing (Low 383 / 0xFFFF017F) con la
 *   lista COMPLETA (ItemID + WearableType U8). El WearableType sale del
 *   último AgentWearablesUpdate (Low 382, lo guarda InventoryManager) o,
 *   para prendas nuevas, de heurística por nombre EN/ES (orden clásico
 *   0..15: shape, skin, hair, eyes, shirt, pants, shoes, socks, jacket,
 *   gloves, undershirt, underpants, skirt, alpha, tattoo, physics).
 *   Si el tipo no se reconoce, no se envía (toast honesto).
 * - Attachments mesh/HUDs (AssetType 6 = Object): RezSingleAttachmentFromInv
 *   (Low 395 / 0xFFFF018B) con AttachmentPt 0 (último punto guardado);
 *   quitar con DetachAttachmentIntoInv (Low 397 / 0xFFFF018D, solo
 *   AgentID + ItemID). Si el ítem es un link (AssetType 24), se usa su
 *   asset_id (el ítem real).
 * - Outfit completo: subcarpeta de Outfits (FolderType 47): se rezzan sus
 *   objetos con RezMultipleAttachmentsFromInv (Low 396 / 0xFFFF018C,
 *   firstDetachAll = true para sustituir de una vez) + AgentIsNowWearing
 *   con sus wearables.
 * - Tras vestir/desvestir: bumpCofAndBake(): re-lee la versión del COF por
 *   inventario (FetchInventoryDescendents2), la guarda en Session y pide
 *   el bake server-side (CapsManager.requestServerBake force = true) +
 *   POST best-effort a la cap IncrementCOFVersion si la seed la trae.
 *
 * Todo red va en Dispatchers.IO; nunca lanza (devuelve String de estado).
 */
object OutfitManager {

  // Orden clásico de WearableType 0..15.
  private val WEAR_KEYWORDS: List<Pair<Int, List<String>>> = listOf(
    0 to listOf("shape", "forma"),
    1 to listOf("skin", "piel"),
    2 to listOf("hair", "pelo", "cabello"),
    3 to listOf("eyes", "ojos"),
    4 to listOf("shirt", "camisa", "camiseta", "blusa"),
    5 to listOf("pants", "pantalon", "pantalón", "jeans", "vaqueros"),
    6 to listOf("shoes", "zapatos", "calzado"),
    7 to listOf("socks", "calcetin", "calcetín", "calcetines", "medias"),
    8 to listOf("jacket", "chaqueta", "cazadora"),
    9 to listOf("gloves", "guantes"),
    10 to listOf("undershirt", "camiseta interior", "ropa interior arriba"),
    11 to listOf("underpants", "underpant", "calzoncillo", "bragas", "calzoncillos", "ropa interior abajo"),
    12 to listOf("skirt", "falda"),
    13 to listOf("alpha"),
    14 to listOf("tattoo", "tatuaje"),
    15 to listOf("physics", "fisica", "física")
  )

  fun isWearableAsset(item: InventoryManager.InvItem): Boolean {
    if (item.invType == 18) return true
    if (item.type == 5 || item.type == 13) return true
    return wearableTypeByName(item.name) >= 0
  }

  fun isAttachableObject(item: InventoryManager.InvItem): Boolean {
    if (item.type == 24) return false
    return item.type == 6 || item.invType == 6 || item.invType == 5
  }

  fun isLandmark(item: InventoryManager.InvItem): Boolean {
    return item.type == 3 || item.invType == 3
  }

  private fun wearableTypeByName(name: String): Int {
    return try {
      val n = " " + name.lowercase() + " "
      for ((wt, words) in WEAR_KEYWORDS) {
        for (w in words) if (n.contains(w)) return wt
      }
      -1
    } catch (_: Throwable) { -1 }
  }

  /** WearableType conocido: mapa del último AgentWearablesUpdate, si no por nombre. */
  fun wearableTypeOf(item: InventoryManager.InvItem): Int {
    return try {
      InventoryManager.lastWearableTypes[item.itemId]
        ?: wearableTypeByName(item.name)
    } catch (_: Throwable) { -1 }
  }

  /** ID útil para rez: si es link (24), el asset_id (ítem real). */
  fun rezIdOf(item: InventoryManager.InvItem): String {
    return try {
      if (item.type == 24 && item.assetId.isNotBlank()) item.assetId else item.itemId
    } catch (_: Throwable) { item.itemId }
  }

  /** Lista actual (itemId -> tipo) según el COF + tipos conocidos. */
  suspend fun currentWearables(): List<Pair<String, Int>> = withContext(Dispatchers.IO) {
    try {
      val out = ArrayList<Pair<String, Int>>()
      for (it in InventoryManager.cofItems()) {
        val wt = wearableTypeOf(it)
        if (wt in 0..15) out.add(Pair(it.itemId, wt))
      }
      out
    } catch (_: Throwable) { emptyList() }
  }

  /** POST best-effort a la cap IncrementCOFVersion (si la seed la trae). */
  suspend fun bumpIncrementCofCap(): String = withContext(Dispatchers.IO) {
    try {
      val url = CapsManager.caps["IncrementCOFVersion"] ?: ""
      if (url.isBlank()) return@withContext "COF-CAP ausente"
      val agent = try { LoginManager.Session.agentId } catch (_: Throwable) { "" }
      if (agent.isBlank()) return@withContext "COF-CAP sin-sesion"
      val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map>" +
        "<key>agent_id</key><uuid>" + agent + "</uuid></map></llsd>"
      return@withContext try {
        val client = okhttp3.OkHttpClient.Builder()
          .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
          .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
          .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
          .followRedirects(false).build()
        val mt = "application/llsd+xml".toMediaType()
        val reqBody = body.toByteArray(Charsets.UTF_8).toRequestBody(mt)
        val req = okhttp3.Request.Builder().url(url).post(reqBody)
          .header("Content-Type", "application/llsd+xml")
          .header("Accept", "application/llsd+xml")
          .header("User-Agent", "EPHORA-SL").header("Connection", "close").build()
        client.newCall(req).execute().use { resp ->
          try { resp.body?.close() } catch (_: Throwable) {}
          "COF-CAP code=" + resp.code
        }
      } catch (e: Throwable) { "COF-CAP error=" + e.javaClass.simpleName }
    } catch (_: Throwable) { "COF-CAP error" }
  }

  /** Re-lee la versión del COF, la guarda y pide el bake (force). Nunca lanza. */
  suspend fun bumpCofAndBake(): String = withContext(Dispatchers.IO) {
    try {
      var line = ""
      try {
        val v = CapsManager.fetchCofVersionFromInventory()
        if (v > 0) {
          try { LoginManager.Session.cofVersion = v; LoginManager.Session.cofVersionSrc = "outfit" } catch (_: Throwable) {}
          line = "cof=" + v
        } else line = "cof-desconocido"
      } catch (_: Throwable) { line = "cof-error" }
      val capLine = try { bumpIncrementCofCap() } catch (_: Throwable) { "COF-CAP error" }
      val cof = try { LoginManager.Session.cofVersion } catch (_: Throwable) { 0 }
      val bake = if (cof > 0) {
        try { CapsManager.requestServerBake(cof, force = true) } catch (_: Throwable) { "BAKE-ERROR" }
      } else "BAKE-SIN-COF cof-desconocido"
      try { AgentLoop.onTick?.invoke("OUTFIT-COF " + line + " " + capLine + " " + bake) } catch (_: Throwable) {}
      line + " " + bake
    } catch (_: Throwable) { "error" }
  }

  /** Ponerse una prenda clásica (la añade a la lista completa y la envía). */
  suspend fun wearWearable(item: InventoryManager.InvItem): String = withContext(Dispatchers.IO) {
    try {
      val wt = wearableTypeOf(item)
      if (wt !in 0..15) return@withContext "Tipo de prenda no reconocido: «" + item.name.take(40) + "»"
      val cur = currentWearables().filter { it.second != wt && it.first != item.itemId }
      val ok = AgentLoop.sendAgentIsNowWearing(cur + Pair(item.itemId, wt))
      if (!ok) return@withContext "Sin conexión UDP: entra al mundo primero"
      bumpCofAndBake()
      "«" + item.name.take(40) + "» puesta"
    } catch (_: Throwable) { "Error al vestir" }
  }

  /** Quitarse una prenda/attachment del COF (wearable -> lista sin ella; resto -> detach). */
  suspend fun removeWorn(item: InventoryManager.InvItem): String = withContext(Dispatchers.IO) {
    try {
      val wt = wearableTypeOf(item)
      if (wt in 0..15 || isWearableAsset(item)) {
        val cur = currentWearables().filter { it.first != item.itemId }
        val ok = AgentLoop.sendAgentIsNowWearing(cur)
        if (!ok) return@withContext "Sin conexión UDP: entra al mundo primero"
        bumpCofAndBake()
        "«" + item.name.take(40) + "» quitada"
      } else {
        val ok = AgentLoop.sendDetachAttachment(item.itemId)
        if (!ok) return@withContext "Sin conexión UDP: entra al mundo primero"
        try { AgentLoop.onTick?.invoke("OUTFIT-DETACH item=" + item.itemId.take(8)) } catch (_: Throwable) {}
        "«" + item.name.take(40) + "» quitado"
      }
    } catch (_: Throwable) { "Error al quitar" }
  }

  /** Ponerse un objeto/HUD (RezSingleAttachmentFromInv, AttachmentPt 0). */
  suspend fun rezAttachment(item: InventoryManager.InvItem, attachPt: Int = 0): String = withContext(Dispatchers.IO) {
    try {
      val id = rezIdOf(item)
      if (id.isBlank()) return@withContext "Ítem sin ID"
      val ok = AgentLoop.sendRezSingleAttachment(id, attachPt)
      if (!ok) return@withContext "Sin conexión UDP: entra al mundo primero"
      try { AgentLoop.onTick?.invoke("OUTFIT-REZ item=" + id.take(8) + " pt=" + attachPt) } catch (_: Throwable) {}
      "«" + item.name.take(40) + "» puesto"
    } catch (_: Throwable) { "Error al poner" }
  }

  /** Quitar un attachment por su ItemID. */
  suspend fun detachAttachment(itemId: String): String = withContext(Dispatchers.IO) {
    try {
      if (itemId.isBlank()) return@withContext "Ítem sin ID"
      val ok = AgentLoop.sendDetachAttachment(itemId)
      if (!ok) return@withContext "Sin conexión UDP: entra al mundo primero"
      try { AgentLoop.onTick?.invoke("OUTFIT-DETACH item=" + itemId.take(8)) } catch (_: Throwable) {}
      "Quitado"
    } catch (_: Throwable) { "Error al quitar" }
  }

  /**
   * Vestir un outfit completo: rezza sus objetos con RezMultiple
   * (firstDetachAll = true: sustituye los actuales de una vez) y envía
   * AgentIsNowWearing con sus wearables; luego bake. Nunca lanza.
   */
  suspend fun wearOutfit(folderId: String): String = withContext(Dispatchers.IO) {
    try {
      if (folderId.isBlank()) return@withContext "Carpeta vacía"
      var page = InventoryManager.cached(folderId)
      if (page == null) page = InventoryManager.fetchFolder(folderId, false)
      val wear = ArrayList<Pair<String, Int>>()
      val objs = ArrayList<Pair<String, Int>>()
      var unknown = 0
      for (it in page.items) {
        if (isLandmark(it)) continue
        val wt = wearableTypeOf(it)
        if (wt in 0..15) wear.add(Pair(it.itemId, wt))
        else if (isAttachableObject(it)) objs.add(Pair(rezIdOf(it), 0))
        else unknown++
      }
      if (wear.isEmpty() && objs.isEmpty()) return@withContext "Ese outfit no tiene prendas reconocibles"
      var okRez = true
      if (objs.isNotEmpty() || wear.isNotEmpty()) {
        okRez = AgentLoop.sendRezMultipleAttachments(objs, true)
      }
      var okWear = true
      if (wear.isNotEmpty()) okWear = AgentLoop.sendAgentIsNowWearing(wear)
      if (!okRez && !okWear) return@withContext "Sin conexión UDP: entra al mundo primero"
      val bake = bumpCofAndBake()
      try { AgentLoop.onTick?.invoke("OUTFIT-WEAR prendas=" + wear.size + " objs=" + objs.size + " desc=" + unknown) } catch (_: Throwable) {}
      "Outfit puesto (" + wear.size + " prendas, " + objs.size + " objetos). " + bake
    } catch (_: Throwable) { "Error al vestir el outfit" }
  }
}
