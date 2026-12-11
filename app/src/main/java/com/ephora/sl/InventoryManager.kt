package com.ephora.sl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Bloque 2 (8.24): inventario REAL de Second Life vía capabilities HTTP
 * (FetchInventoryDescendents2 para el inventario propio, FetchLib2 para
 * la biblioteca). Sin UDP: son POST LLSD-XML a las URLs que trae la seed
 * del login (ver CapsManager.WANT).
 *
 * Cuerpo (libopenmetaverse InventoryManager): agent_id, folder_id,
 * owner_id, sort_order 0, fetch_folders true, fetch_items true. La
 * respuesta trae "folders" [{folder_id, parent_id, type, name, ...}] e
 * "items" [{item_id, parent_id, name, type, inv_type, asset_id, desc}].
 * Las claves se leen con tolerancia (distintas versiones del sim usan
 * mayúsculas o alias); los números LLSD llegan como Long.
 *
 * Tipos de carpeta (FolderType oficial): 3 = Landmarks, 46 = Current
 * Outfit (COF), 47 = Outfit (subcarpeta de un conjunto), 48 = My Outfits.
 * Tipos de asset (AssetType oficial): 3 = Landmark, 5 = Clothing,
 * 6 = Object, 13 = Bodypart, 20 = Animation, 21 = Gesture, 24 = Link
 * (el COF está lleno de links: su asset_id apunta al ítem real).
 *
 * Caché en memoria por folderId (nunca se inventa contenido: sin
 * conexión o sin carpeta, listas vacías + estado honesto en paneles).
 * Todo red va en Dispatchers.IO; nunca lanza.
 */
object InventoryManager {

  data class InvFolder(
    val folderId: String,
    val parentId: String,
    val name: String,
    val typeDefault: Int,
    val version: Int = 0
  )

  data class InvItem(
    val itemId: String,
    val parentId: String,
    val name: String,
    /** AssetType oficial (3 landmark, 5 ropa, 6 objeto, 13 parte cuerpo, 24 link...). */
    val type: Int,
    /** InventoryType (18 = wearable...). -1 si el sim no lo trae. */
    val invType: Int,
    val assetId: String,
    val desc: String
  )

  data class FolderPage(val folders: List<InvFolder>, val items: List<InvItem>)

  private data class CachedPage(val page: FolderPage, val atMs: Long)

  private val cache = LinkedHashMap<String, CachedPage>()
  @Volatile private var lastLandmarks: List<WorldMapManager.Landmark> = emptyList()
  @Volatile private var lastLandmarksMs: Long = 0L
  /** Último AgentWearablesUpdate parseado: (itemId COF -> WearableType 0..15). */
  @Volatile var lastWearableTypes: Map<String, Int> = emptyMap()
    private set

  private fun str(m: Map<*, *>, vararg keys: String): String {
    for (k in keys) {
      val v = m[k] ?: continue
      val s = v.toString().trim()
      if (s.isNotEmpty()) return s
    }
    return ""
  }

  private fun num(m: Map<*, *>, vararg keys: String): Int {
    for (k in keys) {
      val v = m[k] ?: continue
      val n = (v as? Number)?.toInt() ?: v.toString().trim().toIntOrNull() ?: continue
      return n
    }
    return -1
  }

  /** AssetType desde número o string del sim ("clothing", "landmark", ...). -1 si desconocido. */
  private fun assetTypeOf(m: Map<*, *>, vararg keys: String): Int {
    for (k in keys) {
      val v = m[k] ?: continue
      if (v is Number) return v.toInt()
      val s = v.toString().trim()
      if (s.isEmpty()) continue
      s.toIntOrNull()?.let { return it }
      when (s.lowercase()) {
        "texture" -> return 0
        "sound", "snd_wav" -> return 1
        "callcard", "callingcard" -> return 2
        "landmark" -> return 3
        "script" -> return 4
        "clothing" -> return 5
        "object" -> return 6
        "notecard" -> return 7
        "category" -> return 8
        "lsltext" -> return 10
        "lslbyte" -> return 11
        "txtr_tga", "img_tga", "jpeg" -> return 12
        "bodypart" -> return 13
        "animatn", "animation" -> return 20
        "gesture" -> return 21
        "simstate" -> return 22
        "link" -> return 24
        "link_f", "link_folder" -> return 25
        "mesh" -> return 49
        "widget" -> return 40
      }
    }
    return -1
  }

  private fun parseFolderEntry(fm: Map<*, *>, fallbackParent: String): InvFolder? {
    // Lumiya: las carpetas viajan en "categories" con category_id (o folder_id),
    // parent_id, name, type/type_default, version.
    val fid = str(fm, "folder_id", "folderid", "folderID", "category_id", "categoryid", "id")
    if (fid.isBlank()) return null
    return InvFolder(
      fid,
      str(fm, "parent_id", "parentid").ifBlank { fallbackParent },
      str(fm, "name"),
      num(fm, "type", "type_default", "folder_type").let { if (it < 0) -1 else it },
      (num(fm, "version")).let { if (it < 0) 0 else it }
    )
  }

  private fun parseItemEntry(em: Map<*, *>, fallbackParent: String): InvItem? {
    val iid = str(em, "item_id", "itemid", "itemID", "id")
    if (iid.isBlank()) return null
    return InvItem(
      iid,
      str(em, "parent_id", "parentid").ifBlank { fallbackParent },
      str(em, "name"),
      assetTypeOf(em, "type", "asset_type"),
      num(em, "inv_type", "invtype", "inventory_type"),
      str(em, "asset_id", "assetid", "assetID"),
      str(em, "desc", "description")
    )
  }

  private fun readLlsdValue(parser: org.xmlpull.v1.XmlPullParser, depth: Int, nodes: IntArray): Any? {
    require(depth < 32 && ++nodes[0] <= 60000) { "llsd-limite" }
    require(parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) { "llsd-valor" }
    return when (parser.name) {
      "map" -> {
        val out = LinkedHashMap<String, Any?>()
        while (true) {
          val event = parser.next()
          if (event == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "map") break
          if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
            require(parser.name == "key") { "llsd-map-key" }
            val key = parser.nextText()
            require(parser.nextTag() == org.xmlpull.v1.XmlPullParser.START_TAG) { "llsd-map-value" }
            out[key] = readLlsdValue(parser, depth + 1, nodes)
          }
        }
        out
      }
      "array" -> {
        val out = ArrayList<Any?>()
        while (true) {
          val event = parser.next()
          if (event == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "array") break
          if (event == org.xmlpull.v1.XmlPullParser.START_TAG) out.add(readLlsdValue(parser, depth + 1, nodes))
          require(out.size <= 60000) { "llsd-array-limite" }
        }
        out
      }
      else -> {
        val tag = parser.name
        val value = try { parser.nextText().trim() } catch (_: Throwable) { "" }
        when (tag) {
          "boolean" -> value == "1" || value.equals("true", ignoreCase = true)
          "integer", "int" -> value.toLongOrNull() ?: 0L
          "real" -> value.toDoubleOrNull() ?: 0.0
          "undef" -> null
          else -> value
        }
      }
    }
  }

  private fun parseLlsdMap(txt: String): Map<*, *>? {
    return try {
      if (txt.isBlank() || txt.length > 2_000_000) return null
      val parser = android.util.Xml.newPullParser()
      parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
      parser.setInput(java.io.StringReader(txt))
      var event = parser.eventType
      while (event != org.xmlpull.v1.XmlPullParser.START_TAG && event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) event = parser.next()
      if (event != org.xmlpull.v1.XmlPullParser.START_TAG || parser.name != "llsd") return null
      if (parser.nextTag() != org.xmlpull.v1.XmlPullParser.START_TAG) return null
      readLlsdValue(parser, 0, intArrayOf(0)) as? Map<*, *>
    } catch (_: Throwable) { null }
  }

  private fun postLlsd(url: String, bodyXml: String): Pair<Int, String> {
    return try {
      val client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(false).build()
      val mt = "application/llsd+xml".toMediaType()
      val reqBody = bodyXml.toByteArray(Charsets.UTF_8).toRequestBody(mt)
      val req = okhttp3.Request.Builder().url(url).post(reqBody)
        .header("Content-Type", "application/llsd+xml")
        .header("Accept", "application/llsd+xml")
        .header("User-Agent", "EPHORA-SL").header("Connection", "close").build()
      client.newCall(req).execute().use { resp ->
        val txt = try { resp.body?.string() ?: "" } catch (_: Throwable) { "" }
        resp.code to txt
      }
    } catch (_: Throwable) { -1 to "" }
  }

  fun rootId(): String = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
  fun libRootId(): String = try { LoginManager.Session.inventoryLibRoot } catch (_: Throwable) { "" }
  /** 8.27 (punto 1): URLs directas de caps (sin usar la URL como clave).
   * FetchInventoryDescendents2 = inventario propio; biblioteca =
   * FetchLibDescendents2 con fallback a FetchLib2. Trim + http para no
   * confundir una URL con espacios con una cap ausente. */
  fun invCapUrl(): String {
    return try { CapsManager.caps["FetchInventoryDescendents2"]?.trim().orEmpty() } catch (_: Throwable) { "" }
  }

  /** Nombre de la cap de biblioteca en uso (para logs). */
  fun libCapName(): String {
    return try {
      if (!CapsManager.caps["FetchLibDescendents2"].isNullOrBlank()) "FetchLibDescendents2" else "FetchLib2"
    } catch (_: Throwable) { "FetchLibDescendents2" }
  }

  /** URL de la cap de biblioteca (FetchLibDescendents2, fallback FetchLib2). */
  fun libCapUrl(): String {
    return try {
      val c2 = CapsManager.caps["FetchLibDescendents2"]?.trim().orEmpty()
      if (c2.isNotBlank()) c2 else CapsManager.caps["FetchLib2"]?.trim().orEmpty()
    } catch (_: Throwable) { "" }
  }

  fun capUrlFor(useLib: Boolean): String = if (useLib) libCapUrl() else invCapUrl()

  fun capsOk(): Boolean {
    return try {
      if (lastLib) libCapUrl().isNotBlank() else invCapUrl().isNotBlank()
    } catch (_: Throwable) { false }
  }

  /** Compat (8.26): devuelve el NOMBRE de la cap de biblioteca, no su URL. */
  fun libCap(): String = libCapName()

  @Volatile private var lastLib = false

  /** Descarga una carpeta (carpetas + ítems) y la deja en caché. Nunca lanza. */
  suspend fun fetchFolder(folderId: String, useLib: Boolean = false): FolderPage = withContext(Dispatchers.IO) {
    val empty = FolderPage(emptyList(), emptyList())
    try {
      if (folderId.isBlank()) return@withContext empty
      // 8.27 (punto 1): URL directa de la cap (nunca la URL como clave).
      val url = if (useLib) libCapUrl().trim() else invCapUrl().trim()
      if (url.isBlank() || !url.startsWith("http")) {
        try { AgentLoop.onTick?.invoke("INV-SIN-CAP " + (if (useLib) libCapName() else "FetchInventoryDescendents2") + " urlVacia") } catch (_: Throwable) {}
        return@withContext empty
      }
      val agent = try { LoginManager.Session.agentId } catch (_: Throwable) { "" }
      if (agent.isBlank()) return@withContext empty
      val owner = if (useLib) {
        try { LoginManager.Session.inventoryLibOwner } catch (_: Throwable) { "" }
      } else agent
      // 8.26 (libopenmetaverse RequestFolderContentsCap): el cuerpo es un mapa
      // con lista "folders" [{folder_id, owner_id, sort_order, fetch_folders,
      // fetch_items}]. Sin agent_id plano: el owner distingue personal/biblioteca.
      val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map>" +
        "<key>folders</key><array><map>" +
        "<key>folder_id</key><uuid>" + folderId + "</uuid>" +
        "<key>owner_id</key><uuid>" + (if (owner.isNotBlank()) owner else agent) + "</uuid>" +
        "<key>sort_order</key><integer>0</integer>" +
        "<key>fetch_folders</key><boolean>1</boolean>" +
        "<key>fetch_items</key><boolean>1</boolean></map></array></map></llsd>"
      val (code, txt) = postLlsd(url, body)
      if (code !in 200..299) {
        try { AgentLoop.onTick?.invoke("INV-HTTP code=" + code + " folder=" + folderId.take(8)) } catch (_: Throwable) {}
        return@withContext empty
      }
      val parsed = parseFetchDescendents(txt, folderId)
      if (parsed == null) {
        try { AgentLoop.onTick?.invoke("INV-LLSD-NULO folder=" + folderId.take(8) + " claves=" + llsdKeys(txt)) } catch (_: Throwable) {}
        return@withContext empty
      }
      val folders = parsed.first
      val items = parsed.second
      val page = FolderPage(folders, items)
      synchronized(cache) {
        cache[folderId] = CachedPage(page, System.currentTimeMillis())
        while (cache.size > 60) { try { cache.remove(cache.keys.first()) } catch (_: Throwable) { break } }
      }
      lastLib = useLib
      try { AgentLoop.onTick?.invoke("INV-OK folder=" + folderId.take(8) + " carpetas=" + folders.size + " items=" + items.size) } catch (_: Throwable) {}
      page
    } catch (_: Throwable) { empty }
  }

  /** Claves de primer nivel del LLSD (diagnóstico, acotado). */
  private fun llsdKeys(txt: String): String {
    return try {
      val m = parseLlsdMap(txt) ?: return "sin-mapa"
      m.keys.map { it.toString().take(24) }.take(12).joinToString(",")
    } catch (_: Throwable) { "error" }
  }

  /**
   * Parsea FetchInventoryDescendents2 (Lumiya SLInventoryHTTPFetchRequest):
   * map { folders: [ { folder_id, version, categories: [...], items: [...] } ] }.
   * Las carpetas usan category_id (o folder_id); type puede ser número o
   * string ("clothing", "landmark"...). Se tolera la forma plana antigua.
   */
  private fun parseFetchDescendents(txt: String, folderId: String): Pair<ArrayList<InvFolder>, ArrayList<InvItem>>? {
    val map = parseLlsdMap(txt) ?: return null
    val folders = ArrayList<InvFolder>()
    val items = ArrayList<InvItem>()
    try {
      val topFolders = map["folders"] as? List<*> ?: emptyList<Any?>()
      val topCats = map["categories"] as? List<*> ?: emptyList<Any?>()
      val topItems = map["items"] as? List<*> ?: emptyList<Any?>()
      var nested = false
      for (fe in topFolders) {
        val fm = fe as? Map<*, *> ?: continue
        // 8.26: categorías o subcarpetas anidadas (según el sim).
        val cats = (fm["categories"] as? List<*>) ?: (fm["folders"] as? List<*>)
        val its = fm["items"] as? List<*>
        if (cats != null || its != null) {
          nested = true
          val fid = str(fm, "folder_id", "folderid", "category_id", "id").ifBlank { folderId }
          if (cats != null) for (c in cats) {
            try {
              val cm = c as? Map<*, *> ?: continue
              val fe2 = parseFolderEntry(cm, fid) ?: continue
              folders.add(fe2)
              if (folders.size >= 2000) break
            } catch (_: Throwable) {}
          }
          if (its != null) for (e in its) {
            try {
              val em = e as? Map<*, *> ?: continue
              val ie = parseItemEntry(em, fid) ?: continue
              items.add(ie)
              if (items.size >= 4000) break
            } catch (_: Throwable) {}
          }
        } else {
          try {
            parseFolderEntry(fm, folderId)?.let { folders.add(it) }
          } catch (_: Throwable) {}
        }
      }
      if (!nested) {
        if (folders.isEmpty()) for (f in topFolders) {
          try {
            val fm = f as? Map<*, *> ?: continue
            // Si ya se añadió arriba como plano, no duplicar.
            val fid = str(fm, "folder_id", "folderid", "folderID", "category_id", "categoryid", "id")
            if (fid.isBlank() || folders.none { x -> x.folderId == fid }) {
              val fe3 = parseFolderEntry(fm, folderId) ?: continue
              folders.add(fe3)
              if (folders.size >= 2000) break
            }
          } catch (_: Throwable) {}
        }
        for (c in topCats) {
          try {
            val cm = c as? Map<*, *> ?: continue
            parseFolderEntry(cm, folderId)?.let {
              if (folders.none { x -> x.folderId == it.folderId }) folders.add(it)
            }
          } catch (_: Throwable) {}
        }
        for (e in topItems) {
          try {
            val em = e as? Map<*, *> ?: continue
            val ie2 = parseItemEntry(em, folderId) ?: continue
            items.add(ie2)
            if (items.size >= 4000) break
          } catch (_: Throwable) {}
        }
      }
    } catch (_: Throwable) {}
    return folders to items
  }

  /**
   * 8.26: siembra el árbol de carpetas del inventory-skeleton del login
   * (LoginManager.parseInventorySkeleton): páginas por parentId con los hijos
   * conocidos e ítems vacíos. Solo rellena lo ausente: nunca pisa páginas
   * de red (más frescas). Devuelve cuántas páginas sembró. Nunca lanza.
   */
  fun seedSkeletonFolders(folders: List<InvFolder>): Int {
    return try {
      if (folders.isEmpty()) return 0
      var seeded = 0
      val byParent = HashMap<String, ArrayList<InvFolder>>()
      for (f in folders) {
        if (f.folderId.isBlank()) continue
        val key = f.parentId
        val list = byParent[key] ?: ArrayList<InvFolder>().also { byParent[key] = it }
        if (list.none { it.folderId == f.folderId }) list.add(f)
      }
      synchronized(cache) {
        for ((pid, kids) in byParent) {
          if (pid.isBlank() || cache.containsKey(pid)) continue
          cache[pid] = CachedPage(FolderPage(kids.toList(), emptyList()), System.currentTimeMillis())
          seeded++
          if (cache.size > 60) { try { cache.remove(cache.keys.first()) } catch (_: Throwable) { break } }
        }
        // Raíz: si el skeleton trae hijos del root y no hay página, queda cubierta arriba.
      }
      try { AgentLoop.onTick?.invoke("INV-SKELETON carpetas=" + folders.size + " paginas=" + seeded) } catch (_: Throwable) {}
      seeded
    } catch (_: Throwable) { 0 }
  }

  /** 8.26: contenido de una carpeta (API pública del punto 1). */
  suspend fun fetchFolderContents(folderId: String): FolderPage = fetchFolder(folderId, false)

  fun cached(folderId: String): FolderPage? {
    return try { synchronized(cache) { cache[folderId]?.page } } catch (_: Throwable) { null }
  }

  /** Busca en caché (y si hace falta descargando la raíz) la primera carpeta con ese FolderType. */
  suspend fun findFolderByType(type: Int, useLib: Boolean = false): InvFolder? = withContext(Dispatchers.IO) {
    try {
      synchronized(cache) {
        for ((_, cp) in cache) {
          val hit = cp.page.folders.firstOrNull { it.typeDefault == type }
          if (hit != null) return@withContext hit
        }
      }
      val root = if (useLib) libRootId() else rootId()
      if (root.isBlank()) return@withContext null
      var page = cached(root)
      if (page == null) page = fetchFolder(root, useLib)
      page.folders.firstOrNull { it.typeDefault == type }
    } catch (_: Throwable) { null }
  }

  /** Landmarks reales (AssetType 3) de la carpeta Landmarks (FolderType 3). */
  suspend fun landmarks(): List<WorldMapManager.Landmark> = withContext(Dispatchers.IO) {
    try {
      val folder = findFolderByType(3, false) ?: return@withContext emptyList()
      var page = cached(folder.folderId)
      if (page == null) page = fetchFolder(folder.folderId, false)
      val out = page.items
        .filter { (it.type == 3 || it.invType == 3) }
        .mapNotNull {
          val aid = if (it.assetId.isNotBlank()) it.assetId else it.itemId
          if (aid.isBlank() || it.name.isBlank()) null
          else WorldMapManager.Landmark(it.name, aid)
        }
      lastLandmarks = out
      lastLandmarksMs = System.currentTimeMillis()
      try { AgentLoop.onTick?.invoke("INV-LANDMARKS n=" + out.size) } catch (_: Throwable) {}
      out
    } catch (_: Throwable) { emptyList() }
  }

  /** Lo que usa WorldMapManager.landmarksProvider (caché; vacío hasta cargar). */
  fun cachedLandmarks(): List<WorldMapManager.Landmark> {
    return try { lastLandmarks } catch (_: Throwable) { emptyList() }
  }

  /** Contenido del Current Outfit (COF, FolderType 46): lo que lleva puesto. */
  suspend fun cofItems(): List<InvItem> = withContext(Dispatchers.IO) {
    try {
      val folder = findFolderByType(46, false) ?: return@withContext emptyList()
      var page = cached(folder.folderId)
      if (page == null) page = fetchFolder(folder.folderId, false)
      page.items
    } catch (_: Throwable) { emptyList() }
  }

  /** Subcarpetas de Outfits (FolderType 47): cada una es un conjunto completo. */
  suspend fun outfitFolders(): List<InvFolder> = withContext(Dispatchers.IO) {
    try {
      val folder = findFolderByType(47, false)
        ?: findFolderByType(48, false)
        ?: return@withContext emptyList()
      var page = cached(folder.folderId)
      if (page == null) page = fetchFolder(folder.folderId, false)
      page.folders
    } catch (_: Throwable) { emptyList() }
  }

  /** Guarda el último AgentWearablesUpdate (Low 382): AgentData{AgentID 16,
   * SessionID 16, SerialNum U32 LE} + WearableData{count U8, {ItemID 16,
   * WearableType U8}}. Acotado: ante truncado guarda lo parseado. */
  fun noteWearablesUpdate(payload: ByteArray): Int {
    return try {
      if (payload.size < 37) return 0
      var o = 32
      o += 4
      if (o + 1 > payload.size) return 0
      val n = payload[o].toInt() and 0xFF
      o++
      if (n < 0 || n > 64) return 0
      val m = LinkedHashMap<String, Int>()
      repeat(n) {
        if (o + 17 > payload.size) return@repeat
        val id = try {
          val msb = java.nio.ByteBuffer.wrap(payload, o, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
          val lsb = java.nio.ByteBuffer.wrap(payload, o + 8, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
          java.util.UUID(msb, lsb).toString()
        } catch (_: Throwable) { "" }
        val wt = payload[o + 16].toInt() and 0xFF
        o += 17
        if (id.isNotBlank()) m[id] = wt
      }
      lastWearableTypes = m
      m.size
    } catch (_: Throwable) { 0 }
  }
}
