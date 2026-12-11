package com.ephora.sl

/**
 * 7.85 punto 6 — Estado RX de AvatarAnimation (módulo NUEVO).
 *
 * Recibe el payload ya decodificado de AvatarAnimation y guarda, por agente
 * (UUID del remitente), la lista de animaciones activas que el sim le atribuye.
 *
 * Formato (message_template.msg, "AvatarAnimation High 20 Trusted Unencoded",
 * simulator --> viewer):
 *   Sender Single: ID LLUUID (16 B)
 *   AnimationList Variable: count U8, por entrada AnimID LLUUID (16 B) +
 *     AnimSequenceID S32 (4 B, little-endian)
 *   AnimationSourceList Variable: count U8, por entrada ObjectID LLUUID (16 B)
 *   PhysicalAvatarEventList Variable: count U8, por entrada TypeData
 *     Variable 1 (U8 longitud + bytes; contenido opaco en 7.85, solo se cuenta)
 * Con 1 animación el payload mide 39 B (16+1+20+1+1).
 *
 * EL PUZZLE med:14 / 0xFFFF0014: el mensaje es High 20 (id 0x14, 1 byte), pero
 * en los reportes de Rerir aparece como descartado "med:14" (y la forma
 * 0xFFFF0014 es la que da UdpCircuit.decode cuando el cuerpo empieza por
 * FF FF 00 14). Este módulo ACEPTA AMBAS FORMAS (mid==20 y mid==0xFFFF0014)
 * y registra cuál llegó (contadores nHigh20 / nLow14 y la línea
 * ANIM-RX-FORM la primera vez que llega la forma baja). El handler debe
 * instalarse en AgentLoop.sniff() ANTES de la rama de desconocidos y las dos
 * formas deben excluirse de la lista de exclusión de esa rama; si no, el
 * mensaje seguirá cayendo en RX-DESC-TOP como med:14.
 *
 * Hilo: accept() se llama desde el hilo IO de AgentLoop; animsFor() se lee
 * desde AvatarAnimator (hilo GL). La sincronización es un synchronized
 * sobre el mapa, con copias de la lista (las listas se reemplazan enteras,
 * nunca se mutan in situ).
 *
 * Nunca lanza excepciones y nunca registra session_id / agent_id completos:
 * solo los 8 primeros hex del UUID en las líneas de debug.
 */
object AvatarAnimationState {

  /** Una animación activa según el sim. seqId ordena reinicios del mismo id. */
  data class RxAnim(val animId: String, val seqId: Int)

  /** Estado por agente remitente. */
  data class AgentAnims(
    val senderUuid: String,
    val anims: List<RxAnim>,
    val sources: List<String>,
    val eventCount: Int,
    val lastRxMs: Long,
    val lastForm: String
  )

  private val lock = Any()
  private val agents = LinkedHashMap<String, AgentAnims>()
  @Volatile private var nHigh20 = 0L
  @Volatile private var nLow14 = 0L
  @Volatile private var nMalformed = 0L
  @Volatile private var nAccepted = 0L
  @Volatile private var low14Logged = false
  @Volatile private var lastLineMs = 0L

  /** UUID (16 B, big-endian en el wire) a string con guiones, minúsculas. */
  fun uuidString(bytes: ByteArray, off: Int): String? {
    if (off < 0 || off + 16 > bytes.size) return null
    val hex = "0123456789abcdef"
    val sb = StringBuilder(36)
    for (i in 0 until 16) {
      if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
      val v = bytes[off + i].toInt() and 0xFF
      sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
    }
    return sb.toString()
  }

  private fun s32le(p: ByteArray, o: Int): Int {
    if (o < 0 || o + 4 > p.size) return 0
    return (p[o].toInt() and 0xFF) or
      ((p[o + 1].toInt() and 0xFF) shl 8) or
      ((p[o + 2].toInt() and 0xFF) shl 16) or
      (p[o + 3].toInt() shl 24)
  }

  /**
   * Acepta un AvatarAnimation. `msgId` es 20 (High 20) o 0xFFFF0014.
   * Devuelve una línea de debug cuando el SET de animaciones del agente
   * cambió o han pasado ≥ 10 s desde la última línea (para no inundar el
   * reporte); null en caso contrario. Devuelve null también si el payload
   * es malformado (cuenta nMalformed).
   */
  fun accept(payload: ByteArray, msgId: Int): String? {
    val form = if (msgId == 20) "high20" else if (msgId == 0xFFFF0014.toInt()) "low14" else "otro"
    if (form == "otro") {
      nMalformed++
      return null
    }
    if (form == "high20") nHigh20++ else nLow14++
    // Mínimo: sender (16) + count anims (1) + count sources (1) + count events (1).
    if (payload.size < 19) {
      nMalformed++
      return null
    }
    val sender = uuidString(payload, 0) ?: run { nMalformed++; return null }
    var p = 16
    val animCount = payload[p++].toInt() and 0xFF
    if (animCount > 64) { nMalformed++; return null }
    if (p + animCount * 20 > payload.size) { nMalformed++; return null }
    val anims = ArrayList<RxAnim>(animCount)
    for (i in 0 until animCount) {
      val id = uuidString(payload, p) ?: run { nMalformed++; return null }
      val seq = s32le(payload, p + 16)
      anims.add(RxAnim(id, seq))
      p += 20
    }
    if (p >= payload.size) { nMalformed++; return null }
    val srcCount = payload[p++].toInt() and 0xFF
    if (srcCount > 64) { nMalformed++; return null }
    if (p + srcCount * 16 > payload.size) { nMalformed++; return null }
    val sources = ArrayList<String>(srcCount)
    for (i in 0 until srcCount) {
      val id = uuidString(payload, p) ?: run { nMalformed++; return null }
      sources.add(id)
      p += 16
    }
    if (p >= payload.size) { nMalformed++; return null }
    val evCount = payload[p++].toInt() and 0xFF
    if (evCount > 64) { nMalformed++; return null }
    for (i in 0 until evCount) {
      if (p >= payload.size) { nMalformed++; return null }
      val len = payload[p++].toInt() and 0xFF
      if (p + len > payload.size) { nMalformed++; return null }
      p += len // TypeData opaco en 7.85: solo se cuenta.
    }
    nAccepted++
    val now = System.currentTimeMillis()
    val senderKey = sender.lowercase()
    var line: String? = null
    synchronized(lock) {
      val prev = agents[senderKey]
      val changed = prev == null || prev.anims != anims || prev.sources != sources
      agents[senderKey] = AgentAnims(senderKey, anims, sources, evCount, now, form)
      if (agents.size > 64) {
        val oldest = agents.entries.minByOrNull { it.value.lastRxMs }?.key
        if (oldest != null && oldest != senderKey) agents.remove(oldest)
      }
      if (changed || now - lastLineMs >= 10_000L) {
        lastLineMs = now
        val ids = anims.joinToString(" ") { it.animId.take(8) + ":" + it.seqId }
        line = "ANIM-RX sender=" + senderKey.take(8) + " n=" + anims.size +
          " form=" + form + (if (ids.isEmpty()) "" else " [" + ids + "]") +
          (if (sources.isNotEmpty()) " src=" + sources.size else "") +
          (if (evCount > 0) " ev=" + evCount else "")
      }
    }
    if (form == "low14" && !low14Logged) {
      low14Logged = true
      return "ANIM-RX-FORM low14 (0xFFFF0014) sender=" + senderKey.take(8) +
        " — el sim envía AvatarAnimation en forma baja, no High 20"
    }
    return line
  }

  /** Snapshot (copia) de las animaciones activas de un agente, o vacía. */
  fun animsFor(agentUuid: String): List<RxAnim> {
    if (agentUuid.isEmpty()) return emptyList()
    synchronized(lock) {
      return agents[agentUuid.lowercase()]?.anims?.toList() ?: emptyList()
    }
  }

  /** Última recepción (ms) de un agente, o 0 si nunca. */
  fun lastRxMs(agentUuid: String): Long {
    synchronized(lock) {
      return agents[agentUuid.lowercase()]?.lastRxMs ?: 0L
    }
  }

  /** Agentes con estado RX (para el diagnóstico). */
  fun agentCount(): Int {
    synchronized(lock) { return agents.size }
  }

  fun reset() {
    synchronized(lock) { agents.clear() }
    nHigh20 = 0L; nLow14 = 0L; nMalformed = 0L; nAccepted = 0L
    low14Logged = false; lastLineMs = 0L
  }

  fun status(): String {
    var last = "-"
    var lastN = 0
    synchronized(lock) {
      val e = agents.entries.maxByOrNull { it.value.lastRxMs }
      if (e != null) { last = e.key.take(8); lastN = e.value.anims.size }
    }
    return "ANIM-RX agents=" + agentCount() + " ok=" + nAccepted +
      " high20=" + nHigh20 + " low14=" + nLow14 + " malformed=" + nMalformed +
      " last=" + last + " n=" + lastN
  }
}
