package com.ephora.sl
import android.os.SystemClock
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
object AgentLoop {
  var job: Job? = null
  var tx = 0L
  var running = false
  var lastTick = ""
  var onTick: ((String) -> Unit)? = null
  @Volatile var controlFlags = 0
  @Volatile var runToggle = false
  // 8.26 (punto 5): toggle de vuelo (btnFly). Con FLY el sim permite subir/bajar.
  @Volatile var flyToggle = false
  @Volatile var joystickX = 0f
  @Volatile var joystickY = 0f
  @Volatile var cameraYaw = 0f
  // 7.81 C5: modelo Genshin — yaw suavizado del cuerpo (rad, (-π,π]).
  @Volatile var avatarYaw = 0f
  @Volatile var lastAvatarYawUpdateMs = 0L
  const val AVATAR_TURN_RATE = 8.38f    // 480°/s de giro máximo del cuerpo
  // 7.81 C3/C9: diagnóstico de CoarseLocationUpdate.
  @Volatile var lastCoarseMs = 0L
  var coarseDtMs = 0L
  var lastSinCoarseLogMs = 0L
  // 7.81 C5/C7: estado del modelo Genshin y del nudge.
  var seatedCached = false
  var lastSeatedCheckMs = 0L
  var nudgePending = false

  // Server-authoritative position. px/py/pz remain the smooth predicted/render
  // position between the simulator's coarse (1 m) corrections.
  @Volatile var serverPx = 128.0
  @Volatile var serverPy = 128.0
  @Volatile var serverPz = 25.0
  @Volatile var serverPositionValid = false
  private var lastReconcileLogMs = 0L
  // 7.95: testigo del coarse obsoleto en movimiento (el early-return de
  // abajo era ciego: la predicción se congelaba sin dejar marca).
  private var lastSinCoarseReconMs = 0L
  @Volatile var lastFarSent = WorldRenderConfig.START_FAR_METERS

  fun setJoystick(x: Float, y: Float) { joystickX=x.coerceIn(-1f,1f); joystickY=y.coerceIn(-1f,1f) }
  private fun joystickFlags(): Int {
    val x=joystickX; val y=joystickY; var f=0
    if (y < -0.18f) f=f or 1
    if (y > 0.18f) f=f or 2
    if (x < -0.18f) f=f or 4
    if (x > 0.18f) f=f or 8
    if (kotlin.math.abs(y)>0.82f) f=f or 0x400
    if (kotlin.math.abs(x)>0.82f) f=f or 0x800
    return f
  }
  var px = 128.0
  var py = 128.0
  var pz = 25.0
  var coarseSeen = false
  var coarseN = 0
  var posCoarseInit = false
  var posCoarseLastEmit = 0L
  var movOn = false
  // 8.25: ráfaga de 2 updates al arrancar (paridad Lumiya needFastUpdates).
  @Volatile var movBurstN = 0
  var pingTx = 0L
  var lastPingId = -1
  @Volatile var lastChatText = ""
  var lastAuHex = ""
  val ackNoShown = LinkedHashSet<Long>()
  @Volatile var loopSock: DatagramSocket? = null
  @Volatile var loopAddr: InetAddress? = null
  @Volatile var throttleLastMs = 0L
  @Volatile var throttleSentN = 0L
  @Volatile var throttleLastTag = "-"
  @Volatile var camVec = floatArrayOf(128f, 128f, 25f, 0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f)
  fun camReport(): String {
    try {
      val v = camVec
      return "centro=%.1f,%.1f,%.1f".format(v[0], v[1], v[2]) + " at=%.2f,%.2f,%.2f".format(v[3], v[4], v[5])
    } catch(_: Throwable) {
      return "camReport-error"
    }
  }
  // 7.84 B5: el avatar propio se busca PRIMERO por UUID (su local id está
  // en PrimDecoder.uuidByLocal desde el primer ObjectUpdate completo);
  // la cercanía <10 m solo queda como fallback. Antes, si la predicción
  // estaba lejos (p. ej. al entrar, 128,128,25 vs servidor 181,168,1004),
  // ownAvatar() devolvía null aunque el avatar propio estaba en escena.
  // ownLocalId cachea el local id una vez resuelto por UUID.
  private var ownLocalId = -1L
  fun ownAvatar(): PrimDecoder.Prim? {
    try {
      if (ownLocalId >= 0L) {
        for (o in objetos) if (o.id == ownLocalId && o.tipo == 47) return o
        ownLocalId = -1L
      }
      val ownUuid = try { LoginManager.Session.agentId } catch(_: Throwable) { "" }
      if (ownUuid.isNotBlank()) {
        for (o in objetos) {
          if (o.tipo != 47) continue
          val uuid = try { PrimDecoder.uuidForLocal(o.id) ?: "" } catch(_: Throwable) { "" }
          if (uuid.isNotBlank() && uuid.equals(ownUuid, ignoreCase = true)) { ownLocalId = o.id; return o }
        }
      }
      var best: PrimDecoder.Prim? = null
      var bestD = Double.MAX_VALUE
      for (o in objetos) {
        if (o.tipo != 47) continue
        val dx = o.x - px; val dy = o.y - py; val dz = o.z - pz
        val d = dx * dx + dy * dy + dz * dz
        if (d < bestD) { bestD = d; best = o }
      }
      if (best == null || bestD > 100.0) return null
      return best
    } catch (_: Throwable) { return null }
  }
  fun ownAvatarLine(): String {
    try {
      val av = ownAvatar() ?: return "AVATAR-PROPIO sin-avatar-cercano"
      val parentTxt = if (av.parentKnown) av.parentId.toString() else "?"
      val d = Math.sqrt((av.x - px) * (av.x - px) + (av.y - py) * (av.y - py) + (av.z - pz) * (av.z - pz))
      // 7.79: yaw del avatar propio en grados (de BodyRotation: av.yaw viene
      // de yawQuat del cuaternión en ObjectUpdate/terse) + altura del terreno
      // bajo sus pies (para decidir atorado vs sim que ignora el AgentUpdate:
      // si el avatar está hundido en el terreno o contra un prim, no camina).
      val yawDeg = Math.toDegrees(av.yaw.toDouble())
      val terr = try { TerrainMesh.heightAt(av.x.toInt(), av.y.toInt()) } catch(_: Throwable) { Float.NaN }
      val terrTxt = if (terr.isFinite()) "%.1f".format(terr) else "sin-dato"
      return "AVATAR-PROPIO id=" + av.id + " parent=" + parentTxt + " pos=" + "%.1f,%.1f,%.1f".format(av.x, av.y, av.z) + " yaw=" + "%.0f".format(yawDeg) + " terr=" + terrTxt + " dist=" + "%.1f".format(d) + "m"
    } catch (_: Throwable) { return "AVATAR-PROPIO error" }
  }
  fun sendThrottle(tag: String) {
    try {
      val s = LoginManager.Session
      val sk = loopSock ?: return
      val ad = loopAddr ?: return
      if (s.agentId.isBlank() || s.sessionId.isBlank() || s.simPort == 0) return
      val th = UdpCircuit.agentThrottle(s.agentId, s.sessionId, s.circuitCode)
      sk.send(DatagramPacket(th, th.size, ad, s.simPort))
      tx++
      throttleSentN++
      throttleLastMs = System.currentTimeMillis()
      throttleLastTag = tag
      onTick?.invoke(UdpCircuit.txHex("AgentThrottle", UdpCircuit.lastSeq(), th) + " tag=" + tag + " preset=500 total=512000Bps n=" + throttleSentN)
    } catch(_: Throwable) {}
  }
  fun throttleLine(): String {
    try {
      return "enviados=" + throttleSentN + " ultimo-tag=" + throttleLastTag + " edadMs=" + (System.currentTimeMillis() - throttleLastMs)
    } catch(_: Throwable) {
      return "throttleLine-error"
    }
  }
  fun sendChatNow(text: String, tag: String): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = if (ChatManager.txVariant == "C") ChatManager.buildTxC(s.agentId, s.sessionId, text) else if (ChatManager.txVariant == "B") ChatManager.buildTxB(s.agentId, s.sessionId, text) else ChatManager.buildTx(s.agentId, s.sessionId, text)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      lastChatText = text
      val v0 = ChatManager.txVariant
      try { ChatManager.noteChatSent(seq, text, b, v0) } catch(_: Throwable) {}
      try { onTick?.invoke(tag + text.take(60)) } catch(_: Throwable) {}
      try {
        val n = try { ChatManager.txNum(text) } catch(_: Throwable) { 1 }
        try { onTick?.invoke("TX-NUM " + text.take(60) + " #" + n + " seq=" + seq) } catch(_: Throwable) {}
      } catch(_: Throwable) {}
      try { onTick?.invoke(nearLine) } catch(_: Throwable) {}
      try { onTick?.invoke(UdpCircuit.txHex("ChatFromViewer", seq, b)) } catch(_: Throwable) {}
      val manual = tag.contains("REINTENTO")
      try { ChatManager.armRetry(seq) } catch(_: Throwable) {}
      try { onTick?.invoke("RETRY-ARMADO seq=" + seq + (if (manual) " manual" else if (ChatManager.AUTO_RETRY_ENABLED) " modo=auto" else " modo=manual (auto off)")) } catch(_: Throwable) {}
      if (manual) {
        try { onTick?.invoke("RETRY-DISPARADO seq=" + seq + " manual") } catch(_: Throwable) {}
      }
      try {
        CoroutineScope(Dispatchers.IO).launch {
          delay(if (v0 == "B") 8000L else 20000L)
          if (!ChatManager.isChatPending(seq)) {
            try { if (ChatManager.cancelArmed(seq)) onTick?.invoke("RETRY-CANCELADO seq=" + seq + " (llego ack)") } catch(_: Throwable) {}
            return@launch
          }
          try { onTick?.invoke("CHAT-ACK-" + v0 + " seq=" + seq + " no (sin ack ni eco: si no lo ves en el oficial, pulsa REINTENTAR)") } catch(_: Throwable) {}
          try { ackNoShown.add(seq); while (ackNoShown.size > 20) { val k = ackNoShown.first(); ackNoShown.remove(k) } } catch(_: Throwable) {}
          if (!ChatManager.shouldAutoRetry(seq)) return@launch
          try { ChatManager.markAutoRetried(seq) } catch(_: Throwable) {}
          try { ChatManager.cancelArmed(seq) } catch(_: Throwable) {}
          try { onTick?.invoke("RETRY-DISPARADO seq=" + seq) } catch(_: Throwable) {}
          try {
            val s2 = loopSock
            val a2 = loopAddr
            val port = LoginManager.Session.simPort
            if (s2 != null && a2 != null && port != 0) {
              s2.send(DatagramPacket(b, b.size, a2, port))
              tx++
              try { ChatManager.noteChatResent(seq) } catch(_: Throwable) {}
              try { onTick?.invoke("CHAT-TX-REINTENTO-ACK-" + v0 + " seq=" + seq + " " + text.take(60)) } catch(_:Throwable) {}
            } else {
              try { onTick?.invoke("CHAT-TX-REINTENTO-ACK-ERROR seq=" + seq + " socket-nulo") } catch(_: Throwable) {}
            }
          } catch(_: Throwable) {}
        }
      } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  fun sendChat(text: String): Boolean {
    return sendChatNow(text, "CHAT-TX ")
  }
  fun sendExp(text: String, variant: String): Boolean {
    return try { ChatManager.txVariant = variant; sendChatNow(text, "CHAT-TX-EXP-" + variant + " ") } catch(_: Throwable) { false }
  }
  var lastImText = ""
  fun sendIm(text: String): Boolean {
    return sendImInner(text, false)
  }
  fun resendIm(): Boolean {
    return resendSameSeq()
  }
  fun sendImInner(text: String, manual: Boolean): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val to = ChatManager.imReplyUuid
      if (to.isBlank()) return false
      val from = ChatManager.ownDisplayName()
      if (from.isBlank()) return false
      val b = ChatManager.buildIm(s.agentId, s.sessionId, to, from, text)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      lastImText = text
      try { ChatManager.noteChatSent(seq, text, b, "IM") } catch(_: Throwable) {}
      try { onTick?.invoke(if (manual) "IM-TX-REINTENTO " + text.take(120) else "IM-TX " + text.take(120)) } catch(_: Throwable) {}
      try {
        val n = try { ChatManager.txNum("IM:" + text) } catch(_: Throwable) { 1 }
        try { onTick?.invoke("IM-TX " + text.take(120) + " #" + n + " seq=" + seq) } catch(_: Throwable) {}
      } catch(_: Throwable) {}
      try { onTick?.invoke(UdpCircuit.txHex("ImprovedInstantMessage", seq, b)) } catch(_: Throwable) {}
      try { ChatManager.armRetry(seq) } catch(_: Throwable) {}
      try { onTick?.invoke("RETRY-ARMADO seq=" + seq + (if (manual) " manual" else if (ChatManager.AUTO_RETRY_ENABLED) " modo=auto" else " modo=manual (auto off)")) } catch(_: Throwable) {}
      if (manual) {
        try { onTick?.invoke("RETRY-DISPARADO seq=" + seq + " manual") } catch(_: Throwable) {}
      }
      try {
        CoroutineScope(Dispatchers.IO).launch {
          delay(8000L)
          if (!ChatManager.isChatPending(seq)) {
            try { if (ChatManager.cancelArmed(seq)) onTick?.invoke("RETRY-CANCELADO seq=" + seq + " (llego ack)") } catch(_: Throwable) {}
            return@launch
          }
          try { onTick?.invoke("CHAT-ACK-IM seq=" + seq + " no (sin ack ni eco: si no lo ves en el oficial, pulsa REINTENTAR)") } catch(_: Throwable) {}
          try { ackNoShown.add(seq); while (ackNoShown.size > 20) { val k = ackNoShown.first(); ackNoShown.remove(k) } } catch(_: Throwable) {}
          if (!ChatManager.shouldAutoRetry(seq)) return@launch
          try { ChatManager.markAutoRetried(seq) } catch(_: Throwable) {}
          try { ChatManager.cancelArmed(seq) } catch(_: Throwable) {}
          try { onTick?.invoke("RETRY-DISPARADO seq=" + seq) } catch(_: Throwable) {}
          try {
            val s2 = loopSock
            val a2 = loopAddr
            val port = LoginManager.Session.simPort
            if (s2 != null && a2 != null && port != 0) {
              s2.send(DatagramPacket(b, b.size, a2, port))
              tx++
              try { ChatManager.noteChatResent(seq) } catch(_: Throwable) {}
              try { onTick?.invoke("CHAT-TX-REINTENTO-ACK-IM seq=" + seq + " " + text.take(60)) } catch(_:Throwable) {}
            } else {
              try { onTick?.invoke("CHAT-TX-REINTENTO-ACK-ERROR seq=" + seq + " socket-nulo") } catch(_: Throwable) {}
            }
          } catch(_: Throwable) {}
        }
      } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  fun sendChatAB(text: String, variant: String): Boolean {
    return try { ChatManager.txVariant = variant; sendChatNow(text, "CHAT-TX-" + variant + " ") } catch(_: Throwable) { false }
  }
  fun sendNameReq(): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock
      if (sk == null) {
        try { onTick?.invoke("NAME-REQ-ERROR socket-nulo") } catch(_: Throwable) {}
        return false
      }
      val ad = loopAddr
      if (ad == null) {
        try { onTick?.invoke("NAME-REQ-ERROR socket-nulo") } catch(_: Throwable) {}
        return false
      }
      val ids = s.buddies.toList()
      if (ids.isEmpty()) {
        try { onTick?.invoke("NAME-REQ-ERROR sin-buddies") } catch(_: Throwable) {}
        return false
      }
      val b = ChatManager.buildNameReq(ids)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("NAME-REQ n=" + ids.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  val imgReqSent = LinkedHashSet<String>()
  var imgRxCount = 0L
  var imgRawLogN = 0L
  // 7.93: los PacketAck son ~80% del tráfico RX (un onTick por paquete =
  // un dispatch al hilo UI + copia de 12 KB por línea). Solo se loguea
  // 1 de cada 100; el procesado (onPacketAck/retry) sigue intacto.
  var ackRawLogN = 0L
  var rxDescartados = 0L
  val rxDescPorId = LinkedHashMap<String,Long>()
  val imgReqTime = LinkedHashMap<String,Long>()
  // Primera vez que un asset hizo falta sin estar cubierto por HTTP; el
  // rescate UDP solo actúa pasados 10 s sin llegada por HTTP.
  val imgNeedTime = LinkedHashMap<String,Long>()
  val imgReqTry = LinkedHashMap<String,Int>()
  val imgDataOk = LinkedHashSet<String>()
  val imgSeen = LinkedHashSet<String>()
  val imgNoDb = LinkedHashSet<String>()
  // 7.84 A5: texturas forbidden ya anunciadas por UDP (una línea por
  // textura y sesión, para no inundar el reporte).
  val imgForbLogged = LinkedHashSet<String>()
  // 7.85 P5: el chequeo del bake NO es de una sola vez. En sesión
  // reanudada el loop sigue corriendo (el servicio lo mantiene) y
  // AgentLoop.start() no se vuelve a llamar, así que el trigger de
  // 10 s de la 7.84 (bakeChecked, una sola vez por arranque) ya estaba
  // consumido y la petición no dejaba rastro en el reporte. Ahora el
  // chequeo se repite cada 60 s mientras no haya llegado la appearance
  // propia, y se rearma en cada AgentMovementComplete (entrada a región
  // o reentrada tras TP). bakeArmedAtMs marca desde cuándo vale la
  // appearance recibida (la de la región anterior no cuenta).
  @Volatile var bakeLastCheckMs = 0L
  @Volatile var bakeArmedAtMs = 0L
  @Volatile var bakeSkipLogged = false
  // 8.14: throttle del refresco de COF por AgentWearablesUpdate.
  @Volatile var lastWearablesCofMs = 0L
  // 7.85 P8: resultado de la última alimentación de la vía de fondo de
  // texturas (va en la línea TEX-PLAN).
  @Volatile var lastBgAdded = 0
  // 7.95: rachas de fps bajo/alto para la escala adaptativa (3 ticks
  // seguidos antes de cambiar: sin oscilación).
  @Volatile var adaptLowN = 0
  @Volatile var adaptHighN = 0
  // 7.95: escala adaptativa del radio visible. Se llama una vez por
  // segundo: con fps hundido (<10) tres ticks seguidos baja un peldaño
  // (1.0 -> 0.65 -> 0.45) y con fps de sobra (>=25) lo sube. Emite
  // FPS-ADAPT solo al cambiar. No lanza nunca.
  fun applyAdaptiveScale() {
    try {
      val fpsA = try { WorldRenderConfig.lastFps } catch(_: Throwable) { 0 }
      if (fpsA in 1..9) adaptLowN = adaptLowN + 1 else adaptLowN = 0
      if (fpsA >= 25) adaptHighN = adaptHighN + 1 else adaptHighN = 0
      if (adaptLowN >= 3) adaptLowN = 3
      if (adaptHighN >= 3) adaptHighN = 3
    } catch(_: Throwable) {}
    try {
      val escA = try { WorldRenderConfig.adaptiveScale } catch(_: Throwable) { 1f }
      if (adaptLowN >= 3 && escA > 0.45f) {
        adaptLowN = 0
        val nuevaA = if (escA > 0.65f) 0.65f else 0.45f
        try { WorldRenderConfig.adaptiveScale = nuevaA } catch(_: Throwable) {}
        try { onTick?.invoke("FPS-ADAPT escala=" + nuevaA + " fps=" + try { WorldRenderConfig.lastFps } catch(_: Throwable) { 0 }) } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
    try {
      val escB = try { WorldRenderConfig.adaptiveScale } catch(_: Throwable) { 1f }
      if (adaptHighN >= 3 && escB < 1f) {
        adaptHighN = 0
        val nuevaB = if (escB < 0.65f) 0.65f else 1f
        try { WorldRenderConfig.adaptiveScale = nuevaB } catch(_: Throwable) {}
        try { onTick?.invoke("FPS-ADAPT escala=" + nuevaB + " fps=" + try { WorldRenderConfig.lastFps } catch(_: Throwable) { 0 }) } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }
  fun imgLista(u: String): Boolean {
    // A reassembled J2C stream is not yet renderable. Only a decoded Bitmap
    // is a usable asset, so never stop retries merely because UDP assembly finished.
    try { if (ImageAssets.has(u)) return true } catch (_: Throwable) {}
    return false
  }
  fun notaImgAsm(asm: String) {
    try { if (asm.startsWith("TEX-UDP-ENSAMBLADA")) imgDataOk.add(asm.substringAfter("id=").take(8).lowercase()) } catch (_: Throwable) {}
    try { onTick?.invoke(asm) } catch (_: Throwable) {}
  }
  fun terrenoPend(): String {
    try {
      val ids = TerrainComposition.textureIds().take(4)
      if (ids.isEmpty()) return "TERRAIN-PEND sin-ids"
      val parts = ids.map { u -> u.take(8) + "=" + (if (ImageAssets.has(u)) "bitmap" else if (imgDataOk.contains(u.take(8))) "ensamblada" else if (imgNoDb.contains(u.take(8))) "no-existe" else if (imgReqSent.contains(u)) "pedida-r" + (imgReqTry[u] ?: 1) else "nada") }
      return "TERRAIN-PEND base=" + TerrainComposition.baseTexture().take(8) + " " + parts.joinToString(" ")
    } catch (_: Throwable) { return "TERRAIN-PEND error" }
  }
  val imgHexDone = LinkedHashSet<String>()
  var loopT0 = 0L
  @Volatile var destLine = "IMAGE-DEST pendiente"
  // 7.83: handle de la región del último AgentMovementComplete (Low 250):
  // Data.Position (12 B) en offset 32, LookAt (12 B) en 44, RegionHandle
  // U64 en offset 56, Timestamp U32 en 64 (message_template.msg v2.0).
  // -1 = aún no recibido (sin entrada a la región).
  @Volatile var regionHandle = -1L
  // 7.83 C16: última línea TEX-PLAN del kick de 1 s (va al reporte).
  @Volatile var lastTexPlanLine = "TEX-PLAN sin-kick-aun"
  fun regionLine(): String {
    val name = try { TerrainComposition.regionName } catch(_: Throwable) { "" }
    val handle = try { regionHandle } catch(_: Throwable) { -1L }
    return "region=" + (if (name.isNotEmpty()) name else "?") +
      " handle=" + (if (handle >= 0L) "0x" + handle.toString(16).uppercase().padStart(16, '0') else "?")
  }
  // 7.83 C16: necesidad de texturas unificada con tiers. Tier 0 =
  // terreno + appearance propia (siempre primero); tier 1 = geometría
  // dibujada en el último frame (snapshot fresco) o entrante si el
  // snapshot es viejo; tier 2 = entrante (solo cuando hay snapshot).
  // (pública porque textureNeeds() la expone en su firma).
  data class TexNeed(val id: String, val tier: Int)
  fun textureNeeds(): List<TexNeed> {
    return try {
      val out = ArrayList<TexNeed>()
      val seen = HashSet<String>()
      fun add(id: String, tier: Int) {
        val key = id.lowercase()
        if (key.isEmpty() || key == "00000000-0000-0000-0000-000000000000") return
        if (!seen.add(key)) return
        out.add(TexNeed(key, tier))
      }
      try { for (id in TerrainComposition.textureIds()) add(id, 0) } catch(_: Throwable) {}
      try { for (id in AvatarAppearanceState.textures()) add(id, 0) } catch(_: Throwable) {}
      val drawnFresh = try { SlWorldRenderer.drawnTexFresh() } catch(_: Throwable) { false }
      if (drawnFresh) {
        try { for (id in SlWorldRenderer.lastDrawnTexIds) add(id, 1) } catch(_: Throwable) {}
      }
      val incoming = try { PrimDecoder.texList(px, py, pz, WorldRenderConfig.TEXTURE_IDS_WINDOW) } catch(_: Throwable) { emptyList<String>() }
      val incomingTier = if (drawnFresh) 2 else 1
      try { for (id in incoming) add(id, incomingTier) } catch(_: Throwable) {}
      out
    } catch(_: Throwable) { emptyList() }
  }
  fun sendImageReqBody(src: String = "tick"): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      if (s.agentId.isBlank() || s.sessionId.isBlank() || s.simPort == 0) return false

      val now = System.currentTimeMillis()
      // 7.83 C16: tiers terreno/appearance -> dibujadas -> entrantes;
      // dentro de cada tier, las forbidden (403 agotado) primero, porque
      // son las que solo el UDP puede rescatar. Orden estable.
      val needs = try { textureNeeds() } catch(_: Throwable) { emptyList<TexNeed>() }
      val orderedIds = try {
        needs.sortedWith(compareBy<TexNeed>({ it.tier }, { if (TexFetch.isForbidden(it.id)) 0 else 1 })).map { it.id }
      } catch(_: Throwable) { needs.map { it.id } }

      var active = 0
      for (u in imgReqSent) {
        if (ImageAssets.has(u)) continue
        if (ImageAssets.hasPending(u) || now - (imgReqTime[u] ?: now) < 20_000L) active++
      }
      val udpBudget = WorldRenderConfig.UDP_TEXTURE_ACTIVE
      if (active >= udpBudget) return false

      var sent = 0
      for (u in orderedIds) {
        if (sent >= udpBudget - active) break
        try { java.util.UUID.fromString(u) } catch (_: Throwable) { continue }
        if (ImageAssets.has(u)) { imgNeedTime.remove(u); continue }
        // 7.84 A6: el sim ya dijo que esta imagen no existe (Low 86): no
        // gastar UDP ni HTTP en ella (TexFetch también la ignora).
        if (TexFetch.isNotInDb(u)) continue
        // 7.84 A5: una textura forbidden solo la puede rescatar el UDP
        // (HTTP ya agotó sus reintentos): saltarse el gate HTTP-first y
        // el de 10 s. El gate de 15 s y el tope de 10 intentos se mantienen.
        val isForb = TexFetch.isForbidden(u)
        if (isForb) {
          val id8Forb = u.take(8)
          if (imgForbLogged.add(id8Forb)) { try { onTick?.invoke("IMAGE-REQ-UDP-FORB id8=" + id8Forb) } catch(_: Throwable) {} }
        }
        // HTTP-first: si HTTP ya la tiene en cola o en vuelo, no gastar UDP.
        // UDP solo como rescate cuando el asset lleva >10 s sin llegar por HTTP.
        if (!isForb && TexFetch.isQueuedOrInFlight(u)) continue
        val firstNeed = imgNeedTime.getOrPut(u) { now }
        if (!isForb && now - firstNeed < 10_000L) continue

        val last = imgReqTime[u] ?: 0L
        val known = imgReqSent.contains(u)
        if (known && now - last < 15_000L) continue
        if (known && ImageAssets.hasPending(u)) continue
        val tries = imgReqTry[u] ?: 0
        if (known && tries >= 10) {
          // El sim no envía esta imagen (RequestImage sin respuesta tras 10
          // intentos, ~2.5 min). Seguir pidiéndola cada 15 s para siempre solo
          // gasta batería y ancho de banda; la recuperación es por HTTP con
          // una seed válida o con un login nuevo.
          if (tries == 10) { try { onTick?.invoke("IMAGE-UDP-ABANDONO id8=" + u.take(8) + " intentos=10") } catch(_: Throwable) {} }
          imgReqTry[u] = tries + 1
          continue
        }

        val b = UdpCircuit.requestImage(s.agentId, s.sessionId, u)
        try { sk.send(DatagramPacket(b, b.size, ad, s.simPort)) } catch (_: Throwable) { continue }

        tx++
        imgReqSent.add(u)
        imgReqTime[u] = now
        imgReqTry[u] = (imgReqTry[u] ?: 0) + 1
        sent++

        try {
          onTick?.invoke(
            "IMAGE-UDP-REQ id8=" + u.take(8) +
              " intento=" + imgReqTry[u] +
              " active=" + (active + sent) +
              " seq=" + UdpCircuit.lastSeq() +
              " src=" + src
          )
        } catch (_: Throwable) {}
      }
      sent > 0
    } catch (_: Throwable) { false }
  }
  /** Re-request specific missing ImagePacket blocks instead of restarting the whole image. */
  /** Lumiya-compatible recovery: restart stalled texture transfers from Packet=0. */
  fun retryMissingImagePackets(src: String = "missing"): Int {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return 0
      val ad = loopAddr ?: return 0
      if (s.agentId.isBlank() || s.sessionId.isBlank() || s.simPort == 0) return 0
      val stalled = ImageAssets.missingRequests(2)
      var sent = 0
      for ((u, _) in stalled) {
        try {
          val b = UdpCircuit.requestImagePacket(s.agentId, s.sessionId, u, 0)
          sk.send(DatagramPacket(b, b.size, ad, s.simPort))
          tx++
          sent++
          onTick?.invoke("IMAGE-UDP-RESTART id8=" + u.take(8) + " packet=0 src=" + src)
        } catch (_: Throwable) {}
      }
      sent
    } catch(_: Throwable) { 0 }
  }

  fun sendImageReq(): Boolean {
    return try { sendImageReqBody("ui") } catch(_: Throwable) { false }
  }
  fun sendTeleportHome(): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.teleportHome(s.agentId, s.sessionId)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("TP-TX home bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  fun sendTeleportHandle(gx: Long, gy: Long, lx: Float, ly: Float, lz: Float): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val handle = (gx shl 32) or (gy and 0xFFFFFFFFL)
      val b = UdpCircuit.teleportLocation(s.agentId, s.sessionId, handle, lx, ly, lz)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("TP-TX handle=" + handle + " pos=" + lx + "," + ly + "," + lz + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 1 (8.23): Teleport a un landmark (TeleportLandmarkRequest Low 65).
  fun sendTeleportLandmark(landmarkId: String): Boolean {
    return try {
      if (landmarkId.isBlank()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.teleportLandmark(s.agentId, s.sessionId, landmarkId)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("TP-TX landmark=" + landmarkId.take(8) + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 1 (8.23): búsqueda de regiones (MapNameRequest Low 408).
  fun sendMapNameRequest(query: String): Boolean {
    return try {
      val q = query.trim()
      if (q.isEmpty()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.mapNameRequest(s.agentId, s.sessionId, q)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("MAP-TX name=" + q.take(40) + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): búsqueda de sitios/clubs (DirPlacesQuery Low 29).
  fun sendDirPlacesQuery(query: String): Boolean {
    return try {
      val q = query.trim()
      if (q.isEmpty()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val qid = try { java.util.UUID.randomUUID().toString() } catch (_: Throwable) { "00000000-0000-0000-0000-000000000000" }
      val b = UdpCircuit.dirPlacesQuery(s.agentId, s.sessionId, qid, q)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("PLACES-TX q=" + q.take(40) + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): datos de una parcela (ParcelInfoRequest Low 54).
  fun sendParcelInfoRequest(parcelId: String): Boolean {
    return try {
      if (parcelId.isBlank()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.parcelInfoRequest(s.agentId, s.sessionId, parcelId)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("PARCEL-TX id=" + parcelId.take(8) + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): vestir ropa clásica (AgentIsNowWearing Low 383, lista completa).
  fun sendAgentIsNowWearing(wear: List<Pair<String, Int>>): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.agentIsNowWearing(s.agentId, s.sessionId, wear)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("WEAR-TX n=" + wear.size + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): poner un attachment/HUD (RezSingleAttachmentFromInv Low 395).
  fun sendRezSingleAttachment(itemId: String, attachPt: Int = 0): Boolean {
    return try {
      if (itemId.isBlank()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.rezSingleAttachment(s.agentId, s.sessionId, itemId, attachPt)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("REZ-TX item=" + itemId.take(8) + " pt=" + attachPt + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): poner varios attachments de una vez (RezMultiple Low 396).
  fun sendRezMultipleAttachments(items: List<Pair<String, Int>>, firstDetachAll: Boolean): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.rezMultipleAttachments(s.agentId, s.sessionId, items, firstDetachAll)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("REZMULTI-TX n=" + items.size + " detachAll=" + (if (firstDetachAll) "si" else "no") + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  // Bloque 2 (8.24): quitar un attachment al inventario (DetachAttachmentIntoInv Low 397).
  fun sendDetachAttachment(itemId: String): Boolean {
    return try {
      if (itemId.isBlank()) return false
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val b = UdpCircuit.detachAttachment(s.agentId, itemId)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("DETACH-TX item=" + itemId.take(8) + " bytes=" + b.size + " seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  var imTypingLast = 0L
  fun sendImTyping(start: Boolean): Boolean {
    return try {
      val to = ChatManager.imReplyUuid
      if (to.isBlank()) return false
      val now = System.currentTimeMillis()
      if (start && now - imTypingLast < 10000L) return true
      imTypingLast = now
      val s = LoginManager.Session
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val from = ChatManager.ownDisplayName()
      if (from.isBlank()) return false
      val b = ChatManager.buildIm(s.agentId, s.sessionId, to, from, "", if (start) 41 else 42)
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      true
    } catch(_: Throwable) { false }
  }
  fun sendRetrieve(): Boolean {
    return try {
      val s = LoginManager.Session
      val sk = loopSock
      if (sk == null) {
        try { onTick?.invoke("IM-OFF-DRAIN-ERROR socket-nulo") } catch(_: Throwable) {}
        return false
      }
      val ad = loopAddr
      if (ad == null) {
        try { onTick?.invoke("IM-OFF-DRAIN-ERROR socket-nulo") } catch(_: Throwable) {}
        return false
      }
      if (s.agentId.isBlank() || s.sessionId.isBlank()) {
        try { onTick?.invoke("IM-OFF-DRAIN-ERROR sin-sesion") } catch(_: Throwable) {}
        return false
      }
      val b = ChatManager.buildRetrieve(s.agentId, s.sessionId)
      val seq = try { ByteBuffer.wrap(b, 1, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) { UdpCircuit.lastSeq() }
      sk.send(DatagramPacket(b, b.size, ad, s.simPort))
      tx++
      try { onTick?.invoke("IM-OFF-DRAIN seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  var nearN = 0
  var nearMin = -1.0
  var nearLine = "NEAR-ESTADO sin-datos"
  var nearPos = ArrayList<Triple<Double,Double,Double>>()
  var nearLastEmit = 0L
  @Volatile var objetos: List<PrimDecoder.Prim> = emptyList()
  var primLastPub = 0L
  fun parseCoarse(payload: ByteArray) {
    try {
      if (payload.size < 1) return
      val n = payload[0].toInt() and 0xFF
      if (n <= 0 || n > 64) return
      if (payload.size < 1 + n * 3 + 4 + 1) return
      // 7.81 C3: marca de tiempo de la muestra coarse (para C2 y COARSE-RATE).
      try {
        val nowC = System.currentTimeMillis()
        coarseDtMs = if (lastCoarseMs > 0L) nowC - lastCoarseMs else 0L
        lastCoarseMs = nowC
      } catch(_: Throwable) {}
      var best = Double.MAX_VALUE
      var o = 1
      val pts = ArrayList<Triple<Double,Double,Double>>(n)
      repeat(n) {
        val x = (payload[o].toInt() and 0xFF).toDouble()
        val y = (payload[o + 1].toInt() and 0xFF).toDouble()
        val z = (payload[o + 2].toInt() and 0xFF).toDouble() * 4.0
        o += 3
        pts.add(Triple(x, y, z))
        val dx = x - px
        val dy = y - py
        val dz = z - pz
        val d = Math.sqrt(dx * dx + dy * dy + dz * dz)
        if (d < best) best = d
      }
      nearN = n
      nearMin = best
      nearPos = pts
      nearLine = "NEAR-ESTADO n=" + n + " min=" + best.toInt() + "m"
      try {
        val youOff = 1 + n * 3
        if (payload.size >= youOff + 4) {
          val ibb = ByteBuffer.wrap(payload, youOff, 4).order(ByteOrder.LITTLE_ENDIAN)
          val you = ibb.short.toInt()
          val prey = ibb.short.toInt()
          if (you >= 0 && you < pts.size) {
            val me = pts[you]
            val ox = serverPx
            val oy = serverPy
            val oz = serverPz
            serverPx = me.first
            serverPy = me.second
            serverPz = me.third
            serverPositionValid = true
            val moved = Math.sqrt((serverPx - ox) * (serverPx - ox) + (serverPy - oy) * (serverPy - oy) + (serverPz - oz) * (serverPz - oz))
            val now2 = System.currentTimeMillis()
            if (!posCoarseInit || moved > 2.0 || now2 - posCoarseLastEmit > 60000L) {
              posCoarseInit = true
              posCoarseLastEmit = now2
              try { onTick?.invoke("POS-COARSE you=" + you + " prey=" + prey + " server=" + "%.1f,%.1f,%.1f".format(serverPx,serverPy,serverPz) + " predicted=" + posStr()) } catch(_: Throwable) {}
            }
          }
        }
      } catch(_: Throwable) {}
      val now = System.currentTimeMillis()
      if (now - nearLastEmit >= 10000L) {
        nearLastEmit = now
        try { onTick?.invoke(nearLine) } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }
  fun resendSameSeq(): Boolean {
    return try {
      val sk = loopSock ?: return false
      val ad = loopAddr ?: return false
      val port = LoginManager.Session.simPort
      if (port == 0) return false
      val seq = try { ChatManager.pendingBytes.keys.maxOrNull() } catch(_: Throwable) { null }
      if (seq == null) {
        try { onTick?.invoke("RETRY-MANUAL-ERROR sin-pendiente") } catch(_: Throwable) {}
        return false
      }
      val b = try { ChatManager.pendingBytes[seq] } catch(_: Throwable) { null }
      if (b == null) {
        try { onTick?.invoke("RETRY-MANUAL-ERROR sin-pendiente") } catch(_: Throwable) {}
        return false
      }
      sk.send(DatagramPacket(b, b.size, ad, port))
      tx++
      try { ChatManager.noteChatResent(seq) } catch(_: Throwable) {}
      try { onTick?.invoke("RETRY-MANUAL-MISMOSEQ seq=" + seq) } catch(_: Throwable) {}
      true
    } catch(_: Throwable) { false }
  }
  fun resendChat(): Boolean {
    return resendSameSeq()
  }
  var movFlags = 0
  var lastReqMultT = 0L

  private fun hasActiveMovement(flags: Int): Boolean = (flags and 0x3F) != 0 // 8.26: incluye UP (0x10/0x20): en vuelo subir/bajar es moverse

  private fun wrapPi(a: Double): Double = Math.atan2(Math.sin(a), Math.cos(a))

  // 7.81 C5: flags reconstruidos en espacio del avatar (el sim interpreta
  // AT_POS respecto a BodyRotation, no respecto a la cámara).
  private fun avatarSpaceFlags(dirX: Double, dirY: Double, mag: Double): Int {
    val af = kotlin.math.cos(avatarYaw.toDouble())
    val as_ = kotlin.math.sin(avatarYaw.toDouble())
    val fwd = dirX * af + dirY * as_
    val rgt = dirX * as_ - dirY * af
    var fAv = 0
    if (fwd > 0.18) fAv = fAv or 0x1
    else if (fwd < -0.18) fAv = fAv or 0x2
    if (rgt > 0.18) fAv = fAv or 0x8
    else if (rgt < -0.18) fAv = fAv or 0x4
    if (mag > 0.82 || runToggle) fAv = fAv or 0x400 or 0x800
    // 8.25: preservar bits de subida/vuelo del botón (UP/Fly), no solo salto.
    fAv = fAv or (controlFlags and 0x2030)
    // 8.26 (punto 5): en vuelo, joystick abajo a fondo = DESCENDER (UP_NEG)
    // en vez de ir atrás; btnJump (0x10) = subir. Sin vuelo no cambia nada.
    if (flyToggle) {
      try {
        if (joystickY > 0.82f) fAv = (fAv and 0x02.inv()) or 0x20
      } catch (_: Throwable) {}
    }
    return fAv
  }

  // 7.81 C7: bits nudge del visor oficial (AGENT_CONTROL_NUDGE_*).
  private fun nudgeBits(fMove: Int): Int {
    var n = 0
    if ((fMove and 0x1) != 0) n = n or 0x80000
    if ((fMove and 0x2) != 0) n = n or 0x100000
    if ((fMove and 0x4) != 0) n = n or 0x200000
    if ((fMove and 0x8) != 0) n = n or 0x400000
    return n
  }

  // 7.81 C3: tasa de llegada del CoarseLocationUpdate (no documentada: se mide).
  fun coarseRateLine(): String {
    try {
      val ago = if (lastCoarseMs > 0L) System.currentTimeMillis() - lastCoarseMs else -1L
      return "COARSE-RATE n=" + coarseN + " dtMs=" + coarseDtMs + " ultimo-hace=" + ago + "ms"
    } catch(_: Throwable) { return "COARSE-RATE error" }
  }

  private fun reconcilePredicted(dt: Double) {
    try {
      if (!serverPositionValid) return
      val ex = serverPx - px
      val ey = serverPy - py
      val ez = serverPz - pz
      val errXY = Math.sqrt(ex * ex + ey * ey)
      val err = Math.sqrt(ex * ex + ey * ey + ez * ez)
      if (!err.isFinite()) return
      val moving = hasActiveMovement(lastMovementFlags)
      val now = System.currentTimeMillis()

      // 7.81 C2: con una muestra coarse vieja (>2 s) no se tira en
      // movimiento: la posición del servidor está obsoleta.
      // 7.95: pero se deja marca (antes ni POS-RECON salía y la
      // predicción parecía congelada sin explicación).
      if (moving && lastCoarseMs > 0L && now - lastCoarseMs > 2000L) {
        if (now - lastSinCoarseReconMs > 30000L) {
          lastSinCoarseReconMs = now
          try { onTick?.invoke("POS-SIN-COARSE hace=" + (now - lastCoarseMs) + "ms pred=" + posStr()) } catch(_: Throwable) {}
        }
        return
      }

      // CoarseLocationUpdate is deliberately low precision. Never snap the
      // rendered/camera position while the user is actively walking: a coarse
      // correction arriving late is exactly the rubber-band/latigazo symptom.
      if (err > 8.0) {
        if (moving) {
          val pull = (1.0 - Math.exp(-0.55 * dt)).coerceIn(0.0, 0.08)
          px += ex * pull
          py += ey * pull
        } else {
          // When stationary, a large discrepancy is a real server correction
          // (teleport/collision/region transition), so snap once and recover.
          px = serverPx
          py = serverPy
          pz = serverPz
        }
        return
      }

      // 7.81 C2: ganancia suave en movimiento (0.5, τ=2 s) y solo XY: la z
      // coarse tiene pasos de 4 m y no debe tirar de la cámara.
      val gain = if (moving) 0.5 else 5.0
      val alpha = (1.0 - Math.exp(-gain * dt)).coerceIn(0.0, 1.0)
      px += ex * alpha
      py += ey * alpha
      if (!moving) pz += ez * alpha
      // 7.94: la z predicha se CONGELABA caminando (línea de arriba) y la
      // cámara se quedaba mirando a los pies al subir/bajar. Easing lento
      // (τ≈3 s) hacia el coarse, con puerta anti-basura |ez|<=12 m: el
      // coarse a veces trae z=0 y eso hundiría la cámara bajo el mundo.
      val alphaZ = (1.0 - Math.exp(-0.3 * dt)).coerceIn(0.0, 1.0)
      if (moving && ez.isFinite() && kotlin.math.abs(ez) <= 12.0) pz += ez * alphaZ

      val errLog = if (moving) errXY else err
      if (errLog > 1.5 && now - lastReconcileLogMs > 5000L) {
        lastReconcileLogMs = now
        try {
          onTick?.invoke(
            "POS-RECON err=" + "%.2f".format(errLog) +
              " ez=" + "%.2f".format(ez) +
              " server=" + "%.1f,%.1f,%.1f".format(serverPx,serverPy,serverPz) +
              " predicted=" + posStr()
          )
        } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }

  var lastMovementFlags = 0
  var sx = 0.0
  var sy = 0.0
  var sz = 0.0
  fun posStr(): String = "%.1f,%.1f,%.1f".format(px, py, pz)
  fun descTop(): String {
    try {
      val top = rxDescPorId.entries.sortedByDescending { it.value }.take(8)
      if (top.isEmpty()) return "RX-DESC-TOP vacio"
      return "RX-DESC-TOP " + top.joinToString(" ") { e -> e.key + "=" + e.value }
    } catch(_: Throwable) { return "RX-DESC-TOP error" }
  }
  fun imgPendiente(): String {
    try {
      // 7.83 C16: el mismo orden de necesidad que los kicks y el rescate.
      val uuids = try { textureNeeds().map { it.id } } catch(_: Throwable) { emptyList<String>() }
      var pedidas = 0
      var ok = 0
      var vistas = 0
      for (u in uuids) {
        try { if (imgReqSent.contains(u)) pedidas++ } catch(_: Throwable) {}
        try { if (imgLista(u)) ok++ } catch(_: Throwable) {}
        try { if (imgSeen.contains(u.take(8))) vistas++ } catch(_: Throwable) {}
      }
      return "IMAGE-REQ-PEND total=" + uuids.size + " pedidas=" + pedidas + " ok=" + ok + " vistas=" + vistas + " pendiente=" + (uuids.size - pedidas)
    } catch(_: Throwable) { return "IMAGE-REQ-PEND error" }
  }
  private var lastHttpTexKick = 0L
  // 7.93: resumen persistente del bake (una línea por tick de 10 s,
  // para no depender de las BAKE- puntuales que el anillo evicta).
  // 7.94: muestra de texturas condenadas por 403 (TEX-FORB8). Solo emite
  // si hay alguna: es la prueba para saber si las baked del avatar están
  // entre las condenadas (reporte 7.93: forb=60, drawnMiss=32).
  private fun emitForbiddenSample() {
    val s = try { TexFetch.forbiddenSample() } catch(_: Throwable) { "" }
    if (s.isEmpty()) return
    try { onTick?.invoke("TEX-FORB8 " + s) } catch(_: Throwable) {}
  }
  // 7.94: último .anim que no parseó (AnimAssetFetcher vacía la casilla al
  // leer, así que cada fallo deja como mucho una línea en el reporte).
  private fun emitParseFail() {
    val s = try { AnimAssetFetcher.parseFailLine() } catch(_: Throwable) { "" }
    if (s.isEmpty()) return
    try { onTick?.invoke(s) } catch(_: Throwable) {}
  }
  fun bakeEstadoLine(): String {
    return try {
      // 8.15: cap de bake con respaldo (ver CapsManager.bakeCapUrl).
      val capOk = try { CapsManager.bakeCapUrl().isNotBlank() } catch(_: Throwable) { false }
      val ultimo = try { CapsManager.lastBakeResult } catch(_: Throwable) { "?" }
      val cofPed = try { CapsManager.lastBakeRequestedCof } catch(_: Throwable) { -9 }
      val cofRx = try { AvatarAppearanceState.cofVersion } catch(_: Throwable) { -9 }
      val rxMs = try { AvatarAppearanceState.lastRxMs } catch(_: Throwable) { 0L }
      val rxHace = if (rxMs == 0L) "-" else (System.currentTimeMillis() - rxMs).toString() + "ms"
      "BAKE-ESTADO cap=" + (if (capOk) "si" else "no") + " ultimo=" + ultimo + " cofPed=" + cofPed + " cofRx=" + cofRx + " rxHace=" + rxHace
    } catch(_: Throwable) { "BAKE-ESTADO error" }
  }
  fun status(): String = "AU tx=" + tx + (if (running) " vivo" else " parado") + (if (lastTick.isNotBlank()) " " + lastTick else "")
  fun sniff(buf: ByteArray, len: Int) {
    try {
      val rx = UdpCircuit.parseRx(buf, len) ?: return
      if (rx.msgId == 0xFF06) {
        coarseSeen = true
        coarseN++
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) parseCoarse(d.payload)
        } catch(_: Throwable) {}
      }
      val mid = rx.msgId
      if (mid == 0xFFFF0094.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) TerrainComposition.accept(d.payload)?.let { onTick?.invoke(it) }
        } catch(_: Throwable) {}
      }
      // 7.93: AvatarAppearance es Low 158 (visor scripts/messages/
      // message_template.msg v2.0): en el cable es FF FF 00 9E y decode
      // lo entrega como mid 0xFFFF009E, no 158 (ese era un High
      // inexistente: el handler nunca disparaba y las appearances caían
      // en desconocidos). Sin esto no hay baked ni shape de NADIE.
      // Bloque 1 (8.23): MapBlockReply Low 409 (0xFFFF0199) es la
      // respuesta a MapNameRequest (búsqueda de regiones): sus
      // resultados van a WorldMapManager.searchResults y de ahí a
      // SearchPanel. Se parsea aquí, en sniff(), como CoarseLocationUpdate.
      if (mid == 0xFFFF0199.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            try { onTick?.invoke(WorldMapManager.acceptMapBlockReply(d.payload)) } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      // Bloque 2 (8.24): DirPlacesReply Low 35 (0xFFFF0023) = sitios/clubs
      // de DirPlacesQuery; ParcelInfoReply Low 55 (0xFFFF0037) = datos de
      // la parcela tocada (con GlobalX/Y/Z para teleportar). Mismo patrón
      // que MapBlockReply: decode() + WorldMapManager + onTick.
      if (mid == 0xFFFF0023.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            try { onTick?.invoke(WorldMapManager.acceptDirPlacesReply(d.payload)) } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      if (mid == 0xFFFF0037.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            try { onTick?.invoke(WorldMapManager.acceptParcelInfoReply(d.payload)) } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      if (mid == 0xFFFF009E.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            AvatarAppearanceState.accept(d.payload)?.let { line ->
              try { onTick?.invoke(line) } catch(_: Throwable) {}
              // 8.15: al recibir appearance PROPIA con cofRx > 0 y baked
              // aún faltantes, pedir el bake server-side de inmediato
              // (POST LLSD con cof_version = cofRx), sin esperar al
              // chequeo de 60 s. requestServerBake filtra repetidos
              // (YA-PEDIDO), vuelo en curso y baked ya presentes; aquí
              // solo se emite la línea si hubo intento real.
              try {
                val cof = AvatarAppearanceState.cofVersion
                // 8.15: throttle 30 s (las appearances ajenas también
                // pasan por aquí; sin esto, una región llena reintentaría
                // el POST en cada entrada de avatar si el bake falla).
                val msSinceReq = try { System.currentTimeMillis() - CapsManager.lastBakeRequestMs } catch(_: Throwable) { Long.MAX_VALUE }
                if (cof > 0 && AvatarAppearanceState.needsBake() &&
                    CapsManager.lastBakeRequestedCof != cof && !CapsManager.bakeInFlight &&
                    msSinceReq >= 30_000L &&
                    CapsManager.bakeCapUrl().isNotBlank()) {
                  CoroutineScope(Dispatchers.IO).launch {
                    try {
                      val res = CapsManager.requestServerBake(cof)
                      if (res.startsWith("BAKE-REQ") || res.startsWith("BAKE-HTTP") ||
                          res.startsWith("BAKE-ERROR") || res.startsWith("BAKE-RESP")) {
                        try { onTick?.invoke(res) } catch(_: Throwable) {}
                      }
                    } catch(_: Throwable) {}
                  }
                }
              } catch(_: Throwable) {}
            }
          }
        } catch(_: Throwable) {}
      }
      // 8.14: AgentWearablesUpdate Low 382 (Trusted Zerocoded,
      // message_template.msg: AgentData UUID+UUID+U32 SerialNum +
      // WearableData variable). El sim avisa de que el outfit cambió;
      // sin este handler Session.cofVersion solo venía del login (si
      // traía inventory-skeleton) y el bake jamás se pedía (reporte
      // 8.13: cofPed=-1 + BAKE-CARAS falta=si con cofRx=14). Al recibir
      // el propio se refresca el COF por inventario y se rearma el
      // chequeo de 60 s para que pida el bake con la versión nueva.
      if (mid == 0xFFFF017E.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          val pl = d?.payload
          if (pl != null && pl.size >= 37) {
            val aid = try { AvatarAnimationState.uuidString(pl, 0) } catch(_: Throwable) { null }
            val ownId = try { LoginManager.Session.agentId } catch(_: Throwable) { "" }
            if (aid != null && (ownId.isBlank() || aid.equals(ownId, ignoreCase = true))) {
              val serial = try {
                (pl[32].toInt() and 0xFF) or ((pl[33].toInt() and 0xFF) shl 8) or
                  ((pl[34].toInt() and 0xFF) shl 16) or (pl[35].toInt() shl 24)
              } catch(_: Throwable) { 0 }
              val nWear = try { pl[36].toInt() and 0xFF } catch(_: Throwable) { -1 }
              try { onTick?.invoke("BAKE-WEARABLES serial=" + serial + " n=" + nWear) } catch(_: Throwable) {}
              // Bloque 2 (8.24): guardar la lista (ItemID -> WearableType)
              // para vestir/desvestir por UDP sin adivinar tipos.
              try {
                val n = if (pl != null) InventoryManager.noteWearablesUpdate(pl) else 0
                if (n > 0) { try { onTick?.invoke("WEARABLES-GUARDADOS n=" + n) } catch(_: Throwable) {} }
              } catch(_: Throwable) {}
              val nowW = System.currentTimeMillis()
              if (nowW - lastWearablesCofMs >= 60_000L) {
                lastWearablesCofMs = nowW
                CoroutineScope(Dispatchers.IO).launch {
                  try {
                    val v = try { CapsManager.fetchCofVersionFromInventory() } catch(_: Throwable) { 0 }
                    if (v > 0) {
                      val old = try { LoginManager.Session.cofVersion } catch(_: Throwable) { 0 }
                      if (v != old) {
                        try { LoginManager.Session.cofVersion = v; LoginManager.Session.cofVersionSrc = "wearables" } catch(_: Throwable) {}
                        try { onTick?.invoke("BAKE-COF-WEAR cof=" + v + " antes=" + old) } catch(_: Throwable) {}
                      }
                      try { bakeLastCheckMs = 0L; bakeSkipLogged = false } catch(_: Throwable) {}
                    } else {
                      try { onTick?.invoke("BAKE-COF-WEAR cof-desconocido") } catch(_: Throwable) {}
                    }
                  } catch(_: Throwable) {}
                }
              }
            }
          }
        } catch(_: Throwable) {}
      }
      // 7.85 animación: AvatarAnimation (High 20 o Low 0xFFFF0014; el
      // handler acepta ambas formas y registra cuál llegó). Antes caía
      // en descartados como med:14.
      if (mid == 20 || mid == 0xFFFF0014.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            AvatarAnimationState.accept(d.payload, mid)?.let { line ->
              try { onTick?.invoke(line) } catch(_: Throwable) {}
            }
          }
        } catch(_: Throwable) {}
      }
      if (mid == 11) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            try {
              val line = TerrainMesh.ingest(d.payload)
              if (line != null) {
                try { onTick?.invoke(line) } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      if (mid == 0xFFFF00FA.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          val pl = d?.payload ?: ByteArray(0)
          if (pl.size >= 44) {
            val bb = ByteBuffer.wrap(pl, 32, 12).order(ByteOrder.LITTLE_ENDIAN)
            val x = bb.float
            val y = bb.float
            val z = bb.float
            if (x.isFinite() && y.isFinite() && z.isFinite() && x >= 0f && x <= 256f && y >= 0f && y <= 256f && z >= -100f && z <= 2000f) {
              px = x.toDouble()
              py = y.toDouble()
              pz = z.toDouble()
              serverPx = px
              serverPy = py
              serverPz = pz
              serverPositionValid = true
              lastMovementFlags = 0
              try { onTick?.invoke("POS-SIM x=" + x + " y=" + y + " z=" + z) } catch(_: Throwable) {}
              try { sendThrottle("entrada") } catch(_: Throwable) {}
            }
          }
          // 7.83: RegionHandle U64 en offset 56 (tras Position 32-43 y
          // LookAt 44-55; message_template.msg v2.0). 0 = inválido, no se guarda.
          if (pl.size >= 64) {
            try {
              val handle = ByteBuffer.wrap(pl, 56, 8).order(ByteOrder.LITTLE_ENDIAN).long
              if (handle != 0L) regionHandle = handle
              try { WorldMapManager.preloadFor(handle) } catch(_: Throwable) {}
            } catch(_: Throwable) {}
          }
          // 7.85 P5: entrada a región (login o reentrada tras TP): rearmar
          // el chequeo del bake — la appearance propia de la región
          // anterior no vale para la nueva y el trigger debe volver a
          // disparar aunque el loop no se reinicie.
          try { bakeArmedAtMs = System.currentTimeMillis(); bakeLastCheckMs = 0L; bakeSkipLogged = false } catch(_: Throwable) {}
        } catch(_: Throwable) {}
      }
      // 7.85 P7: los mensajes Teleport son Low (message_template.msg:
      // TeleportLocal Low 64, TeleportProgress Low 66, TeleportFinish
      // Low 69, TeleportCancel Low 72, TeleportStart Low 73,
      // TeleportFailed Low 74) y en el cable van como ID de 4 bytes
      // 0xFFFF00NN (igual que RegionHandshake 0xFFFF0094 o AMC
      // 0xFFFF00FA; ver UdpCircuit.decode y SLMessageFactory de
      // Linkpoint). Compararlos como enteros pequeños (64/66/69/72/73)
      // dejaba la rama inalcanzable: progreso/fin/reentrada nunca se
      // veían y los paquetes caían en RX-DESCARTADOS.
      if (mid == 0xFFFF0040.toInt() || mid == 0xFFFF0042.toInt() || mid == 0xFFFF0045.toInt() || mid == 0xFFFF0048.toInt() || mid == 0xFFFF0049.toInt() || mid == 0xFFFF004A.toInt()) {
        try {
          val d = UdpCircuit.decode(buf, len)
          val pl = d?.payload ?: ByteArray(0)
          if (mid == 0xFFFF0042.toInt()) {
            var msg = "?"
            try { if (pl.size > 21) { val ml = pl[20].toInt() and 0xFF; if (ml in 1..500 && 21 + ml <= pl.size) msg = String(pl, 21, ml, Charsets.UTF_8) } } catch(_: Throwable) {}
            var fl = -1L
            try { if (pl.size >= 20) fl = ByteBuffer.wrap(pl, 16, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL } catch(_: Throwable) {}
            try { onTick?.invoke("TP-PROGRESS flags=" + fl + " msg=" + msg.take(120)) } catch(_: Throwable) {}
          } else if (mid == 0xFFFF0040.toInt()) {
            var x = 0f; var y = 0f; var z = 0f
            try { if (pl.size >= 32) { val bb = ByteBuffer.wrap(pl, 20, 12).order(ByteOrder.LITTLE_ENDIAN); x = bb.float; y = bb.float; z = bb.float } } catch(_: Throwable) {}
            try { px = x.toDouble(); py = y.toDouble(); pz = z.toDouble() } catch(_: Throwable) {}
            try { onTick?.invoke("TP-LOCAL x=" + x + " y=" + y + " z=" + z) } catch(_: Throwable) {}
          } else if (mid == 0xFFFF0045.toInt()) {
            var ip = "?"; var port = 0; var seed = ""; var hd = -1L
            try {
              if (pl.size >= 36) {
                ip = (pl[20].toInt() and 0xFF).toString() + "." + (pl[21].toInt() and 0xFF) + "." + (pl[22].toInt() and 0xFF) + "." + (pl[23].toInt() and 0xFF)
                port = ((pl[24].toInt() and 0xFF) shl 8) or (pl[25].toInt() and 0xFF)
                hd = ByteBuffer.wrap(pl, 26, 8).order(ByteOrder.LITTLE_ENDIAN).long
                val sl = ByteBuffer.wrap(pl, 34, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                if (sl in 1..2000 && 36 + sl <= pl.size) seed = String(pl, 36, sl, Charsets.UTF_8)
              }
            } catch(_: Throwable) {}
            try { onTick?.invoke("TP-FINISH ip=" + ip + " port=" + port + " handle=" + hd + " seed=" + seed.take(1500)) } catch(_: Throwable) {}
          } else if (mid == 0xFFFF0048.toInt()) {
            try { onTick?.invoke("TP-CANCEL") } catch(_: Throwable) {}
          } else if (mid == 0xFFFF004A.toInt()) {
            // TeleportFailed Low 74 (sim->viewer): AgentID (16) + Reason
            // Variable 1 (1 byte de longitud en 16, texto en 17).
            var reason = "?"
            try { if (pl.size > 17) { val rl = pl[16].toInt() and 0xFF; if (rl in 1..500 && 17 + rl <= pl.size) reason = String(pl, 17, rl, Charsets.UTF_8) } } catch(_: Throwable) {}
            try { onTick?.invoke("TP-FAILED reason=" + reason.take(200)) } catch(_: Throwable) {}
          } else {
            try { onTick?.invoke("TP-START") } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      if (mid == 9 || mid == 10 || mid == 86 || mid == 0xFFFF0056.toInt()) {
        try { imgRxCount++ } catch(_: Throwable) {}
        // Sin log por paquete: el flood IMAGE-RAW expulsaba del anillo las
        // líneas de movimiento. Resumen cada 100 paquetes; el conteo fino
        // sigue en IMAGE-RX-N cada 10 s.
        try { imgRawLogN++; if (imgRawLogN % 100L == 0L) onTick?.invoke("IMAGE-RAW-N n=" + imgRawLogN) } catch(_: Throwable) {}
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            val imgMid = if (mid == 0xFFFF0056.toInt()) 86 else mid
            try { ImageAssets.accept(imgMid, d.payload)?.let { asm -> notaImgAsm(asm) } } catch(_: Throwable) {}
            try {
              val line = UdpCircuit.parseImage(imgMid, d.payload)
              if (line != null) {
                try { if (line.startsWith("IMAGE-DATA") && !line.contains("no-en-db")) imgSeen.add(line.substringAfter("id=").take(8).lowercase()) } catch(_: Throwable) {}
                try { if (line.contains("no-en-db")) { val id8NoDb = line.substringAfter("id=").take(8).lowercase(); imgNoDb.add(id8NoDb); try { TexFetch.markNotInDb(id8NoDb) } catch(_: Throwable) {} } } catch(_: Throwable) {}
                try { if (line.startsWith("IMAGE-DATA") && line.contains("completo=si")) imgDataOk.add(line.substringAfter("id=").take(8).lowercase()) } catch(_: Throwable) {}
                try { onTick?.invoke(line) } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      if (mid == 12 || mid == 13 || mid == 14 || mid == 15 || mid == 16) {
        try {
          val d = UdpCircuit.decode(buf, len)
          if (d != null) {
            try {
              val line = PrimDecoder.ingest(mid, d.payload, (d.flags and 0x80) != 0)
              if (line != null) {
                try { onTick?.invoke(line) } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
            try {
              val now = System.currentTimeMillis()
              if (now - primLastPub >= 100L) {
                primLastPub = now
                try { objetos = PrimDecoder.publish(px, py, pz) } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
            if (mid == 12 || mid == 13 || mid == 14 || mid == 15) {
              try {
                val now = System.currentTimeMillis()
                if (now - lastReqMultT >= 500L) {
                  try { PrimDecoder.sweepTexless(px, py, pz, now) } catch(_: Throwable) {}
                  val ids = try { PrimDecoder.drainReqMult(32, px, py, pz) } catch(_: Throwable) { emptyList<Long>() }
                  if (ids.isNotEmpty()) {
                    lastReqMultT = now
                    try {
                      val s = LoginManager.Session
                      val sk = loopSock
                      val ad = loopAddr
                      if (s.agentId.isNotBlank() && s.sessionId.isNotBlank() && sk != null && ad != null && s.simPort != 0) {
                        val b = UdpCircuit.requestMultipleObjects(s.agentId, s.sessionId, ids)
                        sk.send(DatagramPacket(b, b.size, ad, s.simPort))
                        tx++
                        try { PrimDecoder.nReqMultSent += ids.size } catch(_: Throwable) {}
                        try { PrimDecoder.nReqMultPk += 1 } catch(_: Throwable) {}
                        try { onTick?.invoke("REQ-MULT n=" + ids.size + " " + PrimDecoder.reqMultLine()) } catch(_: Throwable) {}
                      }
                    } catch(_: Throwable) {}
                  }
                }
              } catch(_: Throwable) {}
            }
          }
        } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }
  fun start(scope: CoroutineScope) {
    if (running) return
    val s = LoginManager.Session
    if (s.agentId.isBlank() || s.simIp.isBlank() || s.simPort == 0) return
    // 7.81 C8: defensa en profundidad — sin handshake el sim no aceptó el
    // circuito; arrancar el loop dejaría al avatar congelado sin explicación.
    if (!UdpCircuit.handshakeOk) { try { onTick?.invoke("LOOP-NO-ARRANCA sin-handshake") } catch(_: Throwable) {}; return }
    running = true
    try { ImageAssets.resetSession() } catch(_: Throwable) {}
    try { TexFetch.reset() } catch(_: Throwable) {}
    try { imgReqSent.clear() } catch(_: Throwable) {}
    try { rxDescPorId.clear() } catch(_: Throwable) {}
    try { imgReqTime.clear() } catch(_: Throwable) {}
    try { imgReqTry.clear() } catch(_: Throwable) {}
    try { imgDataOk.clear() } catch(_: Throwable) {}
    try { imgSeen.clear() } catch(_: Throwable) {}
    try { imgNoDb.clear() } catch(_: Throwable) {}
    try { imgForbLogged.clear() } catch(_: Throwable) {}
    try { bakeLastCheckMs = 0L; bakeArmedAtMs = System.currentTimeMillis(); bakeSkipLogged = false } catch(_: Throwable) {}
    try { ownLocalId = -1L } catch(_: Throwable) {}
    try { imgHexDone.clear() } catch(_: Throwable) {}
    try { destLine = "IMAGE-DEST pendiente" } catch(_: Throwable) {}
    try { regionHandle = -1L } catch(_: Throwable) {}
    try { lastTexPlanLine = "TEX-PLAN sin-kick-aun" } catch(_: Throwable) {}
    try { WorldRenderConfig.adaptiveScale = 1f } catch(_: Throwable) {}
    try { adaptLowN = 0 } catch(_: Throwable) {}
    try { adaptHighN = 0 } catch(_: Throwable) {}
    try { loopT0 = System.currentTimeMillis() } catch(_: Throwable) {}
    try { throttleSentN = 0L } catch(_: Throwable) {}
    try { throttleLastMs = 0L } catch(_: Throwable) {}
    try { throttleLastTag = "-" } catch(_: Throwable) {}
    try { PrimDecoder.texIdsReset() } catch(_: Throwable) {}
    try {
      WorldRenderConfig.reset()
      lastFarSent = WorldRenderConfig.START_FAR_METERS
      serverPx = px
      serverPy = py
      serverPz = pz
      serverPositionValid = false
      lastMovementFlags = 0
      // 7.81 C5: el cuerpo arranca mirando hacia la cámara (sin giro de 180°).
      try { avatarYaw = cameraYaw } catch(_: Throwable) {}
      try { nudgePending = false } catch(_: Throwable) {}
      try { seatedCached = false; lastSeatedCheckMs = 0L } catch(_: Throwable) {}
    } catch(_: Throwable) {}
    // 7.84: si el AMC llegó durante el handshake (drain), inicializar la
    // predicción con su posición real y el handle (antes arrancaba en el
    // default 128,128,25 con handle=? y la cámara saltaba al entrar).
    try {
      if (UdpCircuit.amcSeenMs > 0L && UdpCircuit.amcPosX.isFinite() && UdpCircuit.amcPosY.isFinite() && UdpCircuit.amcPosZ.isFinite()) {
        px = UdpCircuit.amcPosX; py = UdpCircuit.amcPosY; pz = UdpCircuit.amcPosZ
        serverPx = px; serverPy = py; serverPz = pz
        serverPositionValid = true
        if (UdpCircuit.amcHandle != -1L) regionHandle = UdpCircuit.amcHandle
        try { WorldMapManager.preloadFor(UdpCircuit.amcHandle) } catch(_: Throwable) {}
        try { onTick?.invoke("AMC-INICIAL pos=" + "%.1f,%.1f,%.1f".format(px, py, pz) + " handle=" + (if (regionHandle >= 0L) "0x" + regionHandle.toString(16).uppercase() else "?")) } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
    try { PrimDecoder.onTexLine = { tl -> try { onTick?.invoke(tl) } catch(_: Throwable) {} } } catch(_: Throwable) {}
    job = scope.launch(Dispatchers.IO) {
      var sock: DatagramSocket? = null
      try {
        sock = UdpCircuit.ensureSessionSock()
        loopSock = sock
        loopAddr = UdpCircuit.sessionAddr ?: InetAddress.getByName(s.simIp)
        UdpCircuit.sessionAddr = loopAddr
        try { val dl = "IMAGE-DEST ip=" + (try { loopAddr?.hostAddress ?: s.simIp } catch(_: Throwable) { s.simIp }) + " port=" + s.simPort; destLine = dl; onTick?.invoke(dl) } catch(_: Throwable) {}
        sock.soTimeout = 15
        try { sock.receiveBufferSize = 262144 } catch(_: Throwable) {}
        val addr = loopAddr!!
        try { sendThrottle("arranque") } catch(_: Throwable) {}
        var t0 = System.currentTimeMillis()
        var last = System.currentTimeMillis()
        var lastAuSend = 0L
        var lastStreamKick = 0L
        var burstMax = 0
        var burstT0 = System.currentTimeMillis()
        while (isActive) {
          val now = System.currentTimeMillis()
          val dt = ((now - last).coerceIn(1L, 500L)) / 1000.0
          last = now
          var f = joystickFlags() or controlFlags
          // Correr: con el toggle encendido, el servidor corre (FAST_AT /
          // FAST_LEFT) y la predicción debe correr a la misma velocidad.
          if (runToggle && hasActiveMovement(f)) f = f or 0x400 or 0x800
          lastFarSent = WorldRenderConfig.advanceFar(now)
          val buttonX = when {
            (f and 8) != 0 && (f and 4) == 0 -> 1f
            (f and 4) != 0 && (f and 8) == 0 -> -1f
            else -> 0f
          }
          val buttonY = when {
            (f and 1) != 0 && (f and 2) == 0 -> -1f
            (f and 2) != 0 && (f and 1) == 0 -> 1f
            else -> 0f
          }
          val moveX = if (kotlin.math.abs(joystickX) > 0.01f || kotlin.math.abs(joystickY) > 0.01f) joystickX else buttonX
          val moveY = if (kotlin.math.abs(joystickX) > 0.01f || kotlin.math.abs(joystickY) > 0.01f) joystickY else buttonY
          // 7.81 C5: dirección deseada en el mundo (D) desde la entrada de
          // cámara: forward = -moveY, strafe = -moveX (signos de 7.78).
          val forward = -moveY.toDouble()
          val strafe = -moveX.toDouble()
          val cy = kotlin.math.cos(cameraYaw.toDouble())
          val sinYaw = kotlin.math.sin(cameraYaw.toDouble())
          val dirX = cy*forward - sinYaw*strafe
          val dirY = sinYaw*forward + cy*strafe
          val mag = kotlin.math.sqrt((moveX*moveX + moveY*moveY).toDouble()).coerceAtMost(1.0)
          // 7.81 C5: ¿sentado? Se revisa como mucho 1 vez/s; sentado no se
          // aplica el modelo Genshin (bodyYaw=cameraYaw, como hoy).
          if (now - lastSeatedCheckMs >= 1000L) {
            lastSeatedCheckMs = now
            seatedCached = try { val av = ownAvatar(); av != null && av.parentKnown && av.parentId != 0L } catch(_: Throwable) { false }
          }
          val seated = seatedCached
          // 7.81 C5: giro suave del cuerpo hacia la dirección deseada.
          if (!seated && mag > 0.05) {
            val targetYaw = kotlin.math.atan2(dirY, dirX)
            val delta = wrapPi(targetYaw - avatarYaw.toDouble())
            val maxStep = AVATAR_TURN_RATE.toDouble() * dt
            avatarYaw = wrapPi(avatarYaw.toDouble() + delta.coerceIn(-maxStep, maxStep)).toFloat()
            try { lastAvatarYawUpdateMs = now } catch(_: Throwable) {}
          }
          // 7.81 C5: flags en espacio del avatar; sentado van los de cámara.
          val fMove = if (seated) f else avatarSpaceFlags(dirX, dirY, mag)
          // 8.25 (Lumiya SLAvatarControl): el sim interpreta el avance respecto
          // al heading enviado; en movimiento se envía el yaw de cámara (como
          // Lumiya: heading = cámara), no el yaw suavizado del cuerpo (solo render).
          val movingNow = hasActiveMovement(fMove) || mag > 0.05
          val bodyYaw = if (seated) cameraYaw else if (movingNow) cameraYaw else avatarYaw
          // 7.81 C7: el nudge se arma al arrancar el burst y se consume en
          // el primer AgentUpdate que salga (el envío va a 10 Hz y el tick
          // a 50 Hz: comprobar !movOn en el envío casi nunca dispararía).
          if (hasActiveMovement(fMove) && !movOn) { nudgePending = true; try { movBurstN = 2 } catch(_: Throwable) {} }
          if (now - lastAuSend >= 100L || movBurstN > 0) {
            lastAuSend = now
            try { if (movBurstN > 0) movBurstN-- } catch(_: Throwable) {}
          try {
            var fSend = fMove
            // 8.26 (punto 5): AGENT_CONTROL_FLY (0x2000) con el toggle.
            if (flyToggle) fSend = fSend or 0x2000
            if (nudgePending && hasActiveMovement(fMove)) {
              fSend = fMove or nudgeBits(fMove)
              nudgePending = false
            }
            val cv = camVec
            val b = UdpCircuit.agentUpdate(s.agentId, s.sessionId, fSend, cv[0], cv[1], cv[2], lastFarSent, bodyYaw, cameraYaw, cv[3], cv[4], cv[5], cv[6], cv[7], cv[8], cv[9], cv[10], cv[11])
            sock.send(DatagramPacket(b, b.size, addr, s.simPort))
            tx++
            val hx = UdpCircuit.txHex("AgentUpdate", UdpCircuit.lastSeq(), b)
            if (fSend != 0 && !movOn) { try { onTick?.invoke(hx) } catch(_: Throwable) {} }
            // El TX-HEX se trunca a 64 B y los ControlFlags van al final del
            // paquete (offset 110-113 de 115 B), así que nunca se ven ahí.
            // Esta línea confirma la longitud real y los flags enviados.
            // 7.81 C4: camYaw en grados, para leer el test del yaw sin cuentas.
            if (fSend != 0 && !movOn) { try { onTick?.invoke("AU-ENVIA len=" + UdpCircuit.lastAuPayloadLen + " flags=" + fSend + " joy=" + "%.2f,%.2f".format(joystickX, joystickY) + " camYaw=" + "%.0f".format(Math.toDegrees(wrapPi(cameraYaw.toDouble())))) } catch(_: Throwable) {} }
            if (fSend != 0 || now - t0 >= 10000) lastAuHex = hx
          } catch(_: Throwable) {}
          }
          if (hasActiveMovement(fMove)) {
            if (!movOn) { movOn = true; movFlags = fMove; sx = px; sy = py; sz = pz }
            lastMovementFlags = fMove
            if (mag > 0.05) {
              // 7.81 C1: velocidad real del sim derivada de los flags FAST
              // enviados: caminar 3.20 m/s, correr 5.13 m/s (wiki).
              val fast = (fMove and 0x400) != 0 || (fMove and 0x800) != 0
              val speed = (if (fast) 5.13 else 3.2) * dt
              px += dirX * speed
              py += dirY * speed
            }
            // 8.26 (punto 5): en vuelo la predicción también sube/baja.
            if (flyToggle) {
              if ((fMove and 0x10) != 0) pz += 3.2 * dt
              if ((fMove and 0x20) != 0) pz -= 3.2 * dt
            }
          } else if (movOn) {
            movOn = false
            lastMovementFlags = 0
            nudgePending = false
            try { onTick?.invoke("MOV flags=" + movFlags + " pos=" + "%.1f,%.1f,%.1f".format(sx, sy, sz) + "->" + posStr() + " coarse=" + (if (coarseSeen) "si" else "no")) } catch(_: Throwable) {}
          }
          reconcilePredicted(dt)
          var burst = 0
          try {
            while (true) {
              val buf = ByteArray(4096)
              val p = DatagramPacket(buf, buf.size)
              try { sock.receive(p) } catch(_: Throwable) { break }
              burst++
              try {
                val rx = UdpCircuit.parseRx(p.data, p.length)
                if (rx != null) UdpCircuit.noteRx(rx.name)
                if (rx != null && (rx.flags and 0x40) != 0) {
                  try {
                    val a = UdpCircuit.ackPacket(listOf(rx.seq))
                    sock.send(DatagramPacket(a, a.size, addr, s.simPort))
                    tx++
                    try { ChatManager.noteInboundAck(rx.seq) } catch(_: Throwable) {}
                    try { if (rx.msgId == 0xFFFF00FE.toInt()) onTick?.invoke("IM-ACK-SI seq=" + rx.seq) } catch(_: Throwable) {}
                  } catch(_: Throwable) {}
                }
                if (rx != null && rx.msgId == 1) {
                  val pid = UdpCircuit.pingIdOf(p.data, p.length)
                  if (pid != null) {
                    try {
                      val pong = UdpCircuit.completePingCheck(pid)
                      sock.send(DatagramPacket(pong, pong.size, addr, s.simPort))
                      tx++
                      pingTx++
                      lastPingId = pid
                      if (pingTx % 10L == 1L) {
                        try { onTick?.invoke("PING-RX id=" + pid) } catch(_: Throwable) {}
                        try { onTick?.invoke("PING-TX id=" + pid) } catch(_: Throwable) {}
                        try { onTick?.invoke(UdpCircuit.txHex("CompletePingCheck", UdpCircuit.lastSeq(), pong, 8)) } catch(_: Throwable) {}
                      }
                    } catch(_: Throwable) {}
                  }
                }
                if (rx != null && rx.msgId == 0xFFFFFFFB.toInt()) {
                  try { ackRawLogN++ } catch(_: Throwable) {}
                  try { if (ackRawLogN % 100L == 1L) onTick?.invoke("ACK-RAW-N n=" + ackRawLogN + " muestra=" + UdpCircuit.hexPrev(p.data, p.length.coerceAtMost(64))) } catch(_: Throwable) {}
                  try {
                    val hits = ChatManager.onPacketAck(p.data, p.length)
                    for (h in hits) {
                      val hv = try { ChatManager.ackedVariantOf(h) } catch(_: Throwable) { "?" }
                      try { onTick?.invoke("CHAT-ACK-" + hv + " seq=" + h + " si") } catch(_: Throwable) {}
                      try { onTick?.invoke("CHAT-ACK-SI seq=" + h) } catch(_: Throwable) {}
                      try { if (ackNoShown.remove(h)) onTick?.invoke("CHAT-ACK-TARDE seq=" + h) } catch(_: Throwable) {}
                      try { if (ChatManager.cancelArmed(h)) onTick?.invoke("RETRY-CANCELADO seq=" + h + " (llego ack)") } catch(_: Throwable) {}
                    }
                  } catch(_: Throwable) {}
                }
                if (rx != null && rx.msgId != 1 && rx.msgId != 2 && rx.msgId != 4 && rx.msgId != 0xFF06 && rx.msgId != 12 && rx.msgId != 13 && rx.msgId != 14 && rx.msgId != 15 && rx.msgId != 16 && rx.msgId != 0xFFFFFFFB.toInt() && rx.msgId != 0xFFFF008B.toInt() && rx.msgId != 9 && rx.msgId != 10 && rx.msgId != 86 && rx.msgId != 0xFFFF0040.toInt() && rx.msgId != 0xFFFF0042.toInt() && rx.msgId != 0xFFFF0045.toInt() && rx.msgId != 0xFFFF0048.toInt() && rx.msgId != 0xFFFF0049.toInt() && rx.msgId != 0xFFFF004A.toInt() && rx.msgId != -1 && rx.msgId != 11 && rx.msgId != 0xFFFF00FA.toInt() && rx.msgId != 0xFFFF0094.toInt() && rx.msgId != 0xFFFF00FE.toInt() && rx.msgId != 0xFFFF00EC.toInt() && rx.msgId != 236 && rx.msgId != 0xFFFF0142.toInt() && rx.msgId != 0xFFFF0143.toInt() && rx.msgId != 0xFFFF0056.toInt() && rx.msgId != 20 && rx.msgId != 0xFFFF0014.toInt() && rx.msgId != 0xFFFF0199.toInt() && rx.msgId != 0xFFFF0023.toInt() && rx.msgId != 0xFFFF0037.toInt()) {
                  try {
                    val d = UdpCircuit.decode(p.data, p.length)
                    if (d != null) {
                      val uline = ChatManager.unknownLine(rx.name, d.payload)
                      if (uline != null) { try { onTick?.invoke(uline) } catch(_: Throwable) {} }
                      else { try { rxDescartados++ } catch(_: Throwable) {} }
                      try { rxDescPorId[rx.name] = (rxDescPorId[rx.name] ?: 0L) + 1L } catch(_: Throwable) {}
                      try { if (rxDescPorId.size > 24) rxDescPorId.remove(rxDescPorId.keys.firstOrNull()) } catch(_: Throwable) {}
                      if (rx.msgId == 0xFFFF00FE.toInt()) { try { onTick?.invoke("IM-CORTO-PREVIO len=" + d.payload.size + " rama=rx-unknown") } catch(_: Throwable) {} }
                    }
                  } catch(_: Throwable) {}
                }
                } catch(_: Throwable) {}
                sniff(p.data, p.length)
                try { ChatManager.onDatagram(p.data, p.length) } catch(_: Throwable) {}
            }
          } catch(_: Throwable) {}
          if (ChatManager.burstLoud(burst)) {
            try { onTick?.invoke("RX-BURST n=" + burst) } catch(_: Throwable) {}
          }
          if (burst > burstMax) burstMax = burst
          if (now - burstT0 >= 10000L) {
            burstT0 = now
            try { onTick?.invoke("RX-BURST-MAX n=" + burstMax) } catch(_: Throwable) {}
            burstMax = 0
          }
          if (now % 2000L < 25L) { try { retryMissingImagePackets("tick") } catch(_: Throwable) {} }
          if (now - lastStreamKick >= 1000L) {
            lastStreamKick = now
            try {
              if (loopSock != null && loopAddr != null) {
                // 7.83 C16: tiers terreno/appearance -> dibujadas -> entrantes.
                val needs = try { textureNeeds() } catch(_: Throwable) { emptyList<TexNeed>() }
                val textureIds = needs.map { it.id }
                // 7.94: el disco va PRIMERO (sin red): lo que ya se descargó
                // en otra sesión entra a memoria y nunca llega a la cola HTTP.
                // 7.98 P4: asíncrono (2 workers): el tick sigue con UDP.
                try { TexFetch.requestDiskAsync(textureIds, 4) } catch(_: Throwable) { 0 }
                // 7.97 P2/P3: con fps hundido el kick visible pide menos
                // (24) y no se refina (el refinamiento espera a fps>=15);
                // sin dato de fps (arranque) se refina igual: es cuando
                // más se nota. Firestorm hace lo mismo: prioriza lo
                // cercano y difiere el resto cuando el frame sufre.
                val fpsKick = try { WorldRenderConfig.lastFps } catch(_: Throwable) { 0 }
                val kickMax = if (fpsKick in 1..14) 24 else WorldRenderConfig.TEXTURE_REQUESTS_PER_KICK
                val added = try { TexFetch.requestVisible(textureIds, kickMax) } catch(_: Throwable) { 0 }
                val upg = try { if (fpsKick == 0 || fpsKick >= 15) ImageAssets.upgradeLowResAsync(textureIds, 2) else 0 } catch(_: Throwable) { 0 }
                val drawnFresh = try { SlWorldRenderer.drawnTexFresh() } catch(_: Throwable) { false }
                // drawn= = dibujadas que entraron en la lista (tier 1 tras
                // dedup contra terreno/appearance); el tamaño bruto del
                // snapshot está en GFX-DIAG como drawnTex=.
                val drawnN = try { if (drawnFresh) needs.count { it.tier == 1 } else 0 } catch(_: Throwable) { 0 }
                val incomingN = try { needs.count { it.tier == if (drawnFresh) 2 else 1 } } catch(_: Throwable) { 0 }
                val ageMs = try { if (SlWorldRenderer.lastDrawnTexAtMs > 0L) SystemClock.elapsedRealtime() - SlWorldRenderer.lastDrawnTexAtMs else -1L } catch(_: Throwable) { -1L }
                try {
                  lastTexPlanLine = "TEX-PLAN src=" + (if (drawnFresh) "drawn" else "fallback") +
                    " drawn=" + drawnN + " incoming=" + incomingN + " added=" + added + " ageMs=" + ageMs +
                    // 7.85 P8: última alimentación de la vía de fondo y su
                    // profundidad en cola (si bgQ se queda en 0 con miles
                    // pendientes, la vía no está alimentando).
                    " bg=" + lastBgAdded + " bgQ=" + (try { TexFetch.bgQueued() } catch(_: Throwable) { -1 }) +
                    " upg=" + upg
                } catch(_: Throwable) {}
                // 7.95: escala adaptativa del radio visible (acción en el
                // kick de 1 s). Con fps hundido (<10) tres ticks seguidos
                // se baja un peldaño (1.0 -> 0.65 -> 0.45); con fps de
                // sobra (>=25) se sube. Solo emite al cambiar.
                // 7.95: la escala cambia aquí (un peldaño por racha).
                try { applyAdaptiveScale() } catch(_: Throwable) {}
                try { sendImageReqBody("stream") } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
          }
          if (now - t0 >= 10000) {
            t0 = now
            lastTick = "tick10s tx=" + tx
            try { onTick?.invoke("AU tx=" + tx) } catch(_: Throwable) {}
            // 7.81 C9: aviso si el sim deja de mandar CoarseLocationUpdate.
            try {
              if (running && coarseSeen && lastCoarseMs > 0L && now - lastCoarseMs > 15000L && now - lastSinCoarseLogMs >= 30000L) {
                lastSinCoarseLogMs = now
                onTick?.invoke("SIN-COARSE 15s: el sim no manda CoarseLocationUpdate")
              }
            } catch(_: Throwable) {}
            try { if (now - throttleLastMs > 90000L) sendThrottle("refresco") } catch(_: Throwable) {}
            try { if (imgRxCount > 0 || rxDescartados > 0) onTick?.invoke("IMAGE-RX-N n=" + imgRxCount + " RX-DESCARTADOS n=" + rxDescartados + " ok=" + imgDataOk.size + " nodb=" + imgNoDb.size) } catch(_: Throwable) {}
            try {
              if (loopSock != null && loopAddr != null) {
                // 7.83 C16: misma necesidad unificada que el kick de 1 s.
                val textureIds = try { textureNeeds().map { it.id } } catch(_: Throwable) { emptyList<String>() }

                try { TexFetch.requestVisible(textureIds, 24) } catch(_: Throwable) {}
                // 7.85 P8: vía de fondo — texturas asignadas pero fuera de
                // la ventana C16 (no dibujadas / fuera del radio), por
                // distancia. Sin esto el pipeline se quedaba parado
                // (queued=0, inflight=0) con miles pendientes: la
                // prioridad por dibujado nunca las pedía.
                try {
                  val bgIds = PrimDecoder.texList(px, py, pz, 4096)
                  // 7.93: modo ahorro — con fps bajo (<15) la vía de fondo
                  // pide 12 en vez de 48 (la vía visible no se recorta).
                  val fpsAhora = try { WorldRenderConfig.lastFps } catch(_: Throwable) { 0 }
                  val bgMax = if (fpsAhora in 1..14) 12 else 48
                  lastBgAdded = try { TexFetch.requestBackground(bgIds, bgMax) } catch(_: Throwable) { 0 }
                } catch(_: Throwable) {}
                try { sendImageReqBody("tick") } catch(_: Throwable) {}
                try { onTick?.invoke(TexFetch.status()) } catch(_: Throwable) {}
                // 7.94: estado del disco (siempre, aunque esté off: así el
                // reporte demuestra en qué modo va) + condenadas (solo si
                // hay: para cazar baked condenadas por 403 como en la 7.93).
                try { onTick?.invoke(TexDiskCache.statusLine()) } catch(_: Throwable) {}
                try { emitForbiddenSample() } catch(_: Throwable) {}
                // 7.94: último .anim que no parseó (cada fallo deja como
                // mucho una línea en el reporte).
                try { emitParseFail() } catch(_: Throwable) {}
              }
            } catch(_: Throwable) {}
            // 7.85 P5: chequeo del bake PERIÓDICO (cada 60 s), no de una
            // sola vez: en sesión reanudada el loop no se reinicia y el
            // trigger de la 7.84 ya estaba consumido, así que la petición
            // no dejaba rastro. La sesión reanudada hereda caps y COF
            // en memoria (estáticos); si la cap falta, se re-adquieren
            // las caps con la seed guardada. La versión del COF viene
            // del login; solo si falta se pide por
            // FetchInventoryDescendents2. Nunca se inventa una versión.
            // Si el bake se pidió y 180 s después la appearance propia
            // sigue sin llegar, se vuelve a pedir (force).
            try {
              val nowB = System.currentTimeMillis()
              if (nowB - bakeLastCheckMs >= 60_000L) {
                bakeLastCheckMs = nowB
                val ownAppRxMs = try { AvatarAppearanceState.lastRxMs } catch(_: Throwable) { 0L }
                val ownAppArrived = ownAppRxMs != 0L && ownAppRxMs >= bakeArmedAtMs
                // 7.95: la appearance pre-bake llega SIN baked (defectos);
                // saltarse la petición por haberla recibido dejaba al
                // avatar sin textura para siempre (reporte 7.94: cofRx=14
                // y cofPed=-1). Solo se salta si las baked ya están.
                val bakedMissing = try { AvatarAppearanceState.needsBake() } catch(_: Throwable) { false }
                if (ownAppArrived && !bakedMissing) {
                  if (!bakeSkipLogged) {
                    bakeSkipLogged = true
                    try { onTick?.invoke("BAKE-NO-NECESARIO appearance-propia-recibida") } catch(_: Throwable) {}
                  }
                } else {
                  launch(Dispatchers.IO) {
                    try {
                      // 8.15: URL del bake con respaldo AppearanceService.
                      var capUrl = try { CapsManager.bakeCapUrl() } catch(_: Throwable) { null }
                      if (capUrl.isNullOrBlank()) {
                        val seed = try { LoginManager.Session.seedCap } catch(_: Throwable) { "" }
                        if (seed.isNotBlank()) {
                          try { CapsManager.fetchSeed(seed) } catch(_: Throwable) {}
                          capUrl = try { CapsManager.bakeCapUrl() } catch(_: Throwable) { null }
                          try { onTick?.invoke("BAKE-CAPS-READQUIRIDAS cap=" + (if (capUrl.isNullOrBlank()) "no" else "si")) } catch(_: Throwable) {}
                        }
                      }
                      if (capUrl.isNullOrBlank()) {
                        try { onTick?.invoke("BAKE-SIN-CAP bake") } catch(_: Throwable) {}
                      } else {
                        var cof = try { LoginManager.Session.cofVersion } catch(_: Throwable) { 0 }
                        var src = try { LoginManager.Session.cofVersionSrc } catch(_: Throwable) { "" }
                        if (cof <= 0) {
                          cof = try { CapsManager.fetchCofVersionFromInventory() } catch(_: Throwable) { 0 }
                          src = "descendents2"
                        }
                        // 8.14: si ni login ni inventario dan COF, usar el
                        // de la última appearance recibida (reporte 8.13:
                        // cofRx=14 con cofPed=-1): sin esto el bake no se
                        // pide nunca y BAKE-CARAS falta=si para siempre.
                        if (cof <= 0) {
                          cof = try { AvatarAppearanceState.cofVersion } catch(_: Throwable) { 0 }
                          if (cof > 0) src = "appearance"
                        }
                        if (cof <= 0) {
                          try { onTick?.invoke("BAKE-SIN-COF cof-desconocido") } catch(_: Throwable) {}
                        } else {
                          try { if (ownAppArrived && bakedMissing) onTick?.invoke("BAKE-FALTA-BAKED cof=" + cof + " src=" + src) } catch(_: Throwable) {}
                          val lastReq = try { CapsManager.lastBakeRequestedCof } catch(_: Throwable) { -1 }
                          val lastReqMs = try { CapsManager.lastBakeRequestMs } catch(_: Throwable) { 0L }
                          val force = lastReq == cof && lastReqMs > 0L && nowB - lastReqMs >= 180_000L
                          try { onTick?.invoke("BAKE-INTENTO cof=" + cof + " src=" + src + (if (force) " reintento-sin-respuesta" else "")) } catch(_: Throwable) {}
                          val bakeRes = try { CapsManager.requestServerBake(cof, force) } catch(_: Throwable) { "" }
                          if (bakeRes.isNotBlank()) { try { onTick?.invoke(bakeRes) } catch(_: Throwable) {} }
                        }
                      }
                    } catch(_: Throwable) {}
                  }
                }
              }
            } catch(_: Throwable) {}
            try { if (lastAuHex.isNotBlank()) onTick?.invoke(lastAuHex) } catch(_: Throwable) {}
            try { onTick?.invoke("PING-ESTADO tx=" + pingTx + " ultimo=" + lastPingId) } catch(_: Throwable) {}
            // 7.93: estado del bake en UNA línea siempre presente (las
            // BAKE- del chequeo se evaporan del anillo con el flood UDP).
            try { onTick?.invoke(bakeEstadoLine()) } catch(_: Throwable) {}
            // 7.95: caras baked siempre presentes (prueba de si el bake
            // llegó o si hay que pedirlo: falta=si pide BAKE-REQ).
            try { onTick?.invoke(AvatarAppearanceState.bakedFacesLine()) } catch(_: Throwable) {}
            // 7.93: qué animación local lleva el avatar propio (fallback
            // STAND/WALK/SIT cuando el sim no manda AvatarAnimation propia).
            try { onTick?.invoke(AvatarAnimator.selfFallbackLine()) } catch(_: Throwable) {}
          }
          delay(20L)
        }
      } catch(_: Throwable) {
      } finally { loopSock = null; loopAddr = null }
    }
  }
  fun stop() {
    try { job?.cancel() } catch(_: Throwable) {}
    job = null
    running = false
  }
}
