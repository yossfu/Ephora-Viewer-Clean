package com.ephora.sl

/** Terrain texture identifiers and height bands advertised by RegionHandshake. */
object TerrainComposition {
  private const val NULL_UUID = "00000000-0000-0000-0000-000000000000"
  @Volatile private var details: List<String> = emptyList()
  @Volatile private var starts: List<Float> = emptyList()
  @Volatile private var ranges: List<Float> = emptyList()
  // 7.83: nombre de la región del último RegionHandshake (Low 148).
  // La app lo descartaba; el reporte necesita region=<nombre|?>.
  @Volatile var regionName: String = ""
    private set
  // 7.84: bake central de la región (RegionHandshake, RegionInfo4,
  // RegionProtocols U64 bit 0). Known=false = el handshake no trajo (o no
  // se pudo leer) el bloque RegionInfo4; el bake no se decide por él.
  @Volatile var waterHeight = 20f
    private set
  @Volatile var centralBake: Boolean = false
    private set
  @Volatile var centralBakeKnown: Boolean = false
    private set
  @Volatile var regionProtocols: Long = 0L
    private set
  @Volatile var lastError: String? = null
    private set

  @Synchronized fun reset() {
    details = emptyList()
    starts = emptyList()
    ranges = emptyList()
    regionName = ""
    waterHeight = 20f
    centralBake = false
    centralBakeKnown = false
    regionProtocols = 0L
    lastError = null
  }

  fun textureIds(): List<String> = details.filter { it != NULL_UUID }
  fun detailTextures(): List<String> = details.map { if (it == NULL_UUID) "" else it }
  fun startHeights(): List<Float> = starts
  fun heightRanges(): List<Float> = ranges
  fun baseTexture(): String = details.firstOrNull { it != NULL_UUID }.orEmpty()
  fun status(): String {
    val ids = details.filter { it != NULL_UUID }.map { it.take(8) }
    return "TERRAIN-TEX ids=${ids.size} base=${baseTexture().take(8).ifEmpty { "-" }} all=${if (ids.isEmpty()) "-" else ids.joinToString(",")} bands=${starts.size}/4 err=${lastError ?: "-"} agua=${waterHeight} bake=${if (!centralBakeKnown) "?" else if (centralBake) "si" else "no"}"
  }

  /** RegionHandshake: parse the fixed RegionInfo block after LLUDP message ID removal. */
  @Synchronized fun accept(payload: ByteArray): String? {
    try {
      var p = 0
      fun need(n: Int) { require(n >= 0 && p + n <= payload.size) { "truncated@${p}+${n}" } }
      fun skip(n: Int) { need(n); p += n }
      fun readU8(): Int { need(1); return payload[p++].toInt() and 0xff }
      fun readF32(): Float { need(4); val v = java.nio.ByteBuffer.wrap(payload, p, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).float; p += 4; return v }
      fun readUuid(): String {
        need(16)
        val h = payload.copyOfRange(p, p + 16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        p += 16
        return "${h.substring(0,8)}-${h.substring(8,12)}-${h.substring(12,16)}-${h.substring(16,20)}-${h.substring(20,32)}"
      }
      skip(4) // RegionFlags U32
      skip(1) // SimAccess U8
      val nameLen = readU8()
      // 7.83: guardar el SimName en vez de descartarlo (region=<nombre|?>).
      // Si está truncado, need() lanza y el handshake entero falla como antes.
      need(nameLen)
      val simName = String(payload.copyOfRange(p, p + nameLen), Charsets.UTF_8)
      p += nameLen
      skip(16) // SimOwner LLUUID
      skip(1) // IsEstateManager BOOL
      // 7.89: la altura del agua la manda el sim (antes se saltaba y el
      // plano de agua fijo en 20 podia tapar suelo seco o dejar seco el
      // fondo marino). Si viene absurda se conserva la anterior.
      val wh = readF32()
      try { if (wh.isFinite()) waterHeight = wh.coerceIn(-100f, 1000f) } catch (_: Throwable) {}
      skip(4) // BillableFactor F32
      skip(16) // CacheID LLUUID
      val ids = (0 until 8).map { readUuid() }
      val hs = (0 until 4).map { readF32() }
      val rs = (0 until 4).map { readF32() }
      require(ids.size == 8 && hs.all { it.isFinite() } && rs.all { it.isFinite() }) { "invalid-composition" }
      details = ids.drop(4)
      starts = hs
      ranges = rs
      regionName = simName
      lastError = null
      // 7.84: RegionInfo4 (tras RegionInfo2 y RegionInfo3): bit 0 de
      // RegionProtocols = la región soporta bake central
      // (message_template.msg:3174-3177; visor oficial llviewerregion.cpp:
      // mCentralBakeVersion = region_protocols & 1). Parseo indulgente:
      // si el payload se acaba antes, el terreno ya está guardado y el
      // bake queda como desconocido (no se invalida el handshake).
      try {
        // RegionInfo2: RegionID LLUUID (16).
        skip(16)
        // RegionInfo3: CPUClassID S32 (4) + CPURatio S32 (4) + 3 strings Var1.
        skip(4)
        skip(4)
        repeat(3) {
          val sl = readU8()
          skip(sl)
        }
        // RegionInfo4 Variable: count U8 + entradas de 16 B
        // (RegionFlagsExtended U64 + RegionProtocols U64).
        val count4 = readU8()
        if (count4 >= 1) {
          skip(8) // RegionFlagsExtended
          val proto = java.nio.ByteBuffer.wrap(payload, p, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long
          p += 8
          regionProtocols = proto
          centralBake = (proto and 1L) != 0L
          centralBakeKnown = true
        }
      } catch (_: Throwable) {}
      return status()
    } catch (e: Throwable) {
      lastError = e.message ?: e.javaClass.simpleName
      return "TERRAIN-HANDSHAKE-ERROR ${lastError}"
    }
  }
}
