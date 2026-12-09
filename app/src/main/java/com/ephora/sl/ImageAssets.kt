package com.ephora.sl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap
import java.util.TreeMap
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Receives Second Life texture assets from either HTTP or UDP and produces
 * decoded Android Bitmaps for the renderer.
 *
 * UDP semantics follow ImageData packet 0 + ImagePacket N. ImagePacket data is
 * retained by packet number so out-of-order delivery cannot corrupt the J2C stream.
 */
object ImageAssets {
  private const val J2C_IMAGE_CODEC = 2
  private const val MAX_COMPRESSED = 16 * 1024 * 1024
  // 7.82 C12: 384 bitmaps (eran 192): con 256 texturas en ventana, 192
  // huecos garantizaban expulsar cada textura antes de verse (631
  // evictions en 140 s en el reporte 7.78).
  // 7.84 D2: el límite de bitmaps y de bytes raw lo decide el panel de
  // gráficos (GfxSettings.textureCacheBitmaps, default 384 ≈ 32 MB).
  fun maxBitmaps(): Int = try { GfxSettings.textureCacheBitmaps.coerceIn(64, 2048) } catch(_: Throwable) { 384 }
  fun maxRawBytes(): Long = try { GfxSettings.textureCacheBitmaps.toLong() * 85_000L } catch(_: Throwable) { 32L * 1024L * 1024L }
  private const val MAX_PENDING = 16
  private const val UDP_STALL_MS = 12_000L
  private const val UDP_RETRY_MS = 8_000L

  // 7.83 C17: clasificación del alfa REAL de cada textura, medida al
  // decodificar. Bitmap.hasAlpha() NO basta: los J2C se crean ARGB_8888 y
  // siempre reportan hasAlpha()=true aunque todos los píxeles sean opacos.
  // OPAQUE = todo alfa >= 248; CUTOUT = alfa 0 + alfa >= 248 (sin
  // semitransparencia: vale alpha-test); BLENDED = hay alfa intermedio
  // (o todo transparente); UNKNOWN = bitmap presente sin metadato fiable.
  enum class AlphaKind { OPAQUE, CUTOUT, BLENDED, UNKNOWN }

  data class CachedBitmap(val bitmap: Bitmap, val alphaKind: AlphaKind)

  private fun classifyAlpha(argb: IntArray, width: Int, height: Int): AlphaKind {
    var hasZero = false
    var hasMid = false
    var hasOpaque = false
    val total = argb.size
    // Muestreo: escanear todos los píxeles hasta 262144; por encima, paso 2.
    val step = if (total > 262144) 2 else 1
    var i = 0
    while (i < total) {
      val a = (argb[i] ushr 24) and 0xff
      if (a < 8) hasZero = true else if (a < 248) hasMid = true else hasOpaque = true
      if (hasMid) break // BLENDED ya decidido, no hace falta seguir
      i += step
    }
    return when {
      hasMid -> AlphaKind.BLENDED
      hasZero && hasOpaque -> AlphaKind.CUTOUT
      hasZero -> AlphaKind.BLENDED // todo transparente: se trata como alfa
      else -> AlphaKind.OPAQUE
    }
  }

  private fun classifyBitmap(bm: Bitmap): AlphaKind {
    return try {
      val w = bm.width
      val h = bm.height
      if (w < 1 || h < 1) return AlphaKind.UNKNOWN
      val px = IntArray(w * h)
      bm.getPixels(px, 0, w, 0, 0, w, h)
      classifyAlpha(px, w, h)
    } catch (_: Throwable) {
      AlphaKind.UNKNOWN
    }
  }

  private data class Pending(
    var expected: Int = 0,
    var codec: Int = 0,
    var packetCount: Int = 0,
    val parts: TreeMap<Int, ByteArray> = TreeMap(),
    var receivedBytes: Int = 0,
    var lastReceivedMs: Long = 0L,
    var lastRetryMs: Long = 0L,
    var retries: Int = 0
  ) {
    fun addPart(packet: Int, bytes: ByteArray) {
      if (packet < 0 || bytes.isEmpty()) return
      val old = parts.put(packet, bytes)
      if (old != null) receivedBytes -= old.size
      receivedBytes += bytes.size
    }
  }

  private val pending = LinkedHashMap<String, Pending>()
  // 7.83 C17: el bitmap va junto a su AlphaKind, para que el renderer
  // pueda decidir la pasada (opaca/alfa) sin re-escanear. La evicción
  // LRU recicla el bitmap como antes.
  private val bitmaps = object : LinkedHashMap<String, CachedBitmap>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedBitmap>): Boolean {
      if (size > maxBitmaps()) {
        try { eldest.value.bitmap.recycle() } catch (_: Throwable) {}
        return true
      }
      return false
    }
  }
  private val raw = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {}
  private var rawBytes = 0L
  private val decoding = HashSet<String>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile var packetCount = 0L
    private set
  @Volatile var completeCount = 0L
    private set
  @Volatile var decodedCount = 0L
    private set
  @Volatile var failedCount = 0L
    private set
  @Volatile var httpCompleteCount = 0L
    private set
  @Volatile var lastResult = "idle"
    private set

  @Synchronized fun resetSession() {
    pending.clear()
    raw.clear()
    rawBytes = 0L
    decoding.clear()
    for (entry in bitmaps.values) {
      try { entry.bitmap.recycle() } catch (_: Throwable) {}
    }
    bitmaps.clear()
    packetCount = 0L
    completeCount = 0L
    decodedCount = 0L
    failedCount = 0L
    httpCompleteCount = 0L
    lastResult = "reset"
  }

  fun accept(messageId: Int, payload: ByteArray): String? {
    if (messageId != 9 && messageId != 10) return null
    val minimum = if (messageId == 9) 25 else 20
    if (payload.size < minimum) return null
    val uuid = uuidAt(payload) ?: return null
    val now = System.currentTimeMillis()
    var completed: ByteArray? = null
    var codec = J2C_IMAGE_CODEC

    synchronized(this) {
      packetCount++
      val transfer = pending.getOrPut(uuid) { Pending(lastReceivedMs = now) }
      transfer.lastReceivedMs = now

      if (messageId == 9) {
        val imageCodec = payload[16].toInt() and 0xff
        val size = u32(payload, 17)
        val packets = u16(payload, 21)
        val length = u16(payload, 23)
        if (size <= 0 || size > MAX_COMPRESSED || length <= 0 || 25 + length > payload.size) return null
        // A new ImageData starts a fresh Lumiya-style transfer from packet 0.
        // Discard fragments belonging to an earlier timed-out attempt so stale
        // packets can never complete or corrupt the new stream.
        transfer.parts.clear()
        transfer.receivedBytes = 0
        transfer.expected = size
        transfer.codec = imageCodec
        transfer.packetCount = packets
        transfer.addPart(0, payload.copyOfRange(25, 25 + length))
      } else {
        val packet = u16(payload, 16)
        val length = u16(payload, 18)
        if (packet < 1 || length <= 0 || 20 + length > payload.size) return null
        transfer.addPart(packet, payload.copyOfRange(20, 20 + length))
      }

      codec = transfer.codec
      if (transfer.expected > 0 && transfer.parts.containsKey(0) && transfer.receivedBytes >= transfer.expected) {
        completed = assemble(transfer)
        if (completed != null) {
          pending.remove(uuid)
          completeCount++
          putRawLocked(uuid, completed!!)
        }
      }

      val expired = pending.entries
        .filter { now - it.value.lastReceivedMs > 60_000L }
        .map { it.key }
      for (id in expired) pending.remove(id)
      while (pending.size > MAX_PENDING) {
        val first = pending.keys.firstOrNull() ?: break
        pending.remove(first)
      }
    }

    if (completed != null) {
      decode(uuid, codec, completed!!)
      return "TEX-UDP-ENSAMBLADA id=" + uuid.take(8) + " bytes=" + completed!!.size + " codec=" + codec
    }
    return null
  }

  private fun assemble(transfer: Pending): ByteArray? {
    val out = ByteArray(transfer.expected)
    var offset = 0
    var packet = 0
    while (offset < transfer.expected) {
      val data = transfer.parts[packet] ?: return null
      val take = minOf(data.size, transfer.expected - offset)
      System.arraycopy(data, 0, out, offset, take)
      offset += take
      packet++
    }
    return if (offset == transfer.expected) out else null
  }

  /**
   * Accept a texture returned by ViewerAsset/GetTexture.
   * J2C/JP2 goes through OpenJPEG; ordinary Android image formats use
   * BitmapFactory. The raw bytes are retained for cache/diagnostics.
   */
  /**
   * HTTP texture ingestion is synchronous by design: the fetch worker must know
   * that this response really decoded before it abandons the next capability.
   * UDP ingestion remains asynchronous through decode().
   */
  fun acceptHttpTexture(uuid: String, contentType: String, data: ByteArray): Boolean {
    val key = uuid.lowercase()
    if (data.isEmpty() || data.size > MAX_COMPRESSED) return false
    synchronized(this) {
      if (bitmaps.containsKey(key)) return true
      putRawLocked(key, data)
    }

    val ct = contentType.lowercase()
    val looksJ2k = ct.contains("j2c") || ct.contains("j2k") || ct.contains("jp2") ||
      ct.contains("jpeg2000") ||
      (data.size >= 2 && data[0] == 0xFF.toByte() && data[1] == 0x4F.toByte()) ||
      (data.size >= 12 && data[4] == 0x6A.toByte() && data[5] == 0x50.toByte() &&
        data[6] == 0x20.toByte() && data[7] == 0x20.toByte())

    val bitmap = if (looksJ2k) {
      decodeToBitmapSync(key, data)
    } else {
      try {
        // 7.84 D2: calidad (resolución máxima de decodificación). En el
        // camino BitmapFactory el downscale es inSampleSize (potencia de
        // 2, sin escalar a mano); en el camino J2C se escala tras
        // decodificar (el decodificador nativo no tiene punto de downscale).
        val maxDim = try { GfxSettings.maxTextureDimension() } catch(_: Throwable) { 1024 }
        val bm = if (maxDim >= 1024) {
          BitmapFactory.decodeByteArray(data, 0, data.size)
        } else {
          val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
          val biggest = maxOf(bounds.outWidth, bounds.outHeight)
          var sample = 1
          while (biggest / sample > maxDim) sample *= 2
          if (sample > 1) {
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
          } else {
            BitmapFactory.decodeByteArray(data, 0, data.size)
          }
        }
        // 7.83 C17: alfa real medido sobre el bitmap decodificado.
        if (bm != null) CachedBitmap(bm, classifyBitmap(bm)) else null
      } catch (_: Throwable) { null }
    }

    // Última oportunidad para capability implementations que omiten o
    // etiquetan mal el Content-Type. 7.83: el bitmap decodificado aquí
    // SÍ se inserta en la caché (antes se descartaba y la textura
    // quedaba como "no descargada" para siempre).
    val entry = bitmap ?: if (!looksJ2k) decodeToBitmapSync(key, data) else null
    if (entry == null) return false
    // 7.84 D2: el bitmap J2C sale a tamaño completo del decodificador
    // nativo; si la calidad pide menos, se escala aquí y se vuelve a
    // clasificar el alfa (el escalado puede cambiarlo).
    var finalEntry: CachedBitmap = entry
    try {
      val maxDim = GfxSettings.maxTextureDimension()
      val bw = entry.bitmap.width
      val bh = entry.bitmap.height
      if (bw > maxDim || bh > maxDim) {
        val scale = maxDim.toFloat() / maxOf(bw, bh).toFloat()
        val nw = maxOf(1, (bw * scale).toInt())
        val nh = maxOf(1, (bh * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(entry.bitmap, nw, nh, true)
        if (scaled != null && scaled !== entry.bitmap) {
          try { entry.bitmap.recycle() } catch(_: Throwable) {}
          finalEntry = CachedBitmap(scaled, classifyBitmap(scaled))
        }
      }
    } catch(_: Throwable) {}
    val decoded = finalEntry.bitmap

    synchronized(this) {
      if (bitmaps.containsKey(key)) {
        try { decoded.recycle() } catch (_: Throwable) {}
        return true
      }
      bitmaps[key] = finalEntry
      httpCompleteCount++
      decodedCount++
      lastResult = "ok:" + key + ":" + decoded.width + "x" + decoded.height + ":http"
    }
    try {
      AgentLoop.onTick?.invoke(
        "TEX-HTTP-DECODE-OK id8=" + key.take(8) +
          " size=" + decoded.width + "x" + decoded.height +
          " ct=" + contentType
      )
    } catch (_: Throwable) {}
    return true
  }

  private fun decodeToBitmapSync(uuid: String, compressed: ByteArray): CachedBitmap? {
    return try {
      val pixels = J2kDecoder.decodeNative(compressed) ?: return null
      if (pixels.size < 8) return null
      val bb = ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN)
      val width = bb.int
      val height = bb.int
      if (width < 1 || height < 1 || width > 4096 || height > 4096) return null
      val needed = 8L + width.toLong() * height.toLong() * 4L
      if (needed > pixels.size.toLong()) return null
      val argb = IntArray(width * height)
      var o = 8
      for (i in argb.indices) {
        val r = pixels[o++].toInt() and 255
        val g = pixels[o++].toInt() and 255
        val b = pixels[o++].toInt() and 255
        val a = pixels[o++].toInt() and 255
        argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
      }
      val bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
      // 7.83 C17: alfa real medido sobre los píxeles decodificados.
      CachedBitmap(bitmap, classifyAlpha(argb, width, height))
    } catch (_: Throwable) {
      null
    }
  }

  fun acceptHttpJ2c(uuid: String, data: ByteArray): Boolean =
    acceptHttpTexture(uuid, "image/x-j2c", data)

  private fun decode(uuid: String, codec: Int, compressed: ByteArray) {
    synchronized(this) {
      if (!decoding.add(uuid)) return
    }
    scope.launch {
      try {
        if (codec != J2C_IMAGE_CODEC) throw IllegalArgumentException("codec=" + codec)
        val pixels = J2kDecoder.decodeNative(compressed) ?: throw IllegalStateException("OpenJPEG-rechazo-J2C")
        if (pixels.size < 8) throw IllegalStateException("salida-corta")
        val bb = ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN)
        val width = bb.int
        val height = bb.int
        if (width < 1 || height < 1 || width > 4096 || height > 4096) throw IllegalStateException("dimensiones=" + width + "x" + height)
        val needed = 8L + width.toLong() * height.toLong() * 4L
        if (needed > pixels.size.toLong()) throw IllegalStateException("rgba-corta=" + pixels.size)
        val argb = IntArray(width * height)
        var offset = 8
        for (i in argb.indices) {
          val r = pixels[offset++].toInt() and 255
          val g = pixels[offset++].toInt() and 255
          val b = pixels[offset++].toInt() and 255
          val a = pixels[offset++].toInt() and 255
          argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
        synchronized(this@ImageAssets) {
          // 7.83 C17: alfa real medido sobre los píxeles decodificados.
          bitmaps[uuid] = CachedBitmap(bitmap, classifyAlpha(argb, width, height))
          decodedCount++
          decoding.remove(uuid)
          lastResult = "ok:" + uuid + ":" + width + "x" + height
        }
        try { AgentLoop.onTick?.invoke("TEX-J2K-OK id8=" + uuid.take(8) + " size=" + width + "x" + height) } catch (_: Throwable) {}
      } catch (e: Throwable) {
        synchronized(this@ImageAssets) {
          failedCount++
          decoding.remove(uuid)
          lastResult = "fail:" + uuid.take(8) + ":" + (e.message ?: e.javaClass.simpleName)
        }
        try { AgentLoop.onTick?.invoke("TEX-J2K-FAIL id8=" + uuid.take(8) + " cause=" + (e.message ?: e.javaClass.simpleName)) } catch (_: Throwable) {}
      }
    }
  }

  @Synchronized private fun putRawLocked(uuid: String, data: ByteArray) {
    val old = raw.put(uuid, data)
    if (old != null) rawBytes -= old.size.toLong()
    rawBytes += data.size.toLong()
    while (rawBytes > maxRawBytes() && raw.isNotEmpty()) {
      val first = raw.entries.first()
      if (first.key == uuid && raw.size == 1) break
      rawBytes -= first.value.size.toLong()
      raw.remove(first.key)
    }
  }

  @Synchronized fun bitmap(uuid: String): Bitmap? = bitmaps[uuid.lowercase()]?.bitmap
  /** Return a stable upload snapshot so the LRU can recycle its cached bitmap safely. */
  @Synchronized fun bitmapCopy(uuid: String): Bitmap? {
    val src = bitmaps[uuid.lowercase()]?.bitmap ?: return null
    return try { src.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
  }
  // 7.83 C17: copia estable + su AlphaKind en la misma lectura
  // sincronizada, para que textureFor guarde el metadato junto a la
  // textura GL sin carrera con la evicción LRU.
  @Synchronized fun bitmapCopyWithKind(uuid: String): Pair<Bitmap, AlphaKind>? {
    val entry = bitmaps[uuid.lowercase()] ?: return null
    val copy = try { entry.bitmap.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null } ?: return null
    return copy to entry.alphaKind
  }
  // 7.83 C17: alfa real de una textura en caché; UNKNOWN si aún no hay
  // bitmap (no confundir con "transparente": sin bitmap es MISSING en
  // el renderer, no UNKNOWN).
  @Synchronized fun alphaKind(uuid: String): AlphaKind =
    bitmaps[uuid.lowercase()]?.alphaKind ?: AlphaKind.UNKNOWN
  @Synchronized fun has(uuid: String): Boolean = bitmaps.containsKey(uuid.lowercase())
  @Synchronized fun bitmapCount(): Int = bitmaps.size
  @Synchronized fun rawCount(): Int = raw.size
  @Synchronized fun pendingCount(): Int = pending.size
  @Synchronized fun hasPending(uuid: String): Boolean = pending.containsKey(uuid.lowercase())

  /**
   * Lumiya-compatible UDP recovery: restart the entire transfer from Packet=0.
   * Individual ImagePacket retransmission is intentionally avoided here.
   */
  @Synchronized fun missingRequests(limit: Int = 2): List<Pair<String, Int>> {
    val now = System.currentTimeMillis()
    val result = ArrayList<Pair<String, Int>>(limit)
    for ((uuid, transfer) in pending) {
      if (result.size >= limit) break
      if (transfer.expected <= 0) continue
      if (now - transfer.lastReceivedMs < UDP_STALL_MS) continue
      if (now - transfer.lastRetryMs < UDP_RETRY_MS) continue
      if (transfer.retries >= 2) continue
      transfer.retries++
      transfer.lastRetryMs = now
      result.add(uuid to 0)
    }
    return result
  }

  @Synchronized fun pendingTop(): String {
    val ids = pending.entries.take(8).map { e ->
      var missing = 1
      while (missing <= e.value.packetCount && e.value.parts.containsKey(missing)) missing++
      e.key.take(8) + "=" + e.value.receivedBytes + "/" + e.value.expected +
        "/pk=" + e.value.packetCount + "/miss=" + missing
    }
    return "IMAGE-PEND-DET n=" + pending.size + " ids=" + if (ids.isEmpty()) "-" else ids.joinToString(",")
  }

  @Synchronized fun keySummary(limit: Int = 10): String {
    val keys = bitmaps.keys.take(limit).map { it.take(8) }
    return if (keys.isEmpty()) "-" else keys.joinToString(",")
  }

  @Synchronized fun touchIds(ids: List<String>) {}

  @Synchronized fun status(): String {
    // 7.83 C17: conteo de texturas en caché por alfa real.
    var aOpaque = 0
    var aCutout = 0
    var aBlended = 0
    var aUnknown = 0
    for (entry in bitmaps.values) {
      when (entry.alphaKind) {
        AlphaKind.OPAQUE -> aOpaque++
        AlphaKind.CUTOUT -> aCutout++
        AlphaKind.BLENDED -> aBlended++
        AlphaKind.UNKNOWN -> aUnknown++
      }
    }
    return "TEX-ASSETS packets=" + packetCount +
      " complete=" + completeCount +
      " decoded=" + decodedCount +
      " failed=" + failedCount +
      " httpComplete=" + httpCompleteCount +
      " cache=" + bitmaps.size +
      " alpha=opaque:" + aOpaque + ",cutout:" + aCutout + ",blended:" + aBlended + ",unknown:" + aUnknown +
      " raw=" + raw.size +
      " rawMB=" + "%.1f".format(rawBytes.toDouble() / 1048576.0) +
      " pending=" + pending.size +
      " keys=" + keySummary() +
      " last=" + lastResult
  }

  private fun uuidAt(bytes: ByteArray): String? {
    if (bytes.size < 16) return null
    val h = UdpCircuit.hexPrev(bytes, 16).lowercase()
    return try {
      UUID.fromString(
        h.substring(0, 8) + "-" + h.substring(8, 12) + "-" +
          h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20, 32)
      ).toString()
    } catch (_: Throwable) { null }
  }

  private fun u16(bytes: ByteArray, offset: Int): Int =
    if (offset + 1 < bytes.size)
      (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
    else -1

  private fun u32(bytes: ByteArray, offset: Int): Int =
    if (offset + 3 < bytes.size)
      (bytes[offset].toInt() and 255) or
        ((bytes[offset + 1].toInt() and 255) shl 8) or
        ((bytes[offset + 2].toInt() and 255) shl 16) or
        ((bytes[offset + 3].toInt() and 255) shl 24)
    else -1
}

object J2kDecoder {
  init { NdkCore.helloSafe() }
  @JvmStatic external fun decodeNative(data: ByteArray): ByteArray?
}
