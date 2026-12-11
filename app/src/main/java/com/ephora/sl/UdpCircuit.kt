package com.ephora.sl
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
object UdpCircuit {
  var seq = 1
  @Volatile var sessionSock: DatagramSocket? = null
  @Volatile var sessionAddr: InetAddress? = null
  // 7.81 C8: true solo si el último handshakeOnce recibió RegionHandshake.
  @Volatile var handshakeOk = false
  // 7.84: posición y handle del último AgentMovementComplete (Low 250)
  // VISTO DURANTE EL HANDSHAKE. El sim lo envía como respuesta al
  // CompleteAgentMovement, dentro del drain de handshakeOnce(), ANTES de
  // que AgentLoop.start() arranque su bucle: si no se guarda aquí, el
  // loop no lo ve nunca (UDP sin replay) y la predicción arranca en el
  // default (128,128,25) con handle=? (reporte 7.83). AgentLoop.start()
  // inicializa px/py/pz y regionHandle desde aquí.
  @Volatile var amcPosX = Double.NaN
  @Volatile var amcPosY = Double.NaN
  @Volatile var amcPosZ = Double.NaN
  @Volatile var amcHandle = -1L
  @Volatile var amcSeenMs = 0L
  /** Parsea un payload de AgentMovementComplete (misma geometría que el
   * sniff de AgentLoop: Position en 32, RegionHandle U64 en 56) y lo
   * guarda en el stash. Devuelve true si la posición era válida. */
  fun parseMovementCompletePayload(pl: ByteArray): Boolean {
    return try {
      var okPos = false
      if (pl.size >= 44) {
        val bb = ByteBuffer.wrap(pl, 32, 12).order(ByteOrder.LITTLE_ENDIAN)
        val x = bb.float
        val y = bb.float
        val z = bb.float
        if (x.isFinite() && y.isFinite() && z.isFinite() && x >= 0f && x <= 256f && y >= 0f && y <= 256f && z >= -100f && z <= 2000f) {
          amcPosX = x.toDouble()
          amcPosY = y.toDouble()
          amcPosZ = z.toDouble()
          okPos = true
        }
      }
      if (pl.size >= 64) {
        val handle = ByteBuffer.wrap(pl, 56, 8).order(ByteOrder.LITTLE_ENDIAN).long
        if (handle != 0L) amcHandle = handle
      }
      if (okPos || amcHandle != -1L) amcSeenMs = System.currentTimeMillis()
      okPos
    } catch (_: Throwable) { false }
  }
  fun ensureSessionSock(): DatagramSocket {
    var s = sessionSock
    if (s == null || s.isClosed) {
      s = DatagramSocket()
      sessionSock = s
    }
    return s
  }
  var rxTotal = 0L
  val rxByName = LinkedHashMap<String, Long>()
  fun noteRx(name: String) {
    rxTotal++
    rxByName[name] = (rxByName[name] ?: 0L) + 1
    if (rxByName.size > 24) { val k = rxByName.keys.first(); rxByName.remove(k) }
  }
  fun rxCountLine(): String {
    val top = rxByName.entries.sortedByDescending { it.value }.take(6).joinToString(",") { it.key + ":" + it.value }
    return "RX-COUNT total=" + rxTotal + (if (top.isNotEmpty()) " " + top else "")
  }
  fun resetRx() { rxTotal = 0; rxByName.clear() }
  fun lastSeq(): Long = (seq - 1).toLong() and 0xFFFFFFFFL
  // Longitud del último payload de AgentUpdate construido (115 B). El TX-HEX
  // se trunca a 64 B y nunca muestra los ControlFlags (van al final del
  // paquete), así que esta variable alimenta la línea de log AU-ENVIA.
  @Volatile var lastAuPayloadLen = 0
  fun uuidBE(u: String): ByteArray {
    val id = try { UUID.fromString(u) } catch(_: Throwable) { UUID(0L, 0L) }
    val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
    bb.putLong(id.mostSignificantBits)
    bb.putLong(id.leastSignificantBits)
    return bb.array()
  }
  fun headerReliable(): ByteArray {
    val bb = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
    bb.put(0x40.toByte())
    bb.putInt(seq++)
    bb.put(0x00.toByte())
    return bb.array()
  }
  fun headerUnreliable(): ByteArray {
    val bb = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
    bb.put(0x00.toByte())
    bb.putInt(seq++)
    bb.put(0x00.toByte())
    return bb.array()
  }
  // Cabecera unreliable + ZEROCODED (flag 0x80). OBLIGATORIA para AgentUpdate:
  // su cuerpo va zerocodeado (zeroEncode) y el sim decide si decodificarlo
  // SOLO por este bit (igual que hace el decode() de esta misma clase:
  // "if ((flags and 0x80) != 0) body = zeroDecode(body)"). Con headerUnreliable()
  // (0x00) el sim parseaba el cuerpo zerocodeado como si fuera raw: BodyRotation.x
  // salía -5.76e35 (cuaternión inválido) y ControlFlags se leía corrido, así que
  // el sim nunca veía AT_POS y el avatar jamás se movía. Los demás mensajes con
  // headerUnreliable() (ackPacket, completePingCheck) llevan el cuerpo en raw, por
  // eso a ellos no les afectaba.
  fun headerUnreliableZerocoded(): ByteArray {
    val bb = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
    bb.put(0x80.toByte())
    bb.putInt(seq++)
    bb.put(0x00.toByte())
    return bb.array()
  }
  fun useCircuitCode(circuit: Int, sessionId: String, agentId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x03.toByte())
    p.putInt(circuit)
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(uuidBE(sessionId))
    p.put(uuidBE(agentId))
    return h + p.array()
  }
  fun completeMovement(agentId: String, sessionId: String, circuit: Int): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0xF9.toByte())
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(circuit)
    return h + p.array()
  }
  fun handshakeReply(agentId: String, sessionId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x95.toByte())
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    // 7.84: REGION_HANDSHAKE_SUPPORTS_SELF_APPEARANCE (1U << 2 = 0x4,
    // visor oficial llviewerregion.cpp:3226). Con Flags=0 el sim no
    // considera al visor compatible con el bake central y no envía el
    // AvatarAppearance propio: una de las causas del avatar gris.
    p.putInt(0x4)
    return h + p.array()
  }
  fun ackPacket(seqs: List<Long>): ByteArray {
    val h = headerUnreliable()
    val p = ByteBuffer.allocate(4 + seqs.size * 4 + 1).order(ByteOrder.LITTLE_ENDIAN)
    p.put(0xFF.toByte())
    p.put(0xFF.toByte())
    p.put(0xFF.toByte())
    p.put(0xFB.toByte())
    p.put(seqs.size.toByte())
    for (s in seqs) p.putInt(s.toInt())
    return h + p.array()
  }
  fun completePingCheck(pingId: Int): ByteArray {
    val h = headerUnreliable()
    return h + byteArrayOf(0x02.toByte(), pingId.toByte())
  }
  fun hexPrev(b: ByteArray, n: Int): String {
    val sb = StringBuilder()
    for (i in 0 until n.coerceAtMost(b.size)) sb.append("%02X".format(b[i]))
    return sb.toString()
  }
  fun txHex(name: String, seqUsed: Long, pkt: ByteArray, n: Int = 64): String {
    return "TX-HEX " + name + " seq=" + seqUsed + " " + hexPrev(pkt, n.coerceAtMost(pkt.size))
  }
  fun zeroDecode(data: ByteArray): ByteArray {
    val out = mutableListOf<Byte>()
    var i = 0
    while (i < data.size) {
      val b = data[i].toInt() and 0xFF
      if (b == 0 && i + 1 < data.size) {
        val n = data[i + 1].toInt() and 0xFF
        repeat(n) { out.add(0) }
        i += 2
      } else { out.add(data[i]); i++ }
    }
    return out.toByteArray()
  }
  fun zeroEncode(data: ByteArray): ByteArray {
    val out = mutableListOf<Byte>()
    var i = 0
    while (i < data.size) {
      if (data[i] == 0.toByte()) {
        var k = 0
        while (i + k < data.size && data[i + k] == 0.toByte() && k < 255) k++
        out.add(0.toByte())
        out.add(k.toByte())
        i += k
      } else { out.add(data[i]); i++ }
    }
    return out.toByteArray()
  }
  fun requestMultipleObjects(agentId: String, sessionId: String, ids: List<Long>): ByteArray {
    val take = ids.take(32)
    val p = ByteBuffer.allocate(2 + 16 + 16 + 1 + take.size * 5).order(ByteOrder.LITTLE_ENDIAN)
    p.put(0xFF.toByte())
    p.put(0x03.toByte())
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.put(take.size.toByte())
    for (id in take) {
      p.put(0x00.toByte())
      p.putInt((id and 0xFFFFFFFFL).toInt())
    }
    val body = zeroEncode(p.array())
    val bb = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
    bb.put(0xC0.toByte())
    bb.putInt(seq++)
    bb.put(0x00.toByte())
    return bb.array() + body
  }
  fun agentThrottle(agentId: String, sessionId: String, circuit: Int): ByteArray {
    val kbps = floatArrayOf(50f, 70f, 14f, 14f, 136f, 136f, 80f)
    val p = ByteBuffer.allocate(4 + 16 + 16 + 4 + 4 + 1 + 28).order(ByteOrder.LITTLE_ENDIAN)
    p.put(0xFF.toByte())
    p.put(0xFF.toByte())
    p.put(0x00.toByte())
    p.put(0x51.toByte())
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(circuit)
    p.putInt(0)
    p.put(28.toByte())
    for (v in kbps) p.putFloat(v * 1024f)
    val body = zeroEncode(p.array())
    val bb = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
    bb.put(0xC0.toByte())
    bb.putInt(seq++)
    bb.put(0x00.toByte())
    return bb.array() + body
  }
  data class Rx(val flags: Int, val seq: Long, val msgId: Int, val name: String, val ackRx: Int, val raw: ByteArray)
  data class Decoded(val flags: Int, val seq: Long, val msgId: Int, val payload: ByteArray, val ackRx: Int)
  fun msgName(id: Int): String {
    return when (id) {
      1 -> "StartPingCheck"
      158 -> "AvatarAppearance"
      20 -> "AvatarAnimation"
      0xFFFF0014.toInt() -> "AvatarAnimation"
      2 -> "CompletePingCheck"
      4 -> "AgentUpdate"
      0xFF06 -> "CoarseLocationUpdate"
      0xFFFF0003.toInt() -> "UseCircuitCode"
      0xFFFF00F9.toInt() -> "CompleteAgentMovement"
      0xFFFF0094.toInt() -> "RegionHandshake"
      0xFFFF0095.toInt() -> "RegionHandshakeReply"
      0xFFFF00FA.toInt() -> "AgentMovementComplete"
      0xFFFF008B.toInt() -> "ChatFromSimulator"
      0xFFFF0008.toInt() -> "RequestImage"
      9 -> "ImageData"
      10 -> "ImagePacket"
      86 -> "ImageNotInDatabase"
      0xFFFF0056.toInt() -> "ImageNotInDatabase"
      0xFFFF0040.toInt() -> "TeleportLocal"
      0xFFFF0041.toInt() -> "TeleportLandmarkRequest"
      0xFFFF0042.toInt() -> "TeleportProgress"
      0xFFFF0045.toInt() -> "TeleportFinish"
      0xFFFF0048.toInt() -> "TeleportCancel"
      0xFFFF0049.toInt() -> "TeleportStart"
      0xFFFF0080.toInt() -> "ChatFromViewer"
      0xFFFF0198.toInt() -> "MapNameRequest"
      0xFFFF0199.toInt() -> "MapBlockReply"
      0xFFFF001D.toInt() -> "DirPlacesQuery"
      0xFFFF0023.toInt() -> "DirPlacesReply"
      0xFFFF0036.toInt() -> "ParcelInfoRequest"
      0xFFFF0037.toInt() -> "ParcelInfoReply"
      0xFFFF017F.toInt() -> "AgentIsNowWearing"
      0xFFFF018B.toInt() -> "RezSingleAttachmentFromInv"
      0xFFFF018C.toInt() -> "RezMultipleAttachmentsFromInv"
      0xFFFF018D.toInt() -> "DetachAttachmentIntoInv"
      0xFFFFFFFB.toInt() -> "PacketAck"
      -1 -> "ACK-solo"
      else -> { val u = id.toLong() and 0xFFFFFFFFL; if (u > 0xFFFFL) "otro:" + java.lang.Long.toHexString(u).uppercase() else "med:" + java.lang.Long.toHexString(u).uppercase() }
    }
  }
  fun decode(buf: ByteArray, len: Int): Decoded? {
    if (len < 6) return null
    val flags = buf[0].toInt() and 0xFF
    val sq = ByteBuffer.wrap(buf, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    var end = len
    var ackRx = 0
    if ((flags and 0x10) != 0 && len > 7) {
      val count = buf[len - 1].toInt() and 0xFF
      if (count <= 32 && 1 + count * 4 <= len - 6) {
        ackRx = count
        end = len - 1 - count * 4
      }
    }
    if (end <= 6) return Decoded(flags, sq, -1, ByteArray(0), ackRx)
    var body = buf.copyOfRange(6, end)
    if ((flags and 0x80) != 0) body = zeroDecode(body)
    if (body.isEmpty()) return Decoded(flags, sq, -1, ByteArray(0), ackRx)
    val b0 = body[0].toInt() and 0xFF
    var id = -1
    var idLen = 1
    if (b0 == 0xFF && body.size >= 4 && (body[1].toInt() and 0xFF) == 0xFF) {
      id = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
      idLen = 4
    } else if (b0 == 0xFF && body.size >= 2) {
      id = 0xFF00 or (body[1].toInt() and 0xFF)
      idLen = 2
    } else {
      id = b0
      idLen = 1
    }
    val data = body.copyOfRange(idLen, body.size)
    return Decoded(flags, sq, id, data, ackRx)
  }
  fun parseRx(buf: ByteArray, len: Int): Rx? {
    val d = decode(buf, len) ?: return null
    if (d.msgId == -1 && d.payload.isEmpty()) return Rx(d.flags, d.seq, -1, "ACK-solo", d.ackRx, buf.copyOf(len))
    return Rx(d.flags, d.seq, d.msgId, msgName(d.msgId), d.ackRx, buf.copyOf(len))
  }
  fun pingIdOf(buf: ByteArray, len: Int): Int? {
    val d = decode(buf, len) ?: return null
    if (d.msgId != 1 || d.payload.isEmpty()) return null
    return d.payload[0].toInt() and 0xFF
  }
  // RequestImage High 8, reliable, unencoded.
  fun requestImage(agentId: String, sessionId: String, imageUuid: String): ByteArray {
    return requestImageBody(headerReliable(), agentId, sessionId, imageUuid, 0)
  }
  /** Request/re-request one specific ImagePacket. Packet 0 asks for ImageData; >0 asks for that ImagePacket. */
  fun requestImagePacket(agentId: String, sessionId: String, imageUuid: String, packet: Int): ByteArray {
    return requestImageBody(headerReliable(), agentId, sessionId, imageUuid, 0, packet.coerceAtLeast(0))
  }
  private fun requestImageBody(h: ByteArray, agentId: String, sessionId: String, imageUuid: String, type: Int, packet: Int = 0): ByteArray {
    val p = ByteBuffer.allocate(1 + 32 + 1 + 26).order(ByteOrder.BIG_ENDIAN)
    p.put(0x08.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(1.toByte())
    p.put(uuidBE(imageUuid))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.put(0.toByte())
    p.putFloat(1013000f)
    p.putInt(packet)
    p.put(type.toByte())
    return h + p.array()
  }
  var imgGot = LinkedHashMap<String,Long>()
  var imgWant = LinkedHashMap<String,Long>()
  var imgSeen = LinkedHashMap<String,Long>()
  fun imgReset() { try { imgGot.clear() } catch(_: Throwable) {}
    try { imgWant.clear() } catch(_: Throwable) {}
    try { imgSeen.clear() } catch(_: Throwable) {} }
  private fun u32le(p: ByteArray, o: Int): Long {
    try {
      if (o + 4 > p.size || o < 0) return -1L
      return (ByteBuffer.wrap(p, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL)
    } catch(_: Throwable) { return -1L }
  }
  private fun u16le(p: ByteArray, o: Int): Int {
    try {
      if (o + 2 > p.size || o < 0) return -1
      return ByteBuffer.wrap(p, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    } catch(_: Throwable) { return -1 }
  }
  fun parseImage(msgId: Int, payload: ByteArray): String? {
    try {
      if (payload.size < 16) return null
      if (imgGot.size > 16) imgReset()
      val hex = hexPrev(payload.copyOfRange(0, 16), 16)
      val id8 = hex.take(8)
      if (msgId == 86) return "IMAGE-DATA id=" + id8 + " no-en-db"
      val isPkt = msgId == 10
      if (!isPkt && payload.size < 25) return null
      if (isPkt && payload.size < 20) return null
      var codec = -1
      var size = -1L
      var want = -1L
      var pktN = -1
      var dOff = 0
      if (!isPkt) {
        codec = payload[16].toInt() and 0xFF
        size = u32le(payload, 17)
        want = u16le(payload, 21).toLong()
        dOff = 25
      } else {
        pktN = u16le(payload, 16)
        dOff = 20
      }
      val dlen = u16le(payload, dOff - 2)
      if (dlen < 0) return null
      val got = payload.size - dOff
      var head = "-"
      try { head = hexPrev(payload.copyOfRange(dOff, (dOff + 16).coerceAtMost(payload.size)), 16) } catch(_: Throwable) {}
      val tot = (imgGot[hex] ?: 0L) + got
      imgGot[hex] = tot
      val seen = (imgSeen[hex] ?: 0L) + 1L
      imgSeen[hex] = seen
      if (!isPkt && want > 0) imgWant[hex] = want
      if (size < 0) size = imgWant[hex] ?: -1L
      val w = imgWant[hex] ?: -1L
      var line = "IMAGE-DATA id=" + id8
      if (!isPkt) line += " codec=" + codec + " size=" + size + " pkts=" + want
      else line += " pkt=" + pktN
      line += " got=" + got + " tot=" + tot + " head=" + head
      if ((size > 0 && tot >= size) || (w > 0 && seen >= w)) line += "\nTEX-TABLA-UDP id=" + id8 + " bytes=" + tot + " pkts=" + seen + "/" + w + " completo=si"
      return line
    } catch(_: Throwable) { return null }
  }
  // TeleportHome: TeleportLandmarkRequest Low 65 con LandmarkID nulo (message_template.msg: "teleport to landmark asset ID destination. use LLUUID::null for home").
  // TeleportLocationRequest Low 63: Info{RegionHandle U64 LE, Position LLVector3 LE, LookAt}; libopenmetaverse AgentManager.RequestTeleport: mismo orden y LE.
  fun teleportHome(agentId: String, sessionId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 32 + 16).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x41.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(ByteArray(16))
    return h + p.array()
  }
  fun teleportLocation(agentId: String, sessionId: String, handle: Long, px: Float, py: Float, pz: Float): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 32 + 32).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x3F.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putLong(handle)
    p.putFloat(px); p.putFloat(py); p.putFloat(pz)
    p.putFloat(0f); p.putFloat(1f); p.putFloat(0f)
    return h + p.array()
  }
  // Bloque 1 (8.23): TeleportLandmarkRequest Low 65 = 0xFFFF0041 en el
  // cable (igual que TeleportLocation 0xFFFF003F). AgentData{AgentID 16B,
  // SessionID 16B} + Info{LandmarkID 16B}. UUIDs en BE (como el resto de
  // builders de esta clase); cabecera reliable (Trusted).
  fun teleportLandmark(agentId: String, sessionId: String, landmarkId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 48).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x41.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(uuidBE(landmarkId))
    return h + p.array()
  }
  // Bloque 1 (8.23): MapNameRequest Low 408 = 0xFFFF0198 en el cable
  // (message_template.msg: AgentData{AgentID, SessionID} + RequestData
  // {Flags U32 LE 0, EstateID U32 LE 0, Godlike U8 0} + Name Variable 1
  // {longitud U8 + UTF-8}). Pide regiones por nombre; el sim responde
  // con MapBlockReply Low 409 (0xFFFF0199). Cabecera reliable (Trusted).
  fun mapNameRequest(agentId: String, sessionId: String, name: String): ByteArray {
    val h = headerReliable()
    // Bloque 2 (8.24): el sim compara en minúsculas y espera C-string
    // (nombre + terminador NUL dentro del Variable 1).
    val ql = try { name.trim().lowercase() } catch (_: Throwable) { "" }
    val nb = try { (ql + " ").toByteArray(Charsets.UTF_8).take(200).toByteArray() } catch (_: Throwable) { ByteArray(0) }
    val p = ByteBuffer.allocate(4 + 32 + 4 + 4 + 1 + 1 + nb.size).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x01.toByte())
    p.put(0x98.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(0)
    p.putInt(0)
    p.put(0.toByte())
    p.put(nb.size.toByte())
    p.put(nb)
    return h + p.array()
  }
  // Bloque 2 (8.24): DirPlacesQuery Low 29 = 0xFFFF001D en el cable
  // (wiki Message Layout: AgentData{AgentID, SessionID} +
  // QueryData{QueryID 16B, QueryText Variable 1, QueryFlags U32 LE,
  // Category S8, SimName Variable 1, QueryStart S32 LE}).
  // QueryFlags 0x07000001 = PG+Mature+Adult; Category -1 = todas;
  // QueryStart 0. Cabecera reliable (Trusted).
  fun dirPlacesQuery(agentId: String, sessionId: String, queryId: String, queryText: String): ByteArray {
    val h = headerReliable()
    val qb = try { (queryText.trim().lowercase() + " ").toByteArray(Charsets.UTF_8).take(200).toByteArray() } catch (_: Throwable) { ByteArray(0) }
    val p = ByteBuffer.allocate(4 + 32 + 16 + 1 + qb.size + 4 + 1 + 1 + 4).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x1D.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(uuidBE(queryId))
    p.put(qb.size.toByte())
    p.put(qb)
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(0x07000001) // 8.26 (punto 4): PG+Mature+Adult
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(0xFF.toByte())
    p.put(0x00.toByte())
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(0)
    return h + p.array()
  }
  // Bloque 2 (8.24): ParcelInfoRequest Low 54 = 0xFFFF0036
  // (AgentData{AgentID, SessionID} + Data{ParcelID 16B}). El sim responde
  // con ParcelInfoReply Low 55 (0xFFFF0037) con GlobalX/Y/Z.
  fun parcelInfoRequest(agentId: String, sessionId: String, parcelId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 32 + 16).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x00.toByte())
    p.put(0x36.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(uuidBE(parcelId))
    return h + p.array()
  }
  // Bloque 2 (8.24): AgentIsNowWearing Low 383 = 0xFFFF017F
  // (AgentData{AgentID, SessionID} + WearableData variable
  // {ItemID 16B, WearableType U8}). Lista COMPLETA de wearables activos:
  // para quitar una prenda se reenvía sin ella.
  fun agentIsNowWearing(agentId: String, sessionId: String, wear: List<Pair<String, Int>>): ByteArray {
    val h = headerReliable()
    val n = wear.size.coerceIn(0, 40)
    val p = ByteBuffer.allocate(4 + 32 + 1 + n * 17).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x01.toByte())
    p.put(0x7F.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(n.toByte())
    for (i in 0 until n) {
      p.put(uuidBE(wear[i].first))
      p.put(wear[i].second.coerceIn(0, 255).toByte())
    }
    return h + p.array()
  }
  // Bloque 2 (8.24): RezSingleAttachmentFromInv Low 395 = 0xFFFF018B
  // (AgentData + ObjectData{ItemID, OwnerID (=agent), AttachmentPt U8,
  // ItemFlags/GroupMask/EveryoneMask/NextOwnerMask U32 LE 0, Name/Desc
  // Variable 1 vacíos}). AttachmentPt 0 = último punto guardado (cuerpo
  // mesh, cabeza mesh, camisa mesh o HUD).
  fun rezSingleAttachment(agentId: String, sessionId: String, itemId: String, attachPt: Int = 0): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 32 + 16 + 16 + 1 + 16 + 1 + 1).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x01.toByte())
    p.put(0x8B.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    p.put(uuidBE(itemId))
    p.put(uuidBE(agentId))
    p.put(attachPt.coerceIn(0, 255).toByte())
    p.order(ByteOrder.LITTLE_ENDIAN)
    p.putInt(0)
    p.putInt(0)
    p.putInt(0)
    p.putInt(0)
    p.order(ByteOrder.BIG_ENDIAN)
    p.put(0x00.toByte())
    p.put(0x00.toByte())
    return h + p.array()
  }
  // Bloque 2 (8.24): RezMultipleAttachmentsFromInv Low 396 = 0xFFFF018C
  // (AgentData + HeaderData single {CompoundMsgID 16B, TotalObjects U8,
  // FirstDetachAll BOOL} + ObjectData variable como en RezSingle).
  // firstDetachAll = true sustituye los attachments actuales de una vez
  // (cambio de outfit completo).
  fun rezMultipleAttachments(agentId: String, sessionId: String, items: List<Pair<String, Int>>, firstDetachAll: Boolean): ByteArray {
    val h = headerReliable()
    val n = items.size.coerceIn(0, 40)
    val per = 16 + 16 + 1 + 16 + 1 + 1
    val p = ByteBuffer.allocate(4 + 32 + 16 + 1 + 1 + 1 + n * per).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x01.toByte())
    p.put(0x8C.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(sessionId))
    try {
      p.put(uuidBE(java.util.UUID.randomUUID().toString()))
    } catch (_: Throwable) { p.put(ByteArray(16)) }
    p.put(n.toByte())
    p.put(if (firstDetachAll) 0x01.toByte() else 0x00.toByte())
    p.put(n.toByte())
    for (i in 0 until n) {
      p.put(uuidBE(items[i].first))
      p.put(uuidBE(agentId))
      p.put(items[i].second.coerceIn(0, 255).toByte())
      p.order(ByteOrder.LITTLE_ENDIAN)
      p.putInt(0)
      p.putInt(0)
      p.putInt(0)
      p.putInt(0)
      p.order(ByteOrder.BIG_ENDIAN)
      p.put(0x00.toByte())
      p.put(0x00.toByte())
    }
    return h + p.array()
  }
  // Bloque 2 (8.24): DetachAttachmentIntoInv Low 397 = 0xFFFF018D
  // (ObjectData single {AgentID 16B, ItemID 16B}: SIN SessionID según el
  // Message Layout del wiki). El attachment vuelve al inventario.
  fun detachAttachment(agentId: String, itemId: String): ByteArray {
    val h = headerReliable()
    val p = ByteBuffer.allocate(4 + 32).order(ByteOrder.BIG_ENDIAN)
    p.putShort(-1)
    p.put(0x01.toByte())
    p.put(0x8D.toByte())
    p.put(uuidBE(agentId))
    p.put(uuidBE(itemId))
    return h + p.array()
  }
  fun agentUpdate(agentId: String, sessionId: String, controlFlags: Int = 0, cx: Float = 128f, cy: Float = 128f, cz: Float = 25f, far: Float = 256f, bodyYaw: Float = 0f, headYaw: Float = 0f, ax: Float = 0f, ay: Float = 1f, az: Float = 0f, lx: Float = -1f, ly: Float = 0f, lz: Float = 0f, ux: Float = 0f, uy: Float = 0f, uz: Float = 1f): ByteArray {
    // Official AgentUpdate wire order from Second Life message_template.msg.
    // Total payload is 115 bytes: LLQuaternion on the wire is 12 bytes (x,y,z);
    // w is NOT sent, the receiver rebuilds it as +sqrt(1-x^2-y^2-z^2).
    // Sending w (16 bytes per quaternion, 123 total) shifts every field after
    // BodyRotation, so the sim never sees ControlFlags and the avatar never moves.
    val p = ByteBuffer.allocate(115).order(ByteOrder.LITTLE_ENDIAN)
    p.put(0x04.toByte())
    p.put(uuidBE(agentId)); p.put(uuidBE(sessionId))
    fun putYaw(yaw: Float) {
      // Normalize to (-PI, PI] first: w is rebuilt positive, so a yaw beyond
      // 180 degrees would read back with the sign flipped.
      val y = Math.atan2(Math.sin(yaw.toDouble()), Math.cos(yaw.toDouble()))
      val half = y * 0.5
      p.putFloat(0f); p.putFloat(0f); p.putFloat(kotlin.math.sin(half).toFloat())
    }
    putYaw(bodyYaw); putYaw(headYaw)
    p.put(0x00.toByte())
    p.putFloat(cx); p.putFloat(cy); p.putFloat(cz)
    p.putFloat(ax); p.putFloat(ay); p.putFloat(az)
    p.putFloat(lx); p.putFloat(ly); p.putFloat(lz)
    p.putFloat(ux); p.putFloat(uy); p.putFloat(uz)
    p.putFloat(far); p.putInt(controlFlags); p.put(0x00.toByte())
    lastAuPayloadLen = p.array().size
    // Cabecera 0x80 (unreliable + zerocoded): el cuerpo va zerocodeado y el sim
    // solo lo decodifica si este bit está puesto. Con headerUnreliable() (0x00)
    // el sim lo parseaba como raw y el avatar nunca se movía.
    return headerUnreliableZerocoded() + zeroEncode(p.array())
  }

  suspend fun handshakeOnce(): String = withContext(Dispatchers.IO) {
    handshakeOk = false
    // 7.84: el stash del AMC es por sesión (login nuevo = entrada nueva).
    try { amcPosX = Double.NaN; amcPosY = Double.NaN; amcPosZ = Double.NaN; amcHandle = -1L; amcSeenMs = 0L } catch (_: Throwable) {}
    val s = LoginManager.Session
    if (s.agentId.isBlank() || s.sessionId.isBlank()) return@withContext "UDP FAIL sin sesion: haz LOGIN primero"
    if (s.simIp.isBlank() || s.simPort == 0 || s.circuitCode == 0) return@withContext "UDP FAIL faltan campos sim=" + s.simIp + " sim_port=" + s.simPort + " circuit_fin=" + s.circuitCode.toString().takeLast(4)
    val cfin = s.circuitCode.toString().takeLast(4)
    val dest = s.simIp + ":" + s.simPort
    try {
      val sock = ensureSessionSock()
      try {
        sock.soTimeout = 1000
        val addr = InetAddress.getByName(s.simIp)
        sessionAddr = addr
        var txN = 0
        var rxN = 0
        var acks = 0
        var gotHs = false
        var gotMv = false
        var thrHs = false
        var thrHsHex = "-"
        var gotName = "ACK-solo"
        var replied = false
        var complete = false
        var lastHex = "-"
        val det = StringBuilder()
        fun send(b: ByteArray) {
          sock.send(DatagramPacket(b, b.size, addr, s.simPort))
          txN++
        }
        fun drain(ms: Long, tag: String) {
          val end = System.currentTimeMillis() + ms
          while (System.currentTimeMillis() < end) {
            try {
              val buf = ByteArray(4096)
              val p = DatagramPacket(buf, buf.size)
              sock.receive(p)
              rxN++
              val rx = parseRx(p.data, p.length)
              if (rx == null) { det.append(tag + ":rx-malformado "); continue }
              noteRx(rx.name)
              lastHex = hexPrev(rx.raw, 16)
              acks += rx.ackRx
              if ((rx.flags and 0x40) != 0) {
                try { send(ackPacket(listOf(rx.seq))); acks++ } catch(_: Throwable) {}
              }
              det.append(tag + ":rx=" + p.length + "b tipoMsg=" + rx.name + " ackRx=" + rx.ackRx + " hex=" + lastHex + " | ")
              if (rx.msgId == 0xFFFF0094.toInt()) {
                gotHs = true; gotName = "RegionHandshake"
                try { decode(p.data, p.length)?.let { TerrainComposition.accept(it.payload) } } catch(_: Throwable) {}
              }
              if (rx.msgId == 0xFFFF00FA.toInt()) {
                gotMv = true
                // 7.84: el AMC llega aquí, durante el drain del handshake
                // y ANTES de que el loop arranque: guardar su posición y
                // su handle (si no, se pierden y la predicción arranca en
                // 128,128,25 con handle=?).
                try { decode(p.data, p.length)?.let { parseMovementCompletePayload(it.payload) } } catch(_: Throwable) {}
              }
            } catch(e: java.net.SocketTimeoutException) { break }
          }
        }
        val ucc = useCircuitCode(s.circuitCode, s.sessionId, s.agentId)
        send(ucc)
        det.append(txHex("UseCircuitCode", lastSeq(), ucc) + " | ")
        drain(3000, "e1")
        if (rxN == 0) {
          val ucc2 = useCircuitCode(s.circuitCode, s.sessionId, s.agentId)
          send(ucc2)
          det.append(txHex("UseCircuitCode-reintento", lastSeq(), ucc2) + " | ")
          drain(3000, "e2")
        }
        val cm = completeMovement(s.agentId, s.sessionId, s.circuitCode)
        send(cm)
        complete = true
        det.append(txHex("CompleteAgentMovement", lastSeq(), cm) + " | ")
        drain(15000, "hs")
        if (gotHs) {
          try {
            val hr = handshakeReply(s.agentId, s.sessionId)
            send(hr)
            replied = true
            det.append(txHex("RegionHandshakeReply", lastSeq(), hr) + " | ")
          } catch(_: Throwable) {}
          drain(3000, "post")
          try { val th = agentThrottle(s.agentId, s.sessionId, s.circuitCode); send(th); thrHs = true; thrHsHex = txHex("AgentThrottle-entrada-hs", lastSeq(), th) } catch(_: Throwable) {}
          try { det.append(thrHsHex + " preset=500 total=512000Bps | ") } catch(_: Throwable) {}
        }
        handshakeOk = gotHs
        "UDP dest=" + dest + " tx=" + txN + " rx=" + rxN + " handshake=" + (if (gotHs) "si" else "no") + " msg=" + gotName + " reply=" + (if (replied) "si" else "no") + " complete=" + (if (complete) "si" else "no") + " mv=" + (if (gotMv) "si" else "no") + " thrhs=" + (if (thrHs) "si" else "no") + " acks=" + acks + " circuit_fin=" + cfin + " hex=" + lastHex + " [" + det.toString().take(1400) + "]"
      } finally { try { sock.soTimeout = 15 } catch(_: Throwable) {} }
    } catch(e: Throwable) { "UDP dest=" + dest + " circuit_fin=" + cfin + " FAIL " + LoginManager.errText(e, "").take(400) }
  }
}
