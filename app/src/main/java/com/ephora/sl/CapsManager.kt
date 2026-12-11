package com.ephora.sl
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
object CapsManager {
  var caps: Map<String,String> = emptyMap()
  var capsCount = 0
  @Volatile var viewerAssetUrl = ""
  @Volatile var meshUrl = ""
  @Volatile var meshUrlState = "sin-leer"
  @Volatile private var metadataReadState = "sin-leer"
  var seedHost = ""
  var lastEqUrl = ""
  var rawHasEQ = false
  var lastKeys: List<String> = emptyList()
  // 7.84 B1: UpdateAvatarAppearance (pedir el bake del servidor) e
  // IncrementCOFVersion (SOLO se pide el nombre en la seed, sin usarlo:
  // su cuerpo exacto no está verificado en ninguna fuente).
  // 8.15: AppearanceService como respaldo (algunas parrillas/regiones
  // exponen el bake bajo ese nombre en vez de UpdateAvatarAppearance).
  val WANT = listOf("EventQueueGet","FetchInventory2","FetchLib2","FetchLibDescendents2","FetchInventoryDescendents2","GetTexture","ViewerAsset","GetMesh","GetMesh2","ViewerStats","AgentState","UpdateAgentInformation","ChatSessionRequest","EnvironmentSettings","SimulatorFeatures","UpdateAvatarAppearance","AppearanceService","IncrementCOFVersion")
  @Volatile private var lastTextureCapsRefreshMs = 0L
  @Volatile private var textureCapsRefreshCount = 0L
  // Resultado del último POST a la seed: 200 = seed válida, 404 = seed muerta
  // (de un login anterior), -1 = error de red. Una seed muerta es la causa de
  // los 403 de texturas: la única recuperación es un login nuevo.
  @Volatile var lastSeedCode = 0
  @Volatile var seedDeadAtMs = 0L

  /**
   * Re-acquire region capabilities after an asset CDN 403. The official viewer
   * treats these URLs as region-scoped and refreshes stale capability URLs.
   */
  suspend fun refreshTextureCaps(reason: String = "403"): Boolean = withContext(Dispatchers.IO) {
    try {
      val now = System.currentTimeMillis()
      if (now - lastTextureCapsRefreshMs < 15_000L) return@withContext false
      val seed = LoginManager.Session.seedCap
      if (seed.isBlank()) return@withContext false
      lastTextureCapsRefreshMs = now
      // 7.84 A3: guardar las caps de textura ANTES del refresco; solo si
      // alguna cambió se limpian las forbidden (si son las mismas, el 403
      // no era por caps viejas y limpiar solo re-encola texturas condenadas).
      val oldViewerAsset = caps["ViewerAsset"]
      val oldGetTexture = caps["GetTexture"]
      val line = fetchSeed(seed)
      textureCapsRefreshCount++
      try {
        AgentLoop.onTick?.invoke(
          "CAPS-TEX-REFRESH reason=" + reason +
            " n=" + textureCapsRefreshCount + " " + line.take(500)
        )
      } catch(_: Throwable) {}
      // Antes esto devolvía true con las capabilities VIEJAS aunque la seed
      // hubiera dado 404, así que TexFetch reintentaba las mismas URLs
      // muertas para siempre (900 fallos). Solo éxito si la seed respondió 200
      // y las capabilities de textura están presentes.
      val ok = lastSeedCode in 200..299 &&
        (caps["ViewerAsset"]?.isNotBlank() == true || caps["GetTexture"]?.isNotBlank() == true)
      if (!ok && lastSeedCode == 404) {
        try { AgentLoop.onTick?.invoke("CAPS-SEED-MUERTO code=404: la seed es de un login viejo. Haz LOGIN NUEVO para recuperar texturas (la seed nueva viene con el login).") } catch(_: Throwable) {}
      }
      // 7.82 C14: con caps nuevas, las texturas que dieron 403 con las
      // viejas vuelven a intentarse por HTTP (no quedan condenadas).
      // 7.84 A3: solo si las URLs CAMBIARON; con las mismas caps, el 403
      // no era por caps viejas y limpiar forbidden solo re-encola las
      // mismas 403 en ciclo.
      if (ok) {
        val changed = caps["ViewerAsset"] != oldViewerAsset || caps["GetTexture"] != oldGetTexture
        if (changed) { try { TexFetch.clearForbidden() } catch(_: Throwable) {} }
        else { try { AgentLoop.onTick?.invoke("CAPS-TEX-SIN-CAMBIO forb-conservado n=" + textureCapsRefreshCount) } catch(_: Throwable) {} }
      }
      ok
    } catch(_: Throwable) { false }
  }

  fun textureCapsStatus(): String =
    "CAPS-TEX refreshed=" + textureCapsRefreshCount + " ageMs=" +
      if (lastTextureCapsRefreshMs == 0L) "-" else (System.currentTimeMillis() - lastTextureCapsRefreshMs)

  // 7.84 B2: pedir el bake del servidor (UpdateAvatarAppearance).
  // Cuerpo VERIFICADO (visor oficial llappearancemgr.cpp ~3953, libomv
  // AppearanceManager.cs, SilverSim): solo {cof_version}. La respuesta es
  // {success, error?, expected?}; las baked NO vuelven en la respuesta
  // HTTP, llegan por UDP en AvatarAppearance (Low 158). Reglas del visor
  // oficial: no pedir sin versión conocida, no repetir una versión ya
  // recibida ni con una petición en vuelo; si la respuesta trae
  // "expected", reintentar UNA vez con esa versión.
  @Volatile var lastBakeRequestedCof = -1
    private set
  // 7.85 P5: cuándo se hizo la última petición real de bake (para el
  // reintento sin respuesta: si el bake se pidió y la appearance propia
  // sigue sin llegar pasados 180 s, se vuelve a pedir).
  @Volatile var lastBakeRequestMs = 0L
    private set
  @Volatile var lastBakeResult = "sin-pedir"
    private set
  @Volatile var bakeInFlight = false
    private set

  // 8.15: URL del bake con respaldo (UpdateAvatarAppearance o
  // AppearanceService). Vacía si la seed no trae ninguna.
  fun bakeCapUrl(): String {
    return try {
      val u = caps["UpdateAvatarAppearance"]
      if (!u.isNullOrBlank()) u else caps["AppearanceService"] ?: ""
    } catch (_: Throwable) { "" }
  }

  private fun parseLlsdMap(txt: String): Map<*, *>? {
    return try {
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

  // 8.16: extrae baked de la respuesta LLSD del POST a bake (el
  // reporte 8.15 pedía revisar la respuesta: success + posible lista
  // textures y visual_params). Formatos: map["textures"] = lista de maps
  // con (texture_index|index, texture_id|id) o mapa índice->uuid; y
  // map["visual_params"|"visualParams"] = lista de enteros o base64.
  // Sin esas claves devuelve mapa vacío (el success sigue valiendo).
  private fun extractBakedFromResponse(txt: String): Pair<Map<Int, String>, ByteArray?> {
    val out = HashMap<Int, String>()
    var vp: ByteArray? = null
    try {
      if (txt.isBlank() || txt.length > 65536) return Pair(out, null)
      val map = parseLlsdMap(txt) ?: return Pair(out, null)
      val tex = map["textures"]
      if (tex is List<*>) {
        for (e in tex) {
          if (e !is Map<*, *>) continue
          val idx = (e["texture_index"] as? Number)?.toInt()
            ?: (e["index"] as? Number)?.toInt() ?: -1
          val id = (e["texture_id"] as? String)
            ?: (e["textureId"] as? String)
            ?: (e["id"] as? String) ?: ""
          if (idx >= 0 && id.isNotBlank()) out[idx] = id.trim()
        }
      } else if (tex is Map<*, *>) {
        for ((k, v) in tex) {
          val idx = k?.toString()?.toIntOrNull() ?: -1
          if (idx >= 0 && v is String && v.isNotBlank()) out[idx] = v.trim()
        }
      }
      val rawVp = map["visual_params"] ?: map["visualParams"]
      if (rawVp is List<*>) {
        val b = ArrayList<Byte>()
        for (e in rawVp) {
          val num = (e as? Number)?.toInt() ?: continue
          b.add(num.coerceIn(0, 255).toByte())
          if (b.size >= 1024) break
        }
        if (b.isNotEmpty()) vp = ByteArray(b.size) { b[it] }
      } else if (rawVp is String && rawVp.isNotEmpty() && rawVp.length <= 8192) {
        vp = try { android.util.Base64.decode(rawVp.trim(), android.util.Base64.DEFAULT) } catch(_: Throwable) { null }
        if (vp != null && vp.isEmpty()) vp = null
      }
    } catch(_: Throwable) {}
    return Pair(out, vp)
  }

  private fun postLlsdRaw(url: String, bodyXml: String): Pair<Int, String> {
    return try {
      val client = okhttp3.OkHttpClient.Builder().connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS).readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS).followRedirects(false).build()
      val mt = "application/llsd+xml".toMediaType()
      val reqBody = bodyXml.toByteArray(Charsets.UTF_8).toRequestBody(mt)
      val req = okhttp3.Request.Builder().url(url).post(reqBody).header("Content-Type", "application/llsd+xml").header("Accept", "application/llsd+xml").header("Accept-Encoding", "identity").header("User-Agent", "EPHORASL/" + BuildConfig.VERSION_NAME).header("Connection", "close").build()
      client.newCall(req).execute().use { resp ->
        val txt = try { resp.body?.string() ?: "" } catch (_: Throwable) { "" }
        resp.code to txt
      }
    } catch (_: Throwable) { -1 to "" }
  }

  // 7.85 P5: force=true re-pide aunque ya se pidiera esta versión (el
  // llamador lo usa solo si la appearance propia sigue sin llegar
  // 180 s después de la petición). El resultado se DEVUELVE sin
  // loguearlo aquí: el llamador (AgentLoop) lo emite al reporte, así
  // cada intento deja exactamente una línea BAKE-.
  suspend fun requestServerBake(cofVersion: Int, force: Boolean = false): String = withContext(Dispatchers.IO) {
    if (cofVersion <= 0) return@withContext "BAKE-SIN-COF cof-desconocido"
    // 8.15: respaldo AppearanceService (ver bakeCapUrl).
    val url = try { bakeCapUrl() } catch (_: Throwable) { "" }
    if (url.isBlank()) return@withContext "BAKE-SIN-CAP"
    if (bakeInFlight) return@withContext "BAKE-EN-VUELO cof=" + cofVersion
    if (!force && cofVersion == lastBakeRequestedCof) return@withContext "BAKE-YA-PEDIDO cof=" + cofVersion
    // 8.15: la appearance propia con este COF NO significa que el bake
    // llegara (la pre-bake trae cofRx sin baked: reporte 8.13/8.14 con
    // cofRx=14 y cofPed=-1). Solo se salta si las baked ya están.
    try {
      if (!AvatarAppearanceState.needsBake()) return@withContext "BAKE-YA-RECIBIDO baked-ok cof=" + cofVersion
    } catch (_: Throwable) {}
    bakeInFlight = true
    lastBakeRequestMs = System.currentTimeMillis()
    try {
      var cof = cofVersion
      var attempt = 0
      var result = "BAKE-ERROR cof=" + cofVersion
      while (attempt < 2) {
        attempt++
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map><key>cof_version</key><integer>" + cof + "</integer></map></llsd>"
        val (code, txt) = postLlsdRaw(url, body)
        if (code !in 200..299) {
          result = "BAKE-HTTP cof=" + cof + " code=" + code
          break
        }
        val map = parseLlsdMap(txt)
        if (map == null) {
          result = "BAKE-RESP-ILEGIBLE cof=" + cof + " len=" + txt.length
          break
        }
        val success = map["success"] as? Boolean ?: false
        if (success) {
          lastBakeRequestedCof = cof
          // 8.16: la respuesta puede traer la lista textures (+
          // visual_params): guardar sus UUIDs reales (upper/lower/head/
          // eyes) en vez de dejar AVATAR-APP en placeholders (reporte
          // 8.15: BAKE-REQ success=si con 9fe17f00). Si no trae nada, el
          // success sigue valiendo y las baked llegan por UDP.
          var extra = ""
          try {
            val (texMap, vp) = extractBakedFromResponse(txt)
            val n = if (texMap.isNotEmpty() || (vp != null && vp.isNotEmpty())) {
              try { AvatarAppearanceState.acceptBakedTextures(texMap, vp) } catch(_: Throwable) { 0 }
            } else 0
            if (n > 0) extra = " baked=" + n
          } catch(_: Throwable) {}
          result = "BAKE-REQ cof=" + cof + " success=si" + extra
          break
        }
        val expected = (map["expected"] as? Number)?.toInt() ?: 0
        val err = (map["error"] as? String) ?: ""
        if (expected > 0 && attempt == 1) {
          try { AgentLoop.onTick?.invoke("BAKE-REQ cof=" + cof + " success=no expected=" + expected + " reintento") } catch (_: Throwable) {}
          cof = expected
          continue
        }
        result = "BAKE-REQ cof=" + cof + " success=no err=" + err.take(120)
        break
      }
      lastBakeResult = result
      result
    } finally {
      bakeInFlight = false
    }
  }

  // 7.84 B2 (fallback): versión del COF vía FetchInventoryDescendents2 a
  // la raíz del inventario. Cuerpo LLSD (libomv InventoryManager):
  // agent_id, folder_id (raíz), sort_order 0, fetch_folders true,
  // fetch_items false. La carpeta COF es la de tipo 46
  // (FolderType.CurrentOutfit) o nombre "Current Outfit"; su "version"
  // es la versión del COF. Solo se usa si el login no dio la versión
  // (inventory-skeleton); si tampoco llega, no se inventa ninguna.
  suspend fun fetchCofVersionFromInventory(): Int = withContext(Dispatchers.IO) {
    try {
      val url = caps["FetchInventoryDescendents2"] ?: ""
      if (url.isBlank()) return@withContext 0
      val root = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
      if (root.isBlank()) return@withContext 0
      val agent = try { LoginManager.Session.agentId } catch (_: Throwable) { "" }
      if (agent.isBlank()) return@withContext 0
      val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map>" +
        "<key>agent_id</key><uuid>" + agent + "</uuid>" +
        "<key>folder_id</key><uuid>" + root + "</uuid>" +
        "<key>sort_order</key><integer>0</integer>" +
        "<key>fetch_folders</key><boolean>1</boolean>" +
        "<key>fetch_items</key><boolean>0</boolean></map></llsd>"
      val (code, txt) = postLlsdRaw(url, body)
      if (code !in 200..299) {
        try { AgentLoop.onTick?.invoke("BAKE-COF-DESC-HTTP code=" + code) } catch (_: Throwable) {}
        return@withContext 0
      }
      val map = parseLlsdMap(txt) ?: return@withContext 0
      val folders = map["folders"] as? List<*> ?: return@withContext 0
      for (f in folders) {
        val fm = f as? Map<*, *> ?: continue
        val type = (fm["type"] as? Number)?.toInt() ?: -1
        val name = (fm["name"] as? String) ?: ""
        if (type == 46 || name.equals("Current Outfit", ignoreCase = true)) {
          val v = (fm["version"] as? Number)?.toInt() ?: 0
          if (v > 0) {
            try { AgentLoop.onTick?.invoke("BAKE-COF-DESC cof=" + v + " tipo=" + type) } catch (_: Throwable) {}
            return@withContext v
          }
        }
      }
      0
    } catch (_: Throwable) { 0 }
  }

  fun seedHostOf(url: String): String {
    return try { java.net.URL(url).host } catch(_: Throwable) { "?" }
  }
  fun seedBody(): String {
    val items = WANT.joinToString("") { "<string>" + it + "</string>" }
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><array>" + items + "</array></llsd>"
  }
  fun allKeys(txt: String, max: Int): List<String> {
    val out = mutableListOf<String>()
    var i = txt.indexOf("<key>")
    var guard = 0
    while (i >= 0 && guard < 20000 && out.size < max) {
      guard++
      val e = txt.indexOf("</key>", i)
      if (e < 0) break
      out.add(txt.substring(i + 5, e).trim().take(80))
      i = txt.indexOf("<key>", e + 6)
    }
    return out
  }
  fun metaSubKeys(txt: String): List<String> {
    val i = txt.indexOf("<key>Metadata</key>")
    if (i < 0) return emptyList()
    val m = txt.indexOf("<map>", i)
    if (m < 0 || m - i > 200) return emptyList()
    return allKeys(txt.substring(m, (m + 6000).coerceAtMost(txt.length)), 10)
  }
  fun parseSeedMap(txt: String): Map<String,String> {
    val out = LinkedHashMap<String,String>()
    var i = txt.indexOf("<key>")
    var guard = 0
    while (i >= 0 && guard < 20000) {
      guard++
      val ke = txt.indexOf("</key>", i)
      if (ke < 0) break
      val key = txt.substring(i + 5, ke).trim()
      val vOpen1 = txt.indexOf("<string>", ke)
      val vOpen2 = txt.indexOf("<uri>", ke)
      val nextKey = txt.indexOf("<key>", ke + 6)
      var useOpen = -1
      var useTag = ""
      if (vOpen1 >= 0 && (nextKey < 0 || vOpen1 < nextKey)) { useOpen = vOpen1; useTag = "string" }
      else if (vOpen2 >= 0 && (nextKey < 0 || vOpen2 < nextKey)) { useOpen = vOpen2; useTag = "uri" }
      if (useOpen >= 0) {
        val ce = txt.indexOf("</" + useTag + ">", useOpen)
        if (ce >= 0 && (nextKey < 0 || ce < nextKey)) {
          val url = txt.substring(useOpen + useTag.length + 2, ce).trim()
          if (key.isNotEmpty() && url.startsWith("http") && !out.containsKey(key)) out[key] = url.take(2000)
        }
      }
      i = txt.indexOf("<key>", ke + 6)
    }
    return out
  }
  private fun metadataUrl(txt: String, capName: String): String {
    try {
      val parser = android.util.Xml.newPullParser()
      parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
      parser.setInput(java.io.StringReader(txt))
      var event = parser.eventType
      while (event != org.xmlpull.v1.XmlPullParser.START_TAG && event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) event = parser.next()
      if (event != org.xmlpull.v1.XmlPullParser.START_TAG || parser.name != "llsd") {
        metadataReadState = "raiz-llsd-no-encontrada"
        return ""
      }
      if (parser.nextTag() != org.xmlpull.v1.XmlPullParser.START_TAG) {
        metadataReadState = "valor-raiz-vacio"
        return ""
      }
      val root = readLlsdValue(parser, 0, intArrayOf(0)) as? Map<*, *>
      val metadata = root?.get("Metadata") as? Map<*, *>
      val cap = metadata?.get(capName) as? Map<*, *>
      val value = (cap?.get("url") as? String)?.trim().orEmpty()
      metadataReadState = when {
        metadata == null -> "sin-metadata"
        cap == null -> "sin-$capName"
        value.isBlank() -> "$capName-sin-url"
        !value.startsWith("http") -> "$capName-url-invalida"
        else -> "$capName-ok"
      }
      return value.takeIf { it.startsWith("http") } ?: ""
    } catch (e: Throwable) {
      metadataReadState = "xml-${e.javaClass.simpleName}"
      return ""
    }
  }

  private fun readLlsdValue(parser: org.xmlpull.v1.XmlPullParser, depth: Int, nodes: IntArray): Any? {
    require(depth < 32 && ++nodes[0] <= 20000) { "llsd-limite" }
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
          require(out.size <= 20000) { "llsd-array-limite" }
        }
        out
      }
      else -> {
        val tag = parser.name
        val value = parser.nextText().trim()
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
  suspend fun fetchSeed(seedUrl: String): String = withContext(Dispatchers.IO) {
    meshUrl = ""
    meshUrlState = "leyendo"
    if (seedUrl.isBlank()) return@withContext "CAPS method=POST code=- seed vacia: haz LOGIN primero"
    seedHost = seedHostOf(seedUrl)
    val tail4 = seedUrl.takeLast(4)
    val hasCap = if (seedUrl.contains("/cap/")) "si" else "no"
    val reqBody = seedBody()
    try {
      val client = okhttp3.OkHttpClient.Builder().connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS).readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS).followRedirects(false).build()
      val mt = "application/llsd+xml".toMediaType()
      val body = reqBody.toByteArray(Charsets.UTF_8).toRequestBody(mt)
      val req = okhttp3.Request.Builder().url(seedUrl).post(body).header("Content-Type", "application/llsd+xml").header("Accept", "application/llsd+xml").header("Accept-Encoding", "identity").header("User-Agent", "EPHORASL/7.42 (Android)").header("Connection", "close").build()
      val ctSent = req.header("Content-Type") ?: "?"
      val acSent = req.header("Accept") ?: "?"
      val reqPrev = reqBody.take(300).replace("\r", "").replace("\n", " ")
      client.newCall(req).execute().use { resp ->
        val code = resp.code
        val txt = try { resp.body?.string() ?: "" } catch(e: Throwable) { "readErr" }
        if (code !in 200..299) {
          meshUrlState = "caps-http-$code"
          // La seed es de un login anterior y el sim ya no la reconoce.
          // Las capabilities guardadas son URLs muertas (403 en texturas):
          // limpiarlas para no seguir usándolas ni reportar éxito falso.
          // La única recuperación es un login nuevo (trae seed nueva).
          caps = emptyMap()
          capsCount = 0
          viewerAssetUrl = ""
          meshUrl = ""
          lastEqUrl = ""
          lastSeedCode = code
          seedDeadAtMs = System.currentTimeMillis()
          return@withContext "CAPS method=POST seedHost=" + seedHost + " seedLen=" + seedUrl.length + " seedTieneCap=" + hasCap + " seedTail4=" + tail4 + " reqCaps=" + WANT.size + " reqBodyLen=" + reqBody.length + " reqPreview=" + reqPrev + " code=" + code + " CT=[" + ctSent + "] Accept=[" + acSent + "] respLen=" + txt.length + " respPreview=" + txt.replace("\r", "").replace("\n", " ").take(800)
        }
        rawHasEQ = txt.contains("EventQueueGet")
        lastKeys = allKeys(txt, 20)
        caps = parseSeedMap(txt)
        capsCount = caps.size
        lastSeedCode = 200
        seedDeadAtMs = 0L
        lastEqUrl = caps["EventQueueGet"] ?: ""
        try { viewerAssetUrl = caps["ViewerAsset"] ?: "" } catch(_: Throwable) {}
        try {
          // Seed caps expose service URLs as top-level entries. Metadata only carries
          // per-cap settings such as throttle/use-ssl, so consult it only as fallback.
          meshUrl = caps["GetMesh2"]?.trim()?.takeIf { it.startsWith("http") } ?: ""
          meshUrlState = if (meshUrl.isNotBlank()) "GetMesh2-direct" else ""
          if (meshUrl.isBlank()) {
            meshUrl = caps["GetMesh"]?.trim()?.takeIf { it.startsWith("http") } ?: ""
            meshUrlState = if (meshUrl.isNotBlank()) "GetMesh-direct" else ""
          }
          if (meshUrl.isBlank()) {
            meshUrl = metadataUrl(txt, "GetMesh2")
            meshUrlState = if (meshUrl.isNotBlank()) "GetMesh2-metadata" else ""
          }
          if (meshUrl.isBlank()) {
            meshUrl = metadataUrl(txt, "GetMesh")
            meshUrlState = if (meshUrl.isNotBlank()) "GetMesh-metadata" else "no:$metadataReadState"
          }
        } catch(_: Throwable) { meshUrl = ""; meshUrlState = "error" }
        val hasEq = if (lastEqUrl.isNotBlank()) "si" else "no"
        val meta = metaSubKeys(txt)
        "CAPS method=POST seedHost=" + seedHost + " seedLen=" + seedUrl.length + " seedTieneCap=" + hasCap + " seedTail4=" + tail4 + " reqCaps=" + WANT.size + " reqBodyLen=" + reqBody.length + " reqPreview=" + reqPrev + " code=200 respLen=" + txt.length + " respPreview=" + txt.replace("\r", "").replace("\n", " ").take(800) + " keys=" + lastKeys.joinToString(",") + " rawTieneEQ=" + (if (rawHasEQ) "si" else "no") + " tieneEventQueueGet=" + hasEq + " capsCount=" + capsCount + " metaKeys=" + meta.joinToString(",") + " meshCap=" + meshUrlState
      }
    } catch(e: Throwable) { meshUrlState = "caps-${e.javaClass.simpleName}"; lastSeedCode = -1; "CAPS method=POST seedHost=" + seedHost + " seedLen=" + seedUrl.length + " FAIL " + LoginManager.errText(e, "").take(400) }
  }
}
