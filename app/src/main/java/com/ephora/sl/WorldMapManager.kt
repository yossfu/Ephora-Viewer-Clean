package com.ephora.sl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * Bloque 1 (8.23): Mapa mundial, búsqueda de regiones y teletransporte.
 *
 * - Tiles del mapa de SL por HTTPS sin autenticación:
 *   https://map.secondlife.com/map-1-{gridX}-{gridY}-objects.jpg
 *   (gridX = (regionHandle shr 32) / 256, gridY = (regionHandle and
 *   0xFFFFFFFFL) / 256). Descarga y caché en memoria del tile actual y
 *   los 8 vecinos; MapCanvas los usa como fondo junto a los puntos de
 *   AgentLoop.nearPos y la posición propia (AgentLoop.px/py).
 * - Búsqueda de regiones: MapNameRequest (Low 408 / 0xFFFF0198) y escucha
 *   MapBlockReply (Low 409 / 0xFFFF0199) en AgentLoop.sniff(). Los
 *   resultados van a searchResults + callback onSearchResults (SearchPanel).
 * - Landmarks: gancho landmarksProvider (lo rellena el Bloque 2 con el
 *   inventario real: carpeta Landmarks). Sin proveedor, lista vacía y el
 *   panel muestra su estado honesto.
 *
 * Todo red va en Dispatchers.IO; los callbacks se invocan en el hilo que
 * sea y cada panel los lleva a UI con root.post. Nunca lanza.
 */
object WorldMapManager {

  data class RegionResult(
    val name: String,
    val gridX: Int,
    val gridY: Int,
    val access: Int,
    val agents: Int
  )

  data class Landmark(val name: String, val assetId: String)

  /**
   * Bloque 2 (8.24): sitio/club de DirPlacesReply (Low 35): ParcelID para
   * pedir ParcelInfoRequest (Low 54) y teleportar con sus GlobalX/Y/Z.
   */
  data class PlaceResult(
    val parcelId: String,
    val name: String,
    val forSale: Boolean,
    val auction: Boolean,
    val dwell: Int
  )

  data class ParcelInfo(
    val parcelId: String,
    val name: String,
    val globalX: Float,
    val globalY: Float,
    val globalZ: Float,
    val simName: String
  )

  /** Resultado del tile actual + vecinos para MapCanvas. */
  data class TileFrame(
    val centerX: Int,
    val centerY: Int,
    val tiles: Map<Pair<Int, Int>, Bitmap>
  )

  @Volatile var searchResults: List<RegionResult> = emptyList()
  /** Bloque 2 (8.24): sitios/clubs (DirPlacesReply Low 35). */
  @Volatile var placeResults: List<PlaceResult> = emptyList()
  @Volatile var lastSearchStatus: String = ""
  /** Parcela pendiente de ParcelInfoReply (para auto-teleport al tocar un sitio). */
  @Volatile var pendingParcelId: String = ""
  @Volatile var pendingParcelName: String = ""
  /** Lo llama SearchPanel (refresca su lista). Se invoca fuera del hilo UI. */
  @Volatile var onSearchResults: (() -> Unit)? = null
  /** Lo llama MapPanel/MapCanvas cuando llegan tiles nuevos. Fuera de UI. */
  @Volatile var onTilesChanged: (() -> Unit)? = null
  /** Lo rellena el Bloque 2 (InventoryManager, carpeta Landmarks). */
  @Volatile var landmarksProvider: (() -> List<Landmark>)? = null

  private val ioScope = CoroutineScope(Dispatchers.IO)
  private val tileCache = LinkedHashMap<Pair<Int, Int>, Bitmap>()
  @Volatile private var tileCenter: Pair<Int, Int>? = null
  private var tileFetchActive = false

  fun tileUrl(gridX: Int, gridY: Int): String {
    return "https://map.secondlife.com/map-1-" + gridX + "-" + gridY + "-objects.jpg"
  }

  /** (gridX, gridY) de la región desde su handle. -1 si el handle es inválido. */
  fun gridOf(handle: Long): Pair<Int, Int> {
    return try {
      if (handle < 0L) return Pair(-1, -1)
      val rx = (handle ushr 32) and 0xFFFFFFFFL
      val ry = handle and 0xFFFFFFFFL
      Pair((rx / 256).toInt(), (ry / 256).toInt())
    } catch (_: Throwable) { Pair(-1, -1) }
  }

  /** Origen en metros ((handle shr 32), (handle and mask)) para sendTeleportHandle. */
  fun meterOriginOf(handle: Long): Pair<Long, Long> {
    return try {
      if (handle < 0L) return Pair(-1L, -1L)
      Pair((handle ushr 32) and 0xFFFFFFFFL, handle and 0xFFFFFFFFL)
    } catch (_: Throwable) { Pair(-1L, -1L) }
  }

  /** Pide los 9 tiles alrededor del handle actual (centro + 8 vecinos). */
  fun ensureTilesFor(handle: Long) {
    try {
      val c = gridOf(handle)
      if (c.first < 0) return
      synchronized(tileCache) { tileCenter = c }
      var missing: List<Pair<Int, Int>> = emptyList()
      synchronized(tileCache) {
        missing = (-1..1).flatMap { dx -> (-1..1).map { dy -> Pair(c.first + dx, c.second + dy) } }
          .filter { !tileCache.containsKey(it) }
        if (missing.isEmpty() || tileFetchActive) return
        tileFetchActive = true
      }
      ioScope.launch {
        try {
          for (key in missing) {
            try {
              val bmp = downloadTile(key.first, key.second)
              if (bmp != null) {
                synchronized(tileCache) {
                  tileCache[key] = bmp
                  while (tileCache.size > 24) {
                    val oldest = tileCache.keys.firstOrNull() ?: break
                    try { tileCache.remove(oldest) } catch (_: Throwable) { break }
                  }
                }
              }
            } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {
        } finally {
          try { synchronized(tileCache) { tileFetchActive = false } } catch (_: Throwable) {}
          try { onTilesChanged?.invoke() } catch (_: Throwable) {}
        }
      }
    } catch (_: Throwable) {}
  }

  private fun downloadTile(gridX: Int, gridY: Int): Bitmap? {
    return try {
      if (gridX < 0 || gridY < 0) return null
      val url = URL(tileUrl(gridX, gridY))
      val conn = (url.openConnection() as? HttpURLConnection) ?: return null
      conn.connectTimeout = 12000
      conn.readTimeout = 15000
      conn.instanceFollowRedirects = true
      conn.setRequestProperty("User-Agent", "EphoraSL")
      try {
        if (conn.responseCode != 200) return null
        val bmp = BitmapFactory.decodeStream(conn.inputStream) ?: return null
        // Los tiles que faltan a veces vienen como 1x1: no cachearlos.
        if (bmp.width < 8 || bmp.height < 8) {
          try { bmp.recycle() } catch (_: Throwable) {}
          return null
        }
        bmp
      } finally {
        try { conn.disconnect() } catch (_: Throwable) {}
      }
    } catch (_: Throwable) { null }
  }

  /** 8.25: precarga del tile al entrar a la región/TP (Lumiya: el mapa usa
   * la caché de tiles ya descargada; sin precarga el minimapa siempre tarda). */
  fun preloadFor(handle: Long) {
    try { if (handle != -1L) ensureTilesFor(handle) } catch (_: Throwable) {}
  }

  /** Foto actual para MapCanvas (centro + los vecinos que ya hayan llegado). */
  fun currentFrame(): TileFrame? {
    return try {
      val c = synchronized(tileCache) { tileCenter } ?: return null
      val snap = synchronized(tileCache) { HashMap(tileCache) }
      val near = snap.filterKeys { (x, y) -> x in (c.first - 1)..(c.first + 1) && y in (c.second - 1)..(c.second + 1) }
      if (near.isEmpty()) null else TileFrame(c.first, c.second, near)
    } catch (_: Throwable) { null }
  }

  /** Envía MapNameRequest (Low 408) para el texto dado. */
  fun searchRegion(query: String): String {
    return try {
      val q = query.trim()
      if (q.isEmpty()) {
        lastSearchStatus = "Escribe un nombre de región"
        try { onSearchResults?.invoke() } catch (_: Throwable) {}
        return lastSearchStatus
      }
      searchResults = emptyList()
      lastSearchStatus = "Buscando «" + q.take(40) + "»…"
      try { onSearchResults?.invoke() } catch (_: Throwable) {}
      val ok = try { AgentLoop.sendMapNameRequest(q) } catch (_: Throwable) { false }
      if (!ok) {
        lastSearchStatus = "Sin conexión UDP: entra al mundo primero"
        try { onSearchResults?.invoke() } catch (_: Throwable) {}
      }
      lastSearchStatus
    } catch (_: Throwable) { "Error al buscar" }
  }

  /**
   * Parsea MapBlockReply (Low 409, Trusted Unencoded):
   * AgentData{AgentID 16B} + RegionData variable {X U16 LE, Y U16 LE,
   * Name Variable 1 (len U8 + UTF-8), Access U8, RegionFlags U32 LE,
   * WaterHeight U8, Agents U8, MapImageID 16B}. Con límites en todo:
   * ante cualquier truncado devuelve lo parseado hasta ahí.
   */
  fun parseMapBlockReply(payload: ByteArray): List<RegionResult> {
    val out = ArrayList<RegionResult>()
    try {
      if (payload.size < 17) return out
      var o = 16
      val n = payload[o].toInt() and 0xFF
      o++
      if (n <= 0 || n > 64) return out
      repeat(n) {
        if (o + 4 > payload.size) return out
        val gx = ((payload[o].toInt() and 0xFF) or ((payload[o + 1].toInt() and 0xFF) shl 8))
        val gy = ((payload[o + 2].toInt() and 0xFF) or ((payload[o + 3].toInt() and 0xFF) shl 8))
        o += 4
        if (o + 1 > payload.size) return out
        val nl = payload[o].toInt() and 0xFF
        o++
        if (nl < 0 || o + nl > payload.size) return out
        val name = try { String(payload, o, nl, Charsets.UTF_8) } catch (_: Throwable) { "" }
        o += nl
        // Access U8 + RegionFlags U32 + WaterHeight U8 + Agents U8 + MapImageID 16B = 22 B.
        if (o + 22 > payload.size) return out
        val access = payload[o].toInt() and 0xFF
        o += 1 + 4 + 1
        val agents = payload[o].toInt() and 0xFF
        o += 1 + 16
        if (name.isNotBlank()) out.add(RegionResult(name, gx, gy, access, agents))
      }
    } catch (_: Throwable) {}
    return out
  }

  /** Lo llama AgentLoop.sniff() al llegar MapBlockReply. Nunca lanza. */
  fun acceptMapBlockReply(payload: ByteArray): String {
    return try {
      val res = parseMapBlockReply(payload)
      searchResults = res
      lastSearchStatus = if (res.isEmpty()) "Sin resultados" else res.size.toString() + " regione(s)"
      try { onSearchResults?.invoke() } catch (_: Throwable) {}
      "MAP-REPLY n=" + res.size
    } catch (_: Throwable) { "MAP-REPLY error" }
  }

  /** Teleport al centro de una región encontrada (gridX/gridY del reply). */
  fun teleportToRegion(gridX: Int, gridY: Int): Boolean {
    return try {
      if (gridX < 0 || gridY < 0) return false
      AgentLoop.sendTeleportHandle(gridX * 256L, gridY * 256L, 128f, 128f, 25f)
    } catch (_: Throwable) { false }
  }

  /**
   * Bloque 2 (8.24): envía DirPlacesQuery (Low 29) para el texto dado. Los
   * sitios llegan aparte (DirPlacesReply Low 35) y se SUMAN a las regiones
   * en SearchPanel (misma lista, mismo callback).
   */
  fun searchPlaces(query: String): String {
    return try {
      val q = query.trim()
      if (q.isEmpty()) return lastSearchStatus
      val ok = try { AgentLoop.sendDirPlacesQuery(q) } catch (_: Throwable) { false }
      if (!ok) {
        lastSearchStatus = "Sin conexión UDP: entra al mundo primero"
        try { onSearchResults?.invoke() } catch (_: Throwable) {}
      }
      lastSearchStatus
    } catch (_: Throwable) { "Error al buscar" }
  }

  private fun uuidStr(p: ByteArray, o: Int): String {
    return try {
      if (o + 16 > p.size || o < 0) return ""
      val msb = java.nio.ByteBuffer.wrap(p, o, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
      val lsb = java.nio.ByteBuffer.wrap(p, o + 8, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
      java.util.UUID(msb, lsb).toString()
    } catch (_: Throwable) { "" }
  }

  /**
   * Parsea DirPlacesReply (Low 35, Trusted Zerocoded, ya decodificado):
   * AgentData{AgentID 16B} + QueryData variable {count U8, QueryID 16B...}
   * + QueryReplies variable {count U8, {ParcelID 16B, Name Variable 1,
   * ForSale U8, Auction U8, Dwell F32 LE}...}. Todo acotado.
   */
  fun parseDirPlacesReply(payload: ByteArray): List<PlaceResult> {
    val out = ArrayList<PlaceResult>()
    try {
      if (payload.size < 17) return out
      var o = 16
      if (o + 1 > payload.size) return out
      val nq = payload[o].toInt() and 0xFF
      o++
      if (nq < 0 || nq > 16) return out
      if (o + nq * 16 > payload.size) return out
      o += nq * 16
      if (o + 1 > payload.size) return out
      val n = payload[o].toInt() and 0xFF
      o++
      if (n < 0 || n > 64) return out
      repeat(n) {
        if (o + 16 > payload.size) return out
        val pid = uuidStr(payload, o)
        o += 16
        if (o + 1 > payload.size) return out
        val nl = payload[o].toInt() and 0xFF
        o++
        if (nl < 0 || o + nl > payload.size) return out
        val name = try { String(payload, o, nl, Charsets.UTF_8) } catch (_: Throwable) { "" }
        o += nl
        if (o + 6 > payload.size) return out
        val sale = (payload[o].toInt() and 0xFF) != 0
        val auc = (payload[o + 1].toInt() and 0xFF) != 0
        val dwell = try {
          java.nio.ByteBuffer.wrap(payload, o + 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).float.toInt()
        } catch (_: Throwable) { 0 }
        o += 6
        if (pid.isNotBlank() && name.isNotBlank()) out.add(PlaceResult(pid, name, sale, auc, dwell))
      }
    } catch (_: Throwable) {}
    return out
  }

  /** Lo llama AgentLoop.sniff() al llegar DirPlacesReply. Nunca lanza. */
  fun acceptDirPlacesReply(payload: ByteArray): String {
    return try {
      val res = parseDirPlacesReply(payload)
      placeResults = res
      lastSearchStatus = if (res.isEmpty()) {
        if (searchResults.isEmpty()) "Sin resultados" else searchResults.size.toString() + " regione(s)"
      } else res.size.toString() + " sitio(s)"
      try { onSearchResults?.invoke() } catch (_: Throwable) {}
      "PLACES-REPLY n=" + res.size
    } catch (_: Throwable) { "PLACES-REPLY error" }
  }

  /**
   * Bloque 2 (8.24): al tocar un sitio se pide ParcelInfoRequest (Low 54);
   * el reply trae GlobalX/Y/Z y el teleport va solo (acceptParcelInfoReply).
   */
  fun requestParcelTeleport(parcelId: String, name: String): String {
    return try {
      if (parcelId.isBlank()) return "Sitio sin ID"
      pendingParcelId = parcelId
      pendingParcelName = name
      lastSearchStatus = "Pidiendo datos de «" + name.take(40) + "»…"
      try { onSearchResults?.invoke() } catch (_: Throwable) {}
      val ok = try { AgentLoop.sendParcelInfoRequest(parcelId) } catch (_: Throwable) { false }
      if (!ok) {
        pendingParcelId = ""
        lastSearchStatus = "Sin conexión UDP: entra al mundo primero"
        try { onSearchResults?.invoke() } catch (_: Throwable) {}
        return lastSearchStatus
      }
      lastSearchStatus
    } catch (_: Throwable) { "Error al pedir el sitio" }
  }

  /**
   * Parsea ParcelInfoReply (Low 55, Trusted Zerocoded, ya decodificado):
   * AgentData{AgentID 16B} + Data{ParcelID 16B, OwnerID 16B, Name var1,
   * Desc var1, ActualArea S32 LE, BillableArea S32 LE, Flags U8,
   * GlobalX/Y/Z F32 LE, SimName var1, SnapshotID 16B, Dwell F32 LE,
   * SalePrice S32 LE, AuctionID S32 LE}. Devuelve null si viene truncado.
   */
  fun parseParcelInfoReply(payload: ByteArray): ParcelInfo? {
    return try {
      if (payload.size < 49) return null
      var o = 16
      val pid = uuidStr(payload, o)
      o += 32
      if (o + 1 > payload.size) return null
      var nl = payload[o].toInt() and 0xFF
      o++
      if (nl < 0 || o + nl > payload.size) return null
      val name = try { String(payload, o, nl, Charsets.UTF_8) } catch (_: Throwable) { "" }
      o += nl
      if (o + 1 > payload.size) return null
      val dl = payload[o].toInt() and 0xFF
      o++
      if (dl < 0 || o + dl > payload.size) return null
      o += dl
      if (o + 4 + 4 + 1 + 12 > payload.size) return null
      o += 4 + 4 + 1
      val le = java.nio.ByteOrder.LITTLE_ENDIAN
      val gx = java.nio.ByteBuffer.wrap(payload, o, 4).order(le).float
      val gy = java.nio.ByteBuffer.wrap(payload, o + 4, 4).order(le).float
      val gz = java.nio.ByteBuffer.wrap(payload, o + 8, 4).order(le).float
      o += 12
      if (o + 1 > payload.size) return null
      nl = payload[o].toInt() and 0xFF
      o++
      if (nl < 0 || o + nl > payload.size) return null
      val sim = try { String(payload, o, nl, Charsets.UTF_8) } catch (_: Throwable) { "" }
      ParcelInfo(pid, name, gx, gy, gz, sim)
    } catch (_: Throwable) { null }
  }

  /** Lo llama AgentLoop.sniff() al llegar ParcelInfoReply: teleporta solo si es la parcela pedida. */
  fun acceptParcelInfoReply(payload: ByteArray): String {
    return try {
      val info = parseParcelInfoReply(payload) ?: return "PARCEL-REPLY truncado"
      if (pendingParcelId.isNotBlank() && !info.parcelId.equals(pendingParcelId, ignoreCase = true)) {
        return "PARCEL-REPLY otra=" + info.name.take(30)
      }
      pendingParcelId = ""
      val ox = (kotlin.math.floor((info.globalX / 256.0)).toLong() * 256L).coerceAtLeast(0L)
      val oy = (kotlin.math.floor((info.globalY / 256.0)).toLong() * 256L).coerceAtLeast(0L)
      val lx = (info.globalX - ox).toFloat().coerceIn(0f, 256f)
      val ly = (info.globalY - oy).toFloat().coerceIn(0f, 256f)
      val ok = try { AgentLoop.sendTeleportHandle(ox, oy, lx, ly, info.globalZ) } catch (_: Throwable) { false }
      lastSearchStatus = if (ok) "Teleport a «" + info.name.take(40) + "» enviado"
      else "No se pudo enviar el teleport (¿sigues en el mundo?)"
      try { onSearchResults?.invoke() } catch (_: Throwable) {}
      "PARCEL-REPLY " + info.name.take(30) + " tp=" + (if (ok) "si" else "no")
    } catch (_: Throwable) { "PARCEL-REPLY error" }
  }

  fun landmarks(): List<Landmark> {
    return try { landmarksProvider?.invoke() ?: emptyList() } catch (_: Throwable) { emptyList() }
  }

  /** Teleport a un landmark por su asset ID (TeleportLandmarkRequest Low 65). */
  fun teleportLandmark(assetId: String): Boolean {
    return try {
      if (assetId.isBlank()) return false
      AgentLoop.sendTeleportLandmark(assetId)
    } catch (_: Throwable) { false }
  }
}
