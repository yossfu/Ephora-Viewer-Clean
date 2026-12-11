package com.ephora.sl
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
object PrimDecoder {
  data class TextureFace(val uuid: String, val scaleS: Float, val scaleT: Float, val offsetS: Float, val offsetT: Float, val rotation: Float, val r: Float, val g: Float, val b: Float, val a: Float, val texGen: Int = 0)
  data class Prim(val id: Long, var tipo: Int, var x: Double, var y: Double, var z: Double, var sx: Float, var sy: Float, var sz: Float, var yaw: Float, var seen: Long, var rotX: Float = 0f, var rotY: Float = 0f, var rotZ: Float = 0f, var rotW: Float = 1f, var mat: Int = -1, var tex: String = "", var texScaleS: Float = 1f, var texScaleT: Float = 1f, var texOffsetS: Float = 0f, var texOffsetT: Float = 0f, var texRotation: Float = 0f, var texR: Float = 1f, var texG: Float = 1f, var texB: Float = 1f, var texA: Float = 1f, var texFaces: List<TextureFace> = emptyList(), var pathCurve: Int = 0x10, var profileCurve: Int = 0x01, var meshId: String = "", var hasShape: Boolean = false, var shPb: Float = 0f, var shPe: Float = 1f, var shPsx: Float = 1f, var shPsy: Float = 1f, var shShx: Float = 0f, var shShy: Float = 0f, var shTw: Float = 0f, var shTwb: Float = 0f, var shRo: Float = 0f, var shTpx: Float = 0f, var shTpy: Float = 0f, var shRev: Float = 0f, var shSk: Float = 0f, var shQb: Float = 0f, var shQe: Float = 1f, var shQh: Float = 0f, var parentId: Long = 0L, var parentKnown: Boolean = false, var isAttachment: Boolean = false, var state: Int = 0, var attachmentId: Int = 0)
  // 8.22 (Lumiya SLObjectInfo.attachmentIDFromState): el byte State de
  // ObjectUpdate intercambia los nibbles alto y bajo para formar el
  // attachmentID (1..55). State crudo != 0 NO implica attachment (el
  // visor oficial solo mira el id decodificado).
  fun attachmentIDFromState(state: Int): Int {
    return try { ((state and 0xF0) shr 4) or ((state and 0x0F) shl 4) } catch (_: Throwable) { 0 }
  }
  var nTerse = 0L
  var nComp = 0L
  var nFull = 0L
  var nCached = 0L
  var nKill = 0L
  var nObjTerse = 0L
  var nObjComp = 0L
  var nObjFull = 0L
  var nFueraRango = 0L
  var nLenMalo = 0L
  var nEscMala = 0L
  var nZeroFix = 0L
  var nAnsweredReq = 0L
  var nFullNoRec = 0L
  var nFullTex = 0L
  var nFullSinTex = 0L
  var nEvict = 0L
  var nTerseQ = 0L
  var nTerseF = 0L
  var nTerseCap = 0L
  var nFullCap = 0L
  private val censoTerse = LinkedHashSet<Long>()
  private val censoComp = LinkedHashSet<Long>()
  private val censoFull = LinkedHashSet<Long>()
  private val censoCached = LinkedHashSet<Long>()
  private val censoAttach = LinkedHashSet<Long>()
  private val reqMultPend = LinkedHashSet<Long>()
  private val reqMultDone = LinkedHashSet<Long>()
  private val reqMultTime = LinkedHashMap<Long, Long>()
  var sixtySticky = ""
  @Volatile var diagLatch = ""
  @Volatile var nReqMultSent = 0L
  @Volatile var nReqMultPk = 0L
  private fun censoAdd(set: LinkedHashSet<Long>, id: Long) {
    try { synchronized(recs) { if (set.size < 20000) set.add(id) } } catch (_: Throwable) {}
  }
  private val answeredIds = LinkedHashSet<Long>()
  private val evictSample = ArrayDeque<String>()
  private val killSample = ArrayDeque<String>()
  private val deadIds = LinkedHashSet<Long>()
  private val pubPrev = LinkedHashSet<Long>()
  @Volatile var pubDiffLatch = "sin-pub-aun"
  @Volatile var advReqLatch = "sin-req-aun"
  private var lastAdvReq = 0L
  private var pubAx = 0.0
  private var pubAy = 0.0
  private var pubAz = 0.0
  private fun evictStr(r: Prim, ax: Double, ay: Double, az: Double): String {
    return r.id.toString() + " " + "%.0f,%.0f,%.0f".format(r.x, r.y, r.z) + " " + Math.sqrt((r.x - ax) * (r.x - ax) + (r.y - ay) * (r.y - ay)).toInt().toString() + "m"
  }
  private fun noteEvict(r: Prim, ax: Double, ay: Double, az: Double) {
    try { evictSample.add(evictStr(r, ax, ay, az)) } catch(_: Throwable) {}
    try { while (evictSample.size > 8) evictSample.removeFirst() } catch(_: Throwable) {}
  }
  private fun noteKill(id: Long) {
    var rk: Prim? = null
    try { rk = synchronized(recs) { recs[id] } } catch(_: Throwable) {}
    val r = rk
    try { if (r == null) return } catch(_: Throwable) { return }
    try { killSample.add(id.toString() + " " + "%.0f,%.0f,%.0f".format(r.x, r.y, r.z)) } catch(_: Throwable) {}
    try { while (killSample.size > 8) killSample.removeFirst() } catch(_: Throwable) {}
  }
  private fun updatePubDiff(pub: List<Prim>) {
    val cur = LinkedHashSet<Long>()
    try { for (p in pub) cur.add(p.id) } catch(_: Throwable) {}
    var apIds: List<Long> = emptyList()
    try { apIds = cur.filter { !pubPrev.contains(it) } } catch(_: Throwable) {}
    var goIds: List<Long> = emptyList()
    try { goIds = pubPrev.filter { !cur.contains(it) } } catch(_: Throwable) {}
    try { pubDiffLatch = "ADV-PUB pub=" + cur.size + " nuevos=" + apIds.size + " [" + apIds.take(3).joinToString(" ") + "] fuera=" + goIds.size + " [" + goIds.take(3).joinToString(" ") + "] evict8=[" + evictSample.joinToString(" ") + "] kill8=[" + killSample.joinToString(" ") + "]" } catch(_: Throwable) {}
    try { pubPrev.clear() } catch(_: Throwable) {}
    try { pubPrev.addAll(cur) } catch(_: Throwable) {}
  }
  private fun maybeAdvReq() {
    val now = System.currentTimeMillis()
    try { if (now - lastAdvReq < 15000L) return } catch(_: Throwable) { return }
    try { lastAdvReq = now } catch(_: Throwable) {}
    var mundo: List<Long> = emptyList()
    try { mundo = reqMultDone.filter { !answeredIds.contains(it) && synchronized(recs) { recs.containsKey(it) } } } catch(_: Throwable) {}
    var muertos = 0
    try { muertos = reqMultDone.count { !answeredIds.contains(it) && !synchronized(recs) { recs.containsKey(it) } } } catch(_: Throwable) {}
    try { mundo = mundo.sortedBy { distPend(it, pubAx, pubAy, pubAz) }.take(8) } catch(_: Throwable) {}
    var mu = ""
    try { mu = mundo.joinToString(" ") { id -> id.toString() + ":" + Math.sqrt(distPend(id, pubAx, pubAy, pubAz)).toInt().toString() + "m:" + ((now - (try { reqMultTime[id] ?: now } catch(_: Throwable) { now })) / 1000L).toString() + "s" } } catch(_: Throwable) {}
    try { advReqLatch = "ADV-REQ pedidas=" + nReqMultSent + " contestadas=" + nAnsweredReq + " mundoSinResp=" + mundo.size + " muertos=" + muertos + " muestra=[" + mu + "]" } catch(_:Throwable) {}
  }
  fun advSceneLine(): String {
    var tot = 0
    var avatar = 0
    var tex = 0
    var shape = 0
    var mesh = 0
    var nada = 0
    try { synchronized(recs) { tot = recs.size } } catch(_: Throwable) {}
    try { synchronized(recs) { avatar = recs.values.count { it.tipo == 47 } } } catch(_: Throwable) {}
    try { synchronized(recs) { tex = recs.values.count { it.tipo != 47 && hasRealTex(it) } } } catch(_: Throwable) {}
    try { synchronized(recs) { shape = recs.values.count { it.tipo != 47 && it.hasShape } } } catch(_: Throwable) {}
    try { synchronized(recs) { mesh = recs.values.count { it.tipo != 47 && it.meshId.isNotEmpty() } } } catch(_: Throwable) {}
    try { synchronized(recs) { nada = recs.values.count { it.tipo != 47 && !hasRealTex(it) && !it.hasShape && it.meshId.isEmpty() } } } catch(_: Throwable) {}
    return "ADV-SCENE recs=" + tot + " avatar=" + avatar + " tex=" + tex + " forma=" + shape + " mesh=" + mesh + " pelados=" + nada
  }
  private const val NULL_UUID = "00000000-0000-0000-0000-000000000000"
  private fun hasRealTex(r: Prim): Boolean {
    try { if (r.tex.isNotEmpty() && r.tex != NULL_UUID) return true } catch(_: Throwable) {}
    try { for (f in r.texFaces) { if (f.uuid.isNotEmpty() && f.uuid != NULL_UUID) return true } } catch(_: Throwable) {}
    return false
  }
  fun censoLine(): String {
    // 8.05: attach = objetos con isAttachment == true (ropa/pelo/HUD
    // pegados a avatares: State != 0 o padre avatar). Conteo en vivo
    // sobre recs (el set censoAttach queda como histórico).
    val att = try { synchronized(recs) { recs.values.count { it.isAttachment } } } catch(_: Throwable) { -1 }
    return "CENSO terse=" + censoTerse.size + " comp=" + censoComp.size + " full=" + censoFull.size + " cached=" + censoCached.size + " attach=" + att + " recs=" + count() + " capT=" + nTerseCap + " capF=" + nFullCap + " mal=" + nLenMalo
  }
  fun tiposLine(): String {
    try {
      var mesh = 0
      var simple = 0
      var avatar = 0
      var sintipo = 0
      var conTex = 0
      synchronized(recs) {
        for (r in recs.values) {
          if (r.tipo == 47) avatar += 1
          else if (r.meshId.isNotEmpty()) mesh += 1
          else if (r.tipo == -1) sintipo += 1
          else simple += 1
          if (r.tex.isNotEmpty()) conTex += 1
        }
      }
      return "TIPOS mesh=" + mesh + " simple=" + simple + " sintipo=" + sintipo + " avatar=" + avatar + " conTex=" + conTex
    } catch (_: Throwable) { return "TIPOS error" }
  }
  @Volatile var meshExtraBlocks = 0L
  @Volatile var meshParams = 0L
  @Volatile var meshIds = 0L
  @Volatile var meshParamLast = "-"
  private val hexFam = LinkedHashSet<Int>()
  private val recs = LinkedHashMap<Long, Prim>()
  // 7.79: localId -> UUID de agente/objeto (de FullID en ObjectUpdate y
  // ObjectUpdateCompressed). Permite filtrar la AvatarAppearance por
  // agent_id al dibujar cada avatar. Solo lo llenan parseFull/parseComp;
  // los recs que solo llegan por terse no tienen UUID hasta su primer
  // update completo. Se vacía en reset() (login/teleport).
  private val uuidByLocal = HashMap<Long, String>()
  fun uuidForLocal(id: Long): String? {
    return try { synchronized(recs) { uuidByLocal[id] } } catch(_: Throwable) { null }
  }
  private fun noteUuid(id: Long, data: ByteArray, off: Int) {
    try {
      val u = uuidString(data, off)
      if (u.isEmpty()) return
      synchronized(recs) {
        if (uuidByLocal.size > 10000) uuidByLocal.clear()
        uuidByLocal[id] = u
      }
    } catch(_: Throwable) {}
  }
  private fun uuidString(data: ByteArray, off: Int): String {
    if (off < 0 || off + 16 > data.size) return ""
    return try {
      val bb = ByteBuffer.wrap(data, off, 16).order(ByteOrder.BIG_ENDIAN)
      java.util.UUID(bb.long, bb.long).toString()
    } catch (_: Throwable) { "" }
  }
  private data class ShapeData(
    val pathCurve: Int, val profileCurve: Int,
    val pb: Float, val pe: Float, val psx: Float, val psy: Float,
    val shx: Float, val shy: Float, val tw: Float, val twb: Float,
    val ro: Float, val tpx: Float, val tpy: Float, val rev: Float, val sk: Float,
    val qb: Float, val qe: Float, val qh: Float
  )
  private val pendingShapes = LinkedHashMap<Long, ShapeData>()
  private val pendingTextures = LinkedHashMap<Long, TextureEntryFields>()
  private val pendingMeshes = LinkedHashMap<Long, String>()
  private val famShown = LinkedHashSet<Int>()
  private var lastSum = 0L
  fun reset() {
    try {
      synchronized(recs) {
        recs.clear()
        pendingShapes.clear()
        pendingTextures.clear()
        pendingMeshes.clear()
        uuidByLocal.clear()
      }
    } catch(_: Throwable) {}
    try { famShown.clear() } catch(_: Throwable) {}
    nTerse = 0L
    nComp = 0L
    nFull = 0L
    nCached = 0L
    nKill = 0L
    nObjTerse = 0L
    nObjComp = 0L
    nObjFull = 0L
    nFueraRango = 0L
    nLenMalo = 0L
    nEscMala = 0L
    nZeroFix = 0L
    nAnsweredReq = 0L
    nFullNoRec = 0L
    nFullTex = 0L
    nFullSinTex = 0L
    nEvict = 0L
    nTerseQ = 0L
    nTerseF = 0L
    nTerseCap = 0L
    nFullCap = 0L
    try { synchronized(recs) { censoTerse.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { censoComp.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { censoFull.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { censoCached.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { censoAttach.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { reqMultPend.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { reqMultDone.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { reqMultTime.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { answeredIds.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { evictSample.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { killSample.clear() } } catch(_: Throwable) {}
    try { synchronized(recs) { pubPrev.clear() } } catch(_: Throwable) {}
    try { pubDiffLatch = "sin-pub-aun" } catch(_: Throwable) {}
    try { advReqLatch = "sin-req-aun" } catch(_: Throwable) {}
    nReqMultSent = 0L
    nReqMultPk = 0L
    meshExtraBlocks = 0L
    meshParams = 0L
    meshIds = 0L
    meshParamLast = "-"
    vecLogged = false
    vecMemo = null
    vecTaken = false
    r3latch = ""
    vecLatch = ""
    lastPutReject = ""
    firstTerseId = -1L
    firstTerseX = Double.NaN
    firstTerseY = Double.NaN
    firstTerseZ = Double.NaN
    nKillHit = 0L
    nKillMiss = 0L
    fueraMuestra = ""
    try { fullQ.clear() } catch(_: Throwable) {}
    nFullQ = 0
    nFullTot = 0L
    try { brHist.clear() } catch(_: Throwable) {}
    try { extraQ.clear() } catch(_: Throwable) {}
    nAttach = 0L
    attachMuestra = null
    attachArmed = true
    sixtyLine = null
    sixtySticky = ""
    try { pendingTexQ.clear() } catch(_: Throwable) {}
    texEmitTotal = 0L
    texEmitSesion = 0L
    try { texIds.clear() } catch(_: Throwable) {}
    lastKillId = -1L
    try { hexFam.clear() } catch(_: Throwable) {}
    lastSum = 0L
    try { estadoLatch = "" } catch(_: Throwable) {}
    try { texEstadoLatch = "" } catch(_: Throwable) {}
    try { attachEstadoLatch = "" } catch(_: Throwable) {}
    try { lastEstadoMs = 0L } catch(_: Throwable) {}
    try { sixtyLastEmit = 0L } catch(_: Throwable) {}
    try { diagLatch = "" } catch(_: Throwable) {}
  }
  fun count(): Int {
    try {
      synchronized(recs) { return recs.size }
    } catch(_: Throwable) {}
    return 0
  }
  private fun u16at(p: ByteArray, o: Int): Int {
    return (p[o].toInt() and 0xFF) or ((p[o + 1].toInt() and 0xFF) shl 8)
  }
  // CITA-LE u16at: U16 cable LE (OMV PacketsBig.cs:76326 TimeDilation, :76359 TextureEntry)
  private fun u16f(v: Int, lo: Float, hi: Float): Float {
    return lo + (hi - lo) * (v.toFloat() / 65535f)
  }
  private fun u8f(v: Int, lo: Float, hi: Float): Float {
    return lo + (hi - lo) * ((v and 0xFF).toFloat() / 255f)
  }
  private data class Movement(
    val x: Double, val y: Double, val z: Double,
    val qx: Float, val qy: Float, val qz: Float, val qw: Float
  ) { val yaw: Float get() = yawQuat(qx,qy,qz,qw) }

  // ObjectData movement layouts are defined by the Second Life wire format:
  // 16 = U8Vec3/U8Rot, 32 = U16Vec3/U16Rot, 48 = 16-byte foot plane + 32,
  // 60 = 32-bit floats, 76 = 16-byte foot plane + 60.
  private fun decodeObjectMovement(blk: ByteArray, ilen: Int): Movement? {
    return try {
      fun q8(i: Int)=u8f(blk[i].toInt(),-1f,1f)
      fun q16(i: Int)=u16f(u16at(blk,i),-1f,1f)
      fun qw3(x:Float,y:Float,z:Float)=kotlin.math.sqrt((1f-x*x-y*y-z*z).coerceAtLeast(0f))
      when(ilen){
        16->Movement(u8f(blk[0].toInt(),-256f,256f).toDouble(),u8f(blk[1].toInt(),-256f,256f).toDouble(),u8f(blk[2].toInt(),-256f,256f).toDouble(),q8(9),q8(10),q8(11),q8(12))
        32->Movement(u16f(u16at(blk,0),-128f,384f).toDouble(),u16f(u16at(blk,2),-128f,384f).toDouble(),u16f(u16at(blk,4),-256f,768f).toDouble(),q16(18),q16(20),q16(22),q16(24))
        48->Movement(u16f(u16at(blk,16),-128f,384f).toDouble(),u16f(u16at(blk,18),-128f,384f).toDouble(),u16f(u16at(blk,20),-256f,768f).toDouble(),q16(34),q16(36),q16(38),q16(40))
        60,124->{val bb=ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN);val qx=bb.getFloat(36);val qy=bb.getFloat(40);val qz=bb.getFloat(44);Movement(bb.getFloat(0).toDouble(),bb.getFloat(4).toDouble(),bb.getFloat(8).toDouble(),qx,qy,qz,qw3(qx,qy,qz))}
        76,140->{val bb=ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN);val qx=bb.getFloat(52);val qy=bb.getFloat(56);val qz=bb.getFloat(60);Movement(bb.getFloat(16).toDouble(),bb.getFloat(20).toDouble(),bb.getFloat(24).toDouble(),qx,qy,qz,qw3(qx,qy,qz))}
        else->null
      }
    } catch(_ : Throwable){null}
  }


  private fun yawQuat(qx: Float, qy: Float, qz: Float, qw: Float): Float {
    return Math.atan2((2.0 * (qw * qz + qx * qy)).toDouble(), (1.0 - 2.0 * (qy * qy + qz * qz)).toDouble()).toFloat()
  }
  private fun yawVec(x: Float, y: Float, z: Float): Float {
    val w2 = 1f - x * x - y * y - z * z
    val w = Math.sqrt(w2.coerceAtLeast(0f).toDouble()).toFloat()
    return yawQuat(x, y, z, w)
  }
  private fun normS(v: Float): Float {
    if (!v.isFinite()) return 1f
    if (v <= 0f) return 1f
    if (v > 1024f) return 1024f
    return v
  }
  private fun skipVar(p: ByteArray, o: Int, wide: Boolean): Int {
    if (wide) {
      if (o + 2 > p.size) return -1
      val n = u16at(p, o)
      if (o + 2 + n > p.size) return -1
      return o + 2 + n
    }
    if (o + 1 > p.size) return -1
    val n = p[o].toInt() and 0xFF
    if (o + 1 + n > p.size) return -1
    return o + 1 + n
  }
  private fun skipGet(p: ByteArray, o: Int, wide: Boolean): Pair<Int, ByteArray> {
    try {
      if (wide) {
        if (o + 2 > p.size) return Pair(-1, ByteArray(0))
        val n = u16at(p, o)
        if (o + 2 + n > p.size) return Pair(-1, ByteArray(0))
        return Pair(o + 2 + n, p.copyOfRange(o + 2, o + 2 + n))
      }
      if (o + 1 > p.size) return Pair(-1, ByteArray(0))
      val n = p[o].toInt() and 0xFF
      if (o + 1 + n > p.size) return Pair(-1, ByteArray(0))
      return Pair(o + 1 + n, p.copyOfRange(o + 1, o + 1 + n))
    } catch (_: Throwable) { return Pair(-1, ByteArray(0)) }
  }
  private data class TextureEntryFields(val faces: List<TextureFace>)
  // TE has a default value and a variable-length mask/value pair for each face override.
  private fun parseTextureEntry(raw: ByteArray): TextureEntryFields? {
    try {
      var o = 0
      fun field(size: Int): Array<ByteArray>? {
        if (size <= 0 || o + size > raw.size) return null
        val base = raw.copyOfRange(o, o + size)
        o += size
        val values = Array(45) { base }
        var guard = 0
        while (o < raw.size && guard++ < 64) {
          var flags = 0L
          var more: Boolean
          var bytes = 0
          do {
            if (o >= raw.size || bytes++ >= 10) return null
            val v = raw[o++].toInt() and 255
            flags = (flags shl 7) or (v and 0x7f).toLong()
            more = (v and 0x80) != 0
          } while (more)
          if (flags == 0L) return values
          if (o + size > raw.size) return null
          val overrideBytes = raw.copyOfRange(o, o + size)
          o += size
          for (face in values.indices) if ((flags and (1L shl face)) != 0L) values[face] = overrideBytes
        }
        return null
      }
      val ids = field(16) ?: return null
      val colors = field(4) ?: return null
      val scalesS = field(4) ?: return null
      val scalesT = field(4) ?: return null
      val offsetsS = field(2) ?: return null
      val offsetsT = field(2) ?: return null
      val rotations = field(2) ?: return null
      // Serialized TextureEntry order is: ... Rotation, Material, MediaFlags,
      // Glow, MaterialID. MediaFlags bits 1..2 contain TexGen.
      val material = if (o < raw.size) field(1) else null
      val media = if (o < raw.size) field(1) else null
      fun makeFace(i: Int): TextureFace {
        val idHex = hexPrev(ids[i], 16).lowercase(Locale.US)
        val uuid = idHex.substring(0,8)+"-"+idHex.substring(8,12)+"-"+idHex.substring(12,16)+"-"+idHex.substring(16,20)+"-"+idHex.substring(20,32)
        val sc = ByteBuffer.wrap(scalesS[i]).order(ByteOrder.LITTLE_ENDIAN).float.coerceIn(-100f,100f)
        val tc = ByteBuffer.wrap(scalesT[i]).order(ByteOrder.LITTLE_ENDIAN).float.coerceIn(-100f,100f)
        val so = ByteBuffer.wrap(offsetsS[i]).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        val to = ByteBuffer.wrap(offsetsT[i]).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        val ro = u16at(rotations[i], 0)
        val c = colors[i]
        // Second Life TextureEntry RGBA va invertido en el cable
        // (libomv Color4(data, i, inverted=true), viewer LLTextureEntry):
        // 00,00,00,00 = blanco opaco. Leerlo directo pintaba todo negro.
        val rr = 1f - ((c[0].toInt() and 255) / 255f)
        val gg = 1f - ((c[1].toInt() and 255) / 255f)
        val bb = 1f - ((c[2].toInt() and 255) / 255f)
        val aa = 1f - ((c[3].toInt() and 255) / 255f)
        val mg = media?.get(i)?.getOrNull(0)?.toInt()?.and(0x06) ?: 0
        return TextureFace(uuid, sc, tc, so / 32767f, to / 32767f, (ro / 32768f) * (Math.PI * 2.0).toFloat(),
          rr, gg, bb, aa, mg)
      }
      return TextureEntryFields((0 until 45).map(::makeFace))
    } catch (_: Throwable) { return null }
  }  private fun zeroExpand(data: ByteArray): ByteArray {
    try {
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
    } catch (_: Throwable) { return data }
  }
  private var zeroFixLogged = false
  var r3latch = ""
  var vecLatch = ""
  @Volatile private var vecLogged = false
  @Volatile private var vecMemo: String? = null
  @Volatile private var vecTaken = false
  fun consumeVec(): String? {
    try {
      if (vecTaken) return null
      val v = vecMemo ?: return null
      vecTaken = true
      return v
    } catch (_: Throwable) { return null }
  }
  var nKillHit = 0L
  var nKillMiss = 0L
  var lastKillId = -1L
  var lastPutReject = ""
  var firstTerseId = -1L
  var firstTerseX = Double.NaN
  var firstTerseY = Double.NaN
  var firstTerseZ = Double.NaN
  var fueraMuestra = ""
  private val fullQ = mutableListOf<String>()
  private var nFullQ = 0
  private var nFullTot = 0L
  private val brHist = LinkedHashMap<String,Long>()
  private val extraQ = mutableListOf<String>()
  var nAttach = 0L
  var attachMuestra: String? = null
  private var attachArmed = true
  var sixtyLine: String? = null
  private var sixtyLastEmit = 0L
  @Volatile var estadoLatch = ""
  @Volatile var texEstadoLatch = ""
  @Volatile var attachEstadoLatch = ""
  // 7.83: cuándo se actualizó por última vez el PRIMS-ESTADO (cada 30 s).
  @Volatile var lastEstadoMs = 0L
  @Volatile var pubLast = 0
  @Volatile var recsLast = 0
  // 7.84: veces que un registro de avatar (tipo 47) intentó degradarse
  // a -1 en put() (terse cuantizada por longitud de bloque) y se mantuvo
  // en 47. Si el contador es 0, el flip nunca ocurrió en esta sesión.
  @Volatile var tipoStickyN = 0L
  fun pubLine(): String {
    return "PUB pub=" + pubLast + " recs=" + recsLast
  }
  fun respLine(): String {
    return "REQ-RESP pedidas=" + nReqMultSent + " contestadas=" + nAnsweredReq + " fullSinRec=" + nFullNoRec + " evict=" + nEvict
  }
  fun estadoFijo(): String {
    val a = try { estadoLatch } catch(_: Throwable) { "" }
    val b = try { texEstadoLatch } catch(_: Throwable) { "" }
    val c = try { attachEstadoLatch } catch(_: Throwable) { "" }
    val d = try { diagLatch } catch(_: Throwable) { "" }
    var out = ""
    try { if (a.isNotEmpty()) out += "FIJO-" + a + "\n" } catch(_: Throwable) {}
    try { if (b.isNotEmpty()) out += "FIJO-" + b + "\n" } catch(_: Throwable) {}
    try { if (c.isNotEmpty()) out += "FIJO-" + c } catch(_: Throwable) {}
    try { if (d.isNotEmpty() && out.isNotEmpty()) out += "\n" } catch(_: Throwable) {}
    try { if (d.isNotEmpty()) out += "FIJO-DIAG " + d } catch(_:Throwable) {}
    try { if (out.isEmpty()) out = "FIJO-sin-estado-aun" } catch(_: Throwable) {}
    // 7.83: edad del último PRIMS-ESTADO (los latches solo se actualizan
    // cada 30 s; sin edad no se sabe si el dato es fresco o de hace horas).
    try { if (lastEstadoMs > 0L) out += " ageMs=" + (System.currentTimeMillis() - lastEstadoMs) } catch(_: Throwable) {}
    // 7.84: avatar que intentó degradarse de 47 a -1 (terse por longitud).
    try { if (tipoStickyN > 0L) out += " tipoSticky=" + tipoStickyN } catch(_: Throwable) {}
    return out.trim()
  }
  private fun stashSkA(muId: Long, muIlen: Int, muPc: Int, muIn: String, o: Int, size: Int, p: ByteArray) {
    try {
      val rem = size - o
      var hx = ""
      try { hx = hexPrev(p.copyOfRange(o, (o + 16).coerceAtMost(size).coerceAtLeast(o)), 16) } catch(_: Throwable) {}
      var u16v = -1
      try { if (o + 2 <= size && o >= 0) u16v = u16at(p, o) } catch(_: Throwable) {}
      stashFullMu("skA sko=" + o + " rem=" + rem + " u16=" + u16v + " skhex=" + hx + " ", muId, muIlen, muPc, muIn, 0, 0, 0)
    } catch(_: Throwable) {}
  }
  private fun stashFullMu(br: String, muId: Long, muIlen: Int, muPc: Int, muIn: String, wa: Int, wc: Int, wd: Int) {
    try {
      nFullTot += 1
      try {
        val bk = br.trim().split(" ")[0].take(12)
        brHist[bk] = (brHist[bk] ?: 0L) + 1L
      } catch(_: Throwable) {}
      if (fullQ.size >= 3) return
      val line = "FULL-MUESTRA ilen=" + muIlen + " pcode=" + muPc + " id=" + muId + " " + muIn + "w=" + wa + "," + wc + "," + wd + " br=" + br
      if (nFullQ < 3) {
        nFullQ += 1
        fullQ.add(line)
      } else if (nFullTot % 100 == 0L) {
        fullQ.add(line + " rot")
      }
    } catch(_: Throwable) {}
  }
  fun brHistLine(): String {
    try {
      if (brHist.isEmpty()) return "HISTO-BR vacio"
      val sb = StringBuilder("HISTO-BR")
      for ((k, v) in brHist) {
        sb.append(" ")
        sb.append(k)
        sb.append("=")
        sb.append(v)
      }
      return sb.toString()
    } catch(_: Throwable) { return "HISTO-BR error" }
  }
  fun terseLine(): String {
    try {
      synchronized(recs) {
        if (recs.isEmpty()) return "TERSE-N n=0"
        val sb = StringBuilder("TERSE-N n=" + recs.size)
        var ni = 0
        for ((k, r) in recs) {
          if (ni >= 3) break
          sb.append(" ")
          sb.append(k)
          sb.append(":")
          sb.append(r.x)
          sb.append(",")
          sb.append(r.y)
          sb.append(",")
          sb.append(r.z)
          ni++
        }
        return sb.toString()
      }
    } catch(_: Throwable) { return "TERSE-N error" }
  }
  val pendingTexQ = mutableListOf<String>()
  var texEmitTotal = 0L
  var texEmitSesion = 0L
  var onTexLine: ((String) -> Unit)? = null
  fun texIdsReset() { try { synchronized(recs) { texIds.clear() } } catch(_: Throwable) {} }
  fun texList(ax: Double = 0.0, ay: Double = 0.0, az: Double = 0.0, maxIds: Int = WorldRenderConfig.TEXTURE_IDS_WINDOW): List<String> {
    try {
      val seen = LinkedHashSet<String>()
      synchronized(recs) {
        val sorted = recs.values.sortedBy { r -> (r.x - ax) * (r.x - ax) + (r.y - ay) * (r.y - ay) + (r.z - az) * (r.z - az) }
        for (r in sorted) {
          val ids = if (r.texFaces.isEmpty()) listOf(r.tex) else r.texFaces.map { it.uuid }
          for (id in ids) {
            if (id.isNotEmpty() && id != "00000000-0000-0000-0000-000000000000" && !AvatarAppearanceState.isBakedPlaceholder(id) && seen.add(id)) {
              if (seen.size >= maxIds.coerceAtLeast(1)) return seen.toList()
            }
          }
        }
      }
      return seen.toList()
    } catch(_: Throwable) { return emptyList() }
  }
  fun sweepTexless(ax: Double = 0.0, ay: Double = 0.0, az: Double = 0.0, now: Long = 0L): Int {
    try {
      var n = 0
      synchronized(recs) {
        for (r in recs.values) {
          if (r.tipo == 47) continue
          if (r.hasShape || r.meshId.isNotEmpty()) continue
          if (reqMultDone.contains(r.id)) continue
          if (reqMultPend.size >= 20000) break
          if (reqMultPend.add(r.id)) n++
        }
        if (now > 0L && reqMultPend.size < 96) {
          val cand = ArrayList<Prim>()
          for (r in recs.values) {
            if (r.tipo == 47) continue
            if (r.hasShape || r.meshId.isNotEmpty()) continue
            if (!reqMultDone.contains(r.id)) continue
            if (reqMultPend.contains(r.id)) continue
            val t = try { reqMultTime[r.id] ?: 0L } catch(_: Throwable) { 0L }
            if (now - t < 15000L) continue
            cand.add(r)
          }
          cand.sortBy { r -> (r.x - ax) * (r.x - ax) + (r.y - ay) * (r.y - ay) + (r.z - az) * (r.z - az) }
          for (r in cand) {
            if (reqMultPend.size >= 96) break
            if (reqMultPend.add(r.id)) n++
          }
        }
      }
      return n
    } catch(_: Throwable) { return 0 }
  }
  private val texIds = LinkedHashSet<Long>()
  private var lastTexSum = 0L
  private fun stashFirst(got: Int, id: Long, x: Double, y: Double, z: Double) {
    try { if (got == 0) { firstTerseId = id; firstTerseX = x; firstTerseY = y; firstTerseZ = z } } catch(_: Throwable) {}
  }
  private fun hexPrev(b: ByteArray, n: Int): String {    val sb = StringBuilder()
    for (i in 0 until n.coerceAtMost(b.size)) sb.append("%02X".format(b[i]))
    return sb.toString()
  }
  // CITA-SEMANTICA attachments/HUD: el visor los posiciona relativos al avatar (coords ~0 o levemente negativas), no son prims de region: se cuentan aparte, ni render ni fuera.
  private fun applyShapeLocked(r: Prim, sh: ShapeData) {
    // Only PCode 9 is a constructed SL primitive. Trees/grass/etc. must not be
    // fed through the prim shape generator as if they were boxes.
    if (r.tipo != 9) {
      r.hasShape = false
      return
    }
    // PathCurve uses only the upper nibble. Zero/unknown is not a valid extrusion
    // path for a prim; the simulator/default primitive is a straight path.
    r.pathCurve = when (sh.pathCurve and 0xF0) {
      0x10 -> 0x10
      0x20 -> 0x20
      0x30 -> 0x30
      0x80 -> 0x80
      else -> 0x10
    }
    val prof = sh.profileCurve and 0x0F
    val hole = sh.profileCurve and 0xF0
    val profSafe = if (prof in 0..5) prof else 1
    val holeSafe = if (hole == 0 || hole == 0x10 || hole == 0x20 || hole == 0x30) hole else 0
    r.profileCurve = holeSafe or profSafe
    r.hasShape = true
    r.shPb = sh.pb; r.shPe = sh.pe; r.shPsx = sh.psx; r.shPsy = sh.psy
    r.shShx = sh.shx; r.shShy = sh.shy; r.shTw = sh.tw; r.shTwb = sh.twb
    r.shRo = sh.ro; r.shTpx = sh.tpx; r.shTpy = sh.tpy; r.shRev = sh.rev; r.shSk = sh.sk
    r.shQb = sh.qb; r.shQe = sh.qe; r.shQh = sh.qh
  }
  private fun applyTextureLocked(r: Prim, te: TextureEntryFields) {
    val face0 = te.faces.firstOrNull() ?: return
    if (r.tex.isEmpty() || r.tex == NULL_UUID) r.tex = face0.uuid
    r.texFaces = te.faces
    r.texScaleS = face0.scaleS; r.texScaleT = face0.scaleT
    r.texOffsetS = face0.offsetS; r.texOffsetT = face0.offsetT
    r.texRotation = face0.rotation
    r.texR = face0.r; r.texG = face0.g; r.texB = face0.b; r.texA = face0.a
  }
  private fun applyPendingLocked(id: Long, r: Prim) {
    pendingShapes.remove(id)?.let { applyShapeLocked(r, it) }
    pendingTextures.remove(id)?.let { applyTextureLocked(r, it) }
    pendingMeshes.remove(id)?.let { r.meshId = it }
  }
  private fun put(
    id: Long,tipo: Int,x: Double,y: Double,z: Double,
    sx: Float,sy: Float,sz: Float,yw: Float,now: Long,
    mat: Int=-1,tex: String="",parentId: Long=-1L,
    rotX: Float=0f,rotY: Float=0f,rotZ: Float=0f,rotW: Float=1f,state: Int=-1
  ){
    try{synchronized(recs){
      val old=recs[id]
      val r=old?:Prim(id,tipo,x,y,z,normS(sx),normS(sy),normS(sz),if(yw.isFinite())yw else 0f,now)
      if(old==null)recs[id]=r
      // 7.84: tipo PEGAJOSO para avatares. La terse cuantizada asigna
      // tipo por longitud de bloque (qav=len==80||len==48) e ignora el
      // flag de avatar; un registro de avatar (47) que caiga en un bloque
      // corto se degradaba a -1 y el renderer lo dibujaba como prim
      // (caja aplastada) en la posición del avatar: el "avatar doble".
      // Un avatar nunca baja de 47 a -1; si el flip ocurre, se cuenta.
      if (!(old != null && old.tipo == 47 && tipo == -1)) r.tipo = tipo else { try { tipoStickyN++ } catch(_: Throwable) {} }
      r.x=x;r.y=y;r.z=z
      if(sx.isFinite())r.sx=normS(sx);if(sy.isFinite())r.sy=normS(sy);if(sz.isFinite())r.sz=normS(sz)
      if(yw.isFinite())r.yaw=yw
      if(rotX.isFinite()&&rotY.isFinite()&&rotZ.isFinite()&&rotW.isFinite()){
        val l=kotlin.math.sqrt(rotX*rotX+rotY*rotY+rotZ*rotZ+rotW*rotW).coerceAtLeast(1e-6f)
        r.rotX=rotX/l;r.rotY=rotY/l;r.rotZ=rotZ/l;r.rotW=rotW/l
      }
      r.seen=now;if(parentId>=0L){r.parentId=parentId;r.parentKnown=true};if(mat>=0)r.mat=mat;if(tex.isNotEmpty())r.tex=tex
      // 8.22 (Lumiya SLObjectInfo.attachmentIDFromState): attachment
      // <=> attachmentId decodificado (nibbles intercambiados) != 0.
      // Señal de respaldo: el padre ya resuelto es un avatar (tipo 47).
      // Los avatares nunca se marcan (su propio State no cuenta). Sin
      // State en el paquete (terse = -1) la marca anterior se conserva.
      // 8.15: se guarda State crudo + attachmentId para el pegado a
      // huesos del renderer (hueso = boneForPoint(attachmentId)).
      if (state >= 0 && r.tipo != 47) { r.state = state; val aid = attachmentIDFromState(state); r.attachmentId = aid; r.isAttachment = (aid != 0) }
      try { if (r.tipo != 47 && r.parentId > 0L && recs[r.parentId]?.tipo == 47) r.isAttachment = true } catch(_: Throwable) {}
    }}catch(_:Throwable){}
  }


  private fun sample(now: Long): Prim? {
    try {
      synchronized(recs) {
        for (r in recs.values) {
          if (r.seen == now) return r.copy()
        }
      }
    } catch(_: Throwable) {}
    return null
  }
  private fun fmtP(s: Prim): String {
    return "%.1f,%.1f,%.1f".format(s.x, s.y, s.z) + " t=" + s.tipo
  }
  private fun fmtS(s: Prim): String {
    return "%.2f,%.2f,%.2f".format(s.sx, s.sy, s.sz)
  }
  // M1 CASO-A/B: R3-TEST runtime (vector R3 node-metaverse ImprovedTerseObjectUpdateMessageL.json).
  // CITA layout R1 = OMV ImprovedTerseObjectUpdateHandler: LocalID U32@0 LE, State@4, Avatar@5, pos F32@6 LE.
  // Lo llama SlWorldRenderer al abrir 3D (siempre, no single-shot): si OK => CASO-A decoder bien.
  fun r3selftest(): String {
    try {
      val d = ByteArray(44) { i -> "50B1002600009AC062438D1862435A1EFF42FF7FFF7FFF7FFF7FFF7FFF7FFF7FFF7FBE09FBB0FF7FFF7FFF7F".substring(i * 2, i * 2 + 2).toInt(16).toByte() }
      val pay = ByteArray(10 + 1 + 1 + 44 + 2)
      pay[10] = 1
      pay[11] = 44
      for (i in d.indices) pay[12 + i] = d[i]
      var direct = "R3-DIRECT error"
      try {
        val bbD = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val idD = bbD.int.toLong() and 0xFFFFFFFFL
        val xD = bbD.getFloat(6).toDouble()
        val yD = bbD.getFloat(10).toDouble()
        val zD = bbD.getFloat(14).toDouble()
        direct = "R3-DIRECT id=" + idD + " x=" + xD + " y=" + yD + " z=" + zD
      } catch (_: Throwable) {}
      val vecWas = vecLogged
      val vecWasMemo = vecMemo
      val f0 = nFueraRango
      val l0 = nLenMalo
      val q0 = nTerseQ
      val tf0 = nTerseF
      val s0 = count()
      val rej0 = lastPutReject
      val n = parseTerse(pay, System.currentTimeMillis())
      val dFuera = nFueraRango - f0
      val dLen = nLenMalo - l0
      val dQ = nTerseQ - q0
      val dTf = nTerseF - tf0
      val s1 = count()
      try { vecLogged = vecWas; vecMemo = vecWasMemo } catch (_: Throwable) {}
      var got = "nada"
      try {
        synchronized(recs) {
          val r = recs[637579600L]
          if (r != null) got = "id=" + r.id + " xyz=" + String.format(Locale.US, "%.2f,%.2f,%.2f", r.x, r.y, r.z)
          recs.remove(637579600L)
        }
      } catch (_: Throwable) {}
      if (got == "nada") {
        try {
          val rej1 = lastPutReject
          got = if (rej1.isNotEmpty() && rej1 != rej0) "rechazado " + rej1 else "nada n=" + n + " (put no inserto)"
        } catch (_: Throwable) {}
      }
      var cmp = "live=sin-VEC"
      try {
        val lh = vecWasMemo?.substringAfter("hex=", "") ?: ""
        if (lh.length >= 36) {
          val sh = hexPrev(d, 18)
          val lv = lh.take(36)
          var eqB = 4
          while (eqB < 18 && sh.substring(eqB * 2, eqB * 2 + 2) == lv.substring(eqB * 2, eqB * 2 + 2)) eqB += 1
          cmp = if (eqB >= 18) "cmp4..17=iguales" else "syn18=" + sh + " live18=" + lv + " difB@" + eqB
        }
      } catch (_: Throwable) {}
      val ok = got.startsWith("id=637579600 xyz=226.75,226.1")
      val line = "R3-TEST R3-CODE=718a n=" + n + " got=" + got + " exp=id=637579600 xyz=226.75,226.10,127.56 " + (if (ok) "OK-CASO-A-decoder-bien" else "FAIL-CASO-B-framing") + " mot=size=" + s0 + "->" + s1 + " fuera+" + dFuera + " len+" + dLen + " q+" + dQ + " f+" + dTf + " " + cmp + " win0=" + hexPrev(pay.copyOfRange(0, 18), 18) + " win12=" + hexPrev(pay.copyOfRange(12, 30), 18) + " o=12 len=44 pay=" + pay.size + " " + direct
      try { r3latch = line } catch (_: Throwable) {}
      return line
    } catch (_: Throwable) { return "R3-TEST error" }
  }
  private fun readCstr(p: ByteArray, o0: Int): Int? {
    var o = o0
    while (o < p.size) {
      if (p[o].toInt() == 0) return o + 1
      o++
    }
    return null
  }
  private fun parseShape23(p: ByteArray, o: Int): ShapeData? {
    return try {
      if (o < 0 || o + 23 > p.size) return null
      val fPathCurve = p[o].toInt() and 255
      val fProfileCurve = p[o + 1].toInt() and 255
      val fPb = (u16at(p, o + 2) * 0.00002f).coerceIn(0f, 1f)
      val fPe = (1f - u16at(p, o + 4) * 0.00002f).coerceIn(0f, 1f)
      val fPsx = (200 - (p[o + 6].toInt() and 255)) * 0.01f
      val fPsy = (200 - (p[o + 7].toInt() and 255)) * 0.01f
      val fShx = p[o + 8].toInt().toByte().toInt() / 100f
      val fShy = p[o + 9].toInt().toByte().toInt() / 100f
      val fTw = p[o + 10].toInt().toByte().toInt() / 100f
      val fTwb = p[o + 11].toInt().toByte().toInt() / 100f
      val fRo = p[o + 12].toInt().toByte().toInt() / 100f
      val fTpx = p[o + 13].toInt().toByte().toInt() / 100f
      val fTpy = p[o + 14].toInt().toByte().toInt() / 100f
      val fRev = 1f + (p[o + 15].toInt() and 255) * 0.015f
      val fSk = p[o + 16].toInt().toByte().toInt() / 100f
      val fQb = (u16at(p, o + 17) * 0.00002f).coerceIn(0f, 1f)
      val fQe = (1f - u16at(p, o + 19) * 0.00002f).coerceIn(0f, 1f)
      val fQh = (u16at(p, o + 21) * 0.00002f).coerceIn(0f, 1f)
      // The 23-byte ConstructionData block ends after ProfileHollow.
      if (o + 23 > p.size) return null
      ShapeData(fPathCurve, fProfileCurve, fPb, fPe, fPsx, fPsy, fShx, fShy, fTw, fTwb, fRo, fTpx, fTpy, fRev, fSk, fQb, fQe, fQh)
    } catch (_: Throwable) { null }
  }
  // CITA-COMP orden comprimido: ObjectUpdateCompressed NO trae
  // PathCurve/ProfileCurve juntos (LM-ObjectManager.cs:2581-2604):
  // PathCurve solo al inicio, profileCurve tras PathSkew (23 B igual).
  // Leer con el orden full desplazaba todo: pe=0.488 era PathScaleX=100
  // colado en PathEnd, y el perfil leia PathBegin (=0 circulo) en vez de
  // Square (=1): la caja salia como cilindro hueco a media altura.
  private fun parseShape23Comp(p: ByteArray, o: Int): ShapeData? {
    return try {
      if (o < 0 || o + 23 > p.size) return null
      val fPathCurve = p[o].toInt() and 255
      val fPb = (u16at(p, o + 1) * 0.00002f).coerceIn(0f, 1f)
      val fPe = (1f - u16at(p, o + 3) * 0.00002f).coerceIn(0f, 1f)
      val fPsx = (200 - (p[o + 5].toInt() and 255)) * 0.01f
      val fPsy = (200 - (p[o + 6].toInt() and 255)) * 0.01f
      val fShx = p[o + 7].toInt().toByte().toInt() / 100f
      val fShy = p[o + 8].toInt().toByte().toInt() / 100f
      val fTw = p[o + 9].toInt().toByte().toInt() / 100f
      val fTwb = p[o + 10].toInt().toByte().toInt() / 100f
      val fRo = p[o + 11].toInt().toByte().toInt() / 100f
      val fTpx = p[o + 12].toInt().toByte().toInt() / 100f
      val fTpy = p[o + 13].toInt().toByte().toInt() / 100f
      val fRev = 1f + (p[o + 14].toInt() and 255) * 0.015f
      val fSk = p[o + 15].toInt().toByte().toInt() / 100f
      val fProfileCurve = p[o + 16].toInt() and 255
      val fQb = (u16at(p, o + 17) * 0.00002f).coerceIn(0f, 1f)
      val fQe = (1f - u16at(p, o + 19) * 0.00002f).coerceIn(0f, 1f)
      val fQh = (u16at(p, o + 21) * 0.00002f).coerceIn(0f, 1f)
      if (o + 23 > p.size) return null
      ShapeData(fPathCurve, fProfileCurve, fPb, fPe, fPsx, fPsy, fShx, fShy, fTw, fTwb, fRo, fTpx, fTpy, fRev, fSk, fQb, fQe, fQh)
    } catch (_: Throwable) { null }
  }
  /**
   * Read the variable ExtraParams field exactly as defined by
   * Primitive.SetExtraParamsFromBytes(): count U8, then type U16 + length U32
   * + payload for each parameter. Returns the raw field and bytes consumed.
   */
  private fun readExtraParams(p: ByteArray, start: Int): Pair<ByteArray, Int>? {
    try {
      if (start < 0 || start >= p.size) return null
      var o = start
      val count = p[o].toInt() and 0xFF
      o++
      if (count > 32) return null
      repeat(count) {
        if (o + 6 > p.size) return null
        o += 2 // ExtraParamType
        val len = ((p[o].toInt() and 255) or
          ((p[o + 1].toInt() and 255) shl 8) or
          ((p[o + 2].toInt() and 255) shl 16) or
          ((p[o + 3].toInt() and 255) shl 24))
        o += 4
        if (len < 0 || o + len > p.size) return null
        o += len
      }
      return p.copyOfRange(start, o) to (o - start)
    } catch (_: Throwable) {
      return null
    }
  }

  private fun decodeTextureAndMesh(id: Long, texRaw: ByteArray, extraRaw: ByteArray) {
    try {
      val te = parseTextureEntry(texRaw)
      if (te != null) synchronized(recs) { recs[id]?.let { applyTextureLocked(it, te) } }
    } catch (_: Throwable) {}
    try {
      val meshId = meshIdFromExtraParams(extraRaw)
      if (meshId != null) {
        meshIds++
        meshParamLast = meshId
        MeshAssets.request(meshId)
        synchronized(recs) { recs[id]?.let { it.meshId = meshId } ?: run { pendingMeshes[id] = meshId } }
      }
    } catch (_: Throwable) {}
  }
  // REGLA terse: solo posicion/yaw, jamas escala (R1 no trae escala; nuevo sin full = 1m via normS)
  private fun parseTerse(p: ByteArray, now: Long): Int {
    try {
      if (p.size < 11) return 0
      var o = 10
      val count = p[o].toInt() and 0xFF
      o += 1
      if (count <= 0) return 0
      var got = 0
      var guard = count.coerceAtMost(256)
      try { if (count > 256) nTerseCap += (count - 256).toLong() } catch (_: Throwable) {}
      while (guard > 0) {
        guard -= 1
        if (o + 1 > p.size) break
        val len = p[o].toInt() and 0xFF
        o += 1
        if (len != 44 && len != 60 && len != 64 && len != 32 && len != 80 && len != 48) {
          try { nLenMalo++ } catch(_: Throwable) {}
          if (o + len > p.size) break
          o += len
          if (o + 2 > p.size) break
          val sl = u16at(p, o)
          o += 2
          if (o + sl > p.size) break
          o += sl
          continue
        }
        if (o + len > p.size) break
        val end = o + len
        val blk = p.copyOfRange(o, end)
        if (len == 44 && !vecLogged) {
          vecLogged = true
          try { vecMemo = "PRIMS-VEC len=44 id=" + (ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL) + " hex=" + hexPrev(blk.copyOfRange(0, len), 44) } catch (_: Throwable) {}
          try { vecLatch = vecMemo ?: "" } catch (_: Throwable) {}
        }
        val bb = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN)
        // CITA-LE terse: U32/F32 payload LE (OMV PacketsBig.cs:8388 LocalID; BitPack.cs:193-199 floats)
        // M1-7.18: id Y floats se leen de copia fresca, nunca del paquete p.
        val id = bb.int.toLong() and 0xFFFFFFFFL
        val av = blk[5].toInt() and 0xFF
        if (len == 64 || len == 32 || len == 80 || len == 48) {
          val qav = (len == 80 || len == 48)
          val qb = 6 + (if (qav) 16 else 0)
          // ImprovedTerse uses U16 position: X/Y [-128,384], Z [-256,768].
          // Do not derive Z from terrain min/max; terrain can arrive after the object stream.
          val zlo = -256f
          val zhi = 768f
          val x = u16f(u16at(blk, qb), -128f, 384f).toDouble()
          val y = u16f(u16at(blk, qb + 2), -128f, 384f).toDouble()
          val z = u16f(u16at(blk, qb + 4), zlo, zhi).toDouble()
          try { nTerseQ++ } catch(_: Throwable) {}
          stashFirst(got, id, x, y, z)
          try { censoAdd(censoTerse, id) } catch (_: Throwable) {}
          // 7.79: la rama cuantizada (len 32/48/64/80) llamaba a put() SIN
          // rotación y put() la reseteaba a identidad (0,0,0,1): los prims
          // inclinados se aplanaban/estiraban en cada terse. El offset del
          // cuaternión en el bloque cuantizado NO está establecido por las
          // fuentes disponibles (la wiki documenta el MotionData de
          // ObjectUpdate, no el bloque terse; Lumiya solo parsea 44/60; el
          // parser Rust no implementa terse), así que NO se decodifica de
          // un offset adivinado: se pasa NaN y put() CONSERVA la rotación
          // anterior (la autoritativa llega por full/comp). Decodificar
          // desde un offset incorrecto corrompería la rotación; conservar
          // nunca puede empeorarla.
          put(id, if (qav) 47 else -1, x, y, z, Float.NaN, Float.NaN, Float.NaN, Float.NaN, now, rotX=Float.NaN, rotY=Float.NaN, rotZ=Float.NaN, rotW=Float.NaN)
        } else if (av == 1) {
          if (len >= 34) {
            val x = bb.getFloat(22).toDouble()
            val y = bb.getFloat(26).toDouble()
            val z = bb.getFloat(30).toDouble()
            var yw = Float.NaN
            var qx = Float.NaN; var qy = Float.NaN; var qz = Float.NaN; var qw = Float.NaN
            if (len >= 60) {
              qx = u16f(bb.getShort(46).toInt() and 0xFFFF, -1f, 1f)
              qy = u16f(bb.getShort(48).toInt() and 0xFFFF, -1f, 1f)
              qz = u16f(bb.getShort(50).toInt() and 0xFFFF, -1f, 1f)
              qw = u16f(bb.getShort(52).toInt() and 0xFFFF, -1f, 1f)
              yw = yawQuat(qx, qy, qz, qw)
            }
            stashFirst(got, id, x, y, z)
            try { censoAdd(censoTerse, id) } catch (_: Throwable) {}
            // La rotación venía decodificada pero no se pasaba a put():
            // put() la reseteaba a identidad y los prims inclinados se
            // veían deformados/estirados. Sin cuaternión en el paquete
            // se pasa NaN y put() conserva la rotación anterior.
            put(id, 47, x, y, z, Float.NaN, Float.NaN, Float.NaN, yw, now, rotX=qx, rotY=qy, rotZ=qz, rotW=qw)
            try { nTerseF++ } catch(_: Throwable) {}
          }
        } else {
          if (len >= 18) {
            val x = bb.getFloat(6).toDouble()
            val y = bb.getFloat(10).toDouble()
            val z = bb.getFloat(14).toDouble()
            var yw = Float.NaN
            var qx = Float.NaN; var qy = Float.NaN; var qz = Float.NaN; var qw = Float.NaN
            if (len >= 38) {
              qx = u16f(bb.getShort(30).toInt() and 0xFFFF, -1f, 1f)
              qy = u16f(bb.getShort(32).toInt() and 0xFFFF, -1f, 1f)
              qz = u16f(bb.getShort(34).toInt() and 0xFFFF, -1f, 1f)
              qw = u16f(bb.getShort(36).toInt() and 0xFFFF, -1f, 1f)
              yw = yawQuat(qx, qy, qz, qw)
            }
            stashFirst(got, id, x, y, z)
            try { censoAdd(censoTerse, id) } catch (_: Throwable) {}
            // Igual que arriba: pasar la rotación decodificada a put().
            put(id, -1, x, y, z, Float.NaN, Float.NaN, Float.NaN, yw, now, rotX=qx, rotY=qy, rotZ=qz, rotW=qw)
            try { nTerseF++ } catch(_: Throwable) {}
          }
        }
        o = end
        if (o + 2 > p.size) break
        val tlen = u16at(p, o)
        o += 2
        if (o + tlen > p.size) break
        o += tlen
        got += 1
      }
      return got
    } catch(_: Throwable) { return 0 }
  }
  private fun parseComp(p: ByteArray, now: Long): Int {
    try {
      if (p.size < 11) return 0
      var o = 10
      val count = p[o].toInt() and 255
      o++
      if (count <= 0) return 0
      var got = 0
      var guard = count.coerceAtMost(255)
      while (guard-- > 0) {
        if (o + 6 > p.size) break
        // ObjectUpdateCompressed -> ObjectData.Data uses LLDataPackerBinaryBuffer.
        // Data: UUID, LocalID, PCode, State, CRC, Material, ClickAction, Scale, Pos, Rot,
        // SpecialCode, Owner and optional fields, then ConstructionData + TextureEntry.
        o += 4
        val dlen = u16at(p, o)
        o += 2
        if (dlen <= 0 || o + dlen > p.size) break
        val blk = p.copyOfRange(o, o + dlen)
        try {
          if (dlen < 85) { nLenMalo++; o += dlen; continue }

          val id = ((blk[16].toInt() and 255) or
            ((blk[17].toInt() and 255) shl 8) or
            ((blk[18].toInt() and 255) shl 16) or
            ((blk[19].toInt() and 255) shl 24)).toLong() and 0xFFFFFFFFL
          val pcode = blk[20].toInt() and 255
          // 7.79: FullID (UUID) al inicio del bloque comprimido -> mapa localId->UUID.
          try { noteUuid(id, blk, 0) } catch(_: Throwable) {}
          val state = blk[21].toInt() and 255
          val crc = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN).getInt(22)
          val mat = blk[26].toInt() and 255
          val click = blk[27].toInt() and 255
          val bb = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN)
          val sx = bb.getFloat(28)
          val sy = bb.getFloat(32)
          val sz = bb.getFloat(36)
          val x = bb.getFloat(40).toDouble()
          val y = bb.getFloat(44).toDouble()
          val z = bb.getFloat(48).toDouble()
          val qx = bb.getFloat(52)
          val qy = bb.getFloat(56)
          val qz = bb.getFloat(60)
          val qw = kotlin.math.sqrt((1f - qx*qx - qy*qy - qz*qz).coerceAtLeast(0f))
          val yaw = yawQuat(qx, qy, qz, qw)
          val flags = bb.getInt(64)
          var i = 84
          // 8.05: -1L = el paquete no trae padre (sin flag 0x20): put()
          // no toca el parentId anterior (antes el 0L lo reseteaba y el
          // hijo quedaba huérfano en coordenadas locales).
          var parentId = -1L

          if ((flags and 0x80) != 0) {
            if (i + 12 > blk.size) throw IndexOutOfBoundsException("omega")
            i += 12
          }
          if ((flags and 0x20) != 0) {
            if (i + 4 > blk.size) throw IndexOutOfBoundsException("parent")
            parentId = ((blk[i].toInt() and 255) or
              ((blk[i + 1].toInt() and 255) shl 8) or
              ((blk[i + 2].toInt() and 255) shl 16) or
              ((blk[i + 3].toInt() and 255) shl 24)).toLong() and 0xFFFFFFFFL
            i += 4
          }

          // ScratchPad: U32 declared size + Variable binary (U32 size + bytes).
          if ((flags and 0x02) != 0) {
            if (i + 1 > blk.size) throw IndexOutOfBoundsException("tree")
            i += 1
          } else if ((flags and 0x01) != 0) {
            if (i + 8 > blk.size) throw IndexOutOfBoundsException("scratch")
            val scratchSize = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN).getInt(i)
            i += 4
            val partSize = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN).getInt(i)
            i += 4
            if (scratchSize < 0 || scratchSize > 1_048_576 || partSize < 0 || partSize > 1_048_576 || i + partSize > blk.size) {
              throw IndexOutOfBoundsException("scratchData")
            }
            i += partSize
          }

          if ((flags and 0x04) != 0) {
            i = readCstr(blk, i) ?: throw IndexOutOfBoundsException("text")
            if (i + 4 > blk.size) throw IndexOutOfBoundsException("textColor")
            i += 4
          }
          if ((flags and 0x200) != 0) {
            i = readCstr(blk, i) ?: throw IndexOutOfBoundsException("media")
          }
          if ((flags and 0x08) != 0) {
            if (i + 86 > blk.size) throw IndexOutOfBoundsException("particle")
            i += 86
          }

          val extraRead = readExtraParams(blk, i) ?: throw IndexOutOfBoundsException("extraParams")
          val extra = extraRead.first
          i += extraRead.second

          if ((flags and 0x10) != 0) {
            if (i + 25 > blk.size) throw IndexOutOfBoundsException("sound")
            i += 25
          }
          if ((flags and 0x100) != 0) {
            i = readCstr(blk, i) ?: throw IndexOutOfBoundsException("namevalues")
          }

          val shape = if (i + 23 <= blk.size) parseShape23Comp(blk, i) else null
          if (shape != null) i += 23 else throw IndexOutOfBoundsException("shape23")

          var texRaw = ByteArray(0)
          if (i + 4 <= blk.size) {
            val texLen = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN).getInt(i)
            i += 4
            if (texLen >= 0 && texLen <= 1_048_576 && i + texLen <= blk.size) {
              texRaw = blk.copyOfRange(i, i + texLen)
            } else {
              throw IndexOutOfBoundsException("textureEntry")
            }
          }

          put(id, pcode, x, y, z, sx, sy, sz, yaw, now,
            mat, parentId = parentId, rotX = qx, rotY = qy, rotZ = qz, rotW = qw, state = state)
          synchronized(recs) { recs[id]?.let { applyShapeLocked(it, shape) } }
          decodeTextureAndMesh(id, texRaw, extra)
          censoAdd(censoComp, id)
          if (reqMultDone.contains(id)) {
            nAnsweredReq++
            answeredIds.add(id)
          }
          got++
          if (diagLatch.length < 1) {
            diagLatch = "COMP-FIRST id=\$id pcode=\$pcode state=\$state crc=\$crc click=\$click flags=0x\${flags.toUInt().toString(16)} extra=\${extra.size} tex=\${texRaw.size} parent=\$parentId"
          }
        } catch (_: Throwable) {
          nLenMalo++
        }
        o += dlen
      }
      return got
    } catch (_: Throwable) { return 0 }
  }
  private fun parseFull(p: ByteArray, now: Long): Int {
    try {
      if (p.size < 11) return 0
      var o = 10
      val count = p[o].toInt() and 0xFF
      o += 1
      if (count <= 0) return 0
      var got = 0
      var guard = count.coerceAtMost(255)
      try { if (count > 255) nFullCap += (count - 255).toLong() } catch (_: Throwable) {}
      while (guard > 0) {
        guard -= 1
        var muId = -1L
        var muIlen = -1
        var muPc = -1
        var muIn = ""
        var wA = ByteArray(0)
        var wC = ByteArray(0)
        var wD = ByteArray(0)
        var wExtra = ByteArray(0)
        if (o + 40 > p.size) { try { stashFullMu("hdr40", muId, muIlen, muPc, muIn, 0, 0, 0) } catch(_: Throwable) {}; break }
        val hb = p.copyOfRange(o, o + 40)
        val bb = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN)
        // CITA-LE full-hdr: OMV PacketsBig.cs:13897 ObjectLocalID LE
        val id = bb.int.toLong() and 0xFFFFFFFFL
        val pcode = hb[25].toInt() and 0xFF
        // 8.05: State en hb[4] (attachmentPoint si es attachment).
        val stateF = hb[4].toInt() and 0xFF
        // 7.79: FullID (UUID) en hb[5..20]: ID U32@0, State@4, FullID@5, CRC@21, PCode@25.
        try { noteUuid(id, hb, 5) } catch(_: Throwable) {}
        val sx = bb.getFloat(28)
        val sy = bb.getFloat(32)
        val sz = bb.getFloat(36)
        o += 40
        muId = id
        muPc = pcode
        if (o + 1 > p.size) { try { stashFullMu("ilen1", muId, muIlen, muPc, muIn, 0, 0, 0) } catch(_: Throwable) {}; break }
        val ilen = p[o].toInt() and 0xFF
        o += 1
        muIlen = ilen
        if (o + ilen > p.size) { try { stashFullMu("ilenN", muId, muIlen, muPc, muIn, 0, 0, 0) } catch(_: Throwable) {}; break }
        if (ilen != 16 && ilen != 32 && ilen != 48 && ilen != 60 && ilen != 76 && ilen != 124 && ilen != 140) {
          try { nLenMalo++ } catch(_: Throwable) {}
          try { stashFullMu("ilenX", muId, muIlen, muPc, muIn, 0, 0, 0) } catch(_: Throwable) {}
        } else {
          val ibc = p.copyOfRange(o, o + ilen)
          val mv = decodeObjectMovement(ibc, ilen)
          if (mv == null) { try { nLenMalo++ } catch(_: Throwable) {}; o += ilen; continue }
          try { censoAdd(censoFull, id) } catch (_: Throwable) {}
          try { muIn = "p=" + mv.x + "," + mv.y + "," + mv.z + " " } catch(_: Throwable) {}
          put(id,pcode,mv.x,mv.y,mv.z,sx,sy,sz,mv.yaw,now,hb[26].toInt() and 0xFF,rotX=mv.qx,rotY=mv.qy,rotZ=mv.qz,rotW=mv.qw,state=stateF)
          try { synchronized(recs) { if (reqMultDone.contains(id)) { nAnsweredReq++; answeredIds.add(id) } } } catch(_: Throwable) {}
        }
        o += ilen
        // ObjectUpdate: ParentID + UpdateFlags precede the 23-byte ConstructionData.
        if (o + 8 > p.size) { try { stashFullMu("parent-flags", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        val parentId = ((p[o].toInt() and 255) or ((p[o + 1].toInt() and 255) shl 8) or ((p[o + 2].toInt() and 255) shl 16) or ((p[o + 3].toInt() and 255) shl 24)).toLong() and 0xFFFFFFFFL
        val updateFlags = ((p[o + 4].toInt() and 255) or ((p[o + 5].toInt() and 255) shl 8) or ((p[o + 6].toInt() and 255) shl 16) or ((p[o + 7].toInt() and 255) shl 24))
        o += 8
        synchronized(recs) { recs[id]?.let { val aidT = attachmentIDFromState(stateF); it.parentId = parentId; it.parentKnown = true; try { if (it.tipo != 47 && (aidT != 0 || (parentId > 0L && recs[parentId]?.tipo == 47))) it.isAttachment = true } catch(_: Throwable) {}; try { if (it.tipo != 47) { it.state = stateF; it.attachmentId = aidT } } catch(_: Throwable) {} } }
        try { if (fullQ.size < 2) fullQ.add("FULL-PARENT id=$id parent=$parentId flags=0x${updateFlags.toUInt().toString(16)}") } catch(_: Throwable) {}
        if (o + 23 > p.size) { try { stashFullMu("shape23", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        val sh = parseShape23(p, o) ?: break
        o += 23
        try { synchronized(recs) { recs[id]?.let { applyShapeLocked(it, sh) } ?: run { pendingShapes[id] = sh } } } catch(_: Throwable) {}
        var sgv = skipGet(p, o, true)
        if (sgv.first < 0) { try { stashSkA(muId, muIlen, muPc, muIn, o, p.size, p) } catch(_: Throwable) {}; break }
        o = sgv.first
        wA = sgv.second
        // ObjectUpdate exact wire order after TextureEntry:
        // TextureAnim Variable 1 -> NameValue Variable 2 -> Data Variable 2 -> Text Variable 1.
        // NameValue uses a 16-bit length; Text uses an 8-bit length.
        sgv = skipGet(p, o, false)
        if (sgv.first < 0) { try { stashFullMu("skTA", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = sgv.first
        sgv = skipGet(p, o, true)
        if (sgv.first < 0) { try { stashFullMu("skB", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = sgv.first
        wC = sgv.second
        sgv = skipGet(p, o, true)
        if (sgv.first < 0) { try { stashFullMu("skC", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = sgv.first
        wD = sgv.second
        sgv = skipGet(p, o, false)
        if (sgv.first < 0) { try { stashFullMu("skD", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = sgv.first
        if (o + 4 > p.size) { try { stashFullMu("fix4", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o += 4
        o = skipVar(p, o, false)
        if (o < 0) { try { stashFullMu("skF", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = skipVar(p, o, false)
        if (o < 0) { try { stashFullMu("skG", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        sgv = skipGet(p, o, false)
        if (sgv.first < 0) { try { stashFullMu("skH", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        o = sgv.first
        wExtra = sgv.second
        // TextureEntry V2 has the default image UUID first, then typed fields with face overrides.
        try {
          val te = parseTextureEntry(wA)
          try { if (te != null && te.faces[0].uuid.isNotEmpty() && te.faces[0].uuid != NULL_UUID) nFullTex++ else nFullSinTex++ } catch(_: Throwable) {}
          if (te != null) {
            try { synchronized(recs) { val r = recs[id]; if (r != null) { val face0 = te.faces[0]; if (r.tex.isEmpty()) r.tex = face0.uuid; r.texFaces = te.faces; r.texScaleS = face0.scaleS; r.texScaleT = face0.scaleT; r.texOffsetS = face0.offsetS; r.texOffsetT = face0.offsetT; r.texRotation = face0.rotation; r.texR = face0.r; r.texG = face0.g; r.texB = face0.b; r.texA = face0.a } } } catch(_: Throwable) {}
            try { if (texIds.size < 8 && texIds.add(id)) { val tl = "TEX-UUID id=" + id + " u=" + te.faces[0].uuid + " id8=" + te.faces[0].uuid.take(8) + " uv=" + te.faces[0].scaleS + "," + te.faces[0].scaleT + "," + te.faces[0].offsetS + "," + te.faces[0].offsetT + "," + te.faces[0].rotation; try { texEmitTotal++ } catch(_: Throwable) {}; try { texEmitSesion++ } catch(_: Throwable) {}; try { onTexLine?.invoke(tl) } catch(_: Throwable) {} } } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
        if (o + 66 > p.size) { try { stashFullMu("fix66", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}; break }
        // Validate the complete ExtraParams structure before inspecting mesh/sculpt.
        if (wExtra.isNotEmpty() && readExtraParams(wExtra, 0) == null) {
          throw IndexOutOfBoundsException("full-extraParams")
        }
        val meshId = meshIdFromExtraParams(wExtra)
        try {
          if (wExtra.isNotEmpty()) meshExtraBlocks++
          synchronized(recs) { recs[id]?.let { it.meshId = meshId ?: "" } ?: run { if (meshId != null) pendingMeshes[id] = meshId } }
          if (meshId != null) { meshIds++; meshParamLast = meshId; MeshAssets.request(meshId) }
        } catch(_: Throwable) {}
        try { synchronized(recs) { if (!recs.containsKey(id)) nFullNoRec++ } } catch(_: Throwable) {}
        o += 66
        try { stashFullMu("ok", muId, muIlen, muPc, muIn, wA.size, wC.size, wD.size) } catch(_: Throwable) {}
        got += 1
      }
      return got
    } catch(_: Throwable) { return 0 }
  }
  private fun meshIdFromExtraParams(raw: ByteArray): String? {
    try {
      if (raw.isEmpty()) return null
      var o = 0
      val count = raw[o++].toInt() and 255
      if (count > 32) return null
      repeat(count) {
        if (o + 6 > raw.size) return null
        val type = u16at(raw, o)
        o += 2
        val size = ByteBuffer.wrap(raw, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
        o += 4
        if (size < 0 || size > 1024 || o + size > raw.size) return null
        if (type == 0x30 || type == 0x60) {
          meshParams++
          meshParamLast = "type=${type.toString(16)} size=$size"
        }
        if ((type == 0x30 || type == 0x60) && size >= 17 && ((raw[o + 16].toInt() and 255) and 0x0f) == 5) {
          val hex = hexPrev(raw.copyOfRange(o, o + 16), 16).lowercase(Locale.US)
          return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32)
        }
        o += size
      }
    } catch (_: Throwable) {}
    return null
  }
  fun meshStatus(): String = "MESH-PRIM extra=$meshExtraBlocks params=$meshParams ids=$meshIds last=$meshParamLast"
  fun drainReqMult(max: Int, ax: Double = 0.0, ay: Double = 0.0, az: Double = 0.0): List<Long> {
    try {
      synchronized(recs) {
        val out = ArrayList<Long>(max)
        val nowD = try { System.currentTimeMillis() } catch(_: Throwable) { 0L }
        if (reqMultPend.isEmpty()) return out
        val sorted = reqMultPend.toList().sortedBy { id -> distPend(id, ax, ay, az) }
        for (id in sorted) {
          if (out.size >= max) break
          try { if (deadIds.contains(id)) { reqMultPend.remove(id); continue } } catch(_: Throwable) {}
          if (reqMultPend.remove(id)) {
            reqMultDone.add(id)
            try { reqMultTime[id] = nowD } catch(_: Throwable) {}
            out.add(id)
          }
        }
        try { if (reqMultTime.size > 20000) reqMultTime.keys.firstOrNull()?.let { reqMultTime.remove(it) } } catch(_: Throwable) {}
        try { if (answeredIds.size > 20000) answeredIds.remove(answeredIds.first()) } catch(_: Throwable) {}
        return out
      }
    } catch(_: Throwable) { return emptyList() }
  }
  private fun distPend(id: Long, ax: Double, ay: Double, az: Double): Double {
    try {
      val r = synchronized(recs) { recs[id] }
      if (r == null) return Double.MAX_VALUE
      return (r.x - ax) * (r.x - ax) + (r.y - ay) * (r.y - ay) + (r.z - az) * (r.z - az)
    } catch(_: Throwable) { return Double.MAX_VALUE }
  }
  fun reqMultLine(): String {
    return "REQ-MULT pend=" + (try { synchronized(recs) { reqMultPend.size } } catch(_: Throwable) { -1 }) + " done=" + (try { synchronized(recs) { reqMultDone.size } } catch(_: Throwable) { -1 }) + " sent=" + nReqMultSent + " pk=" + nReqMultPk
  }
  private fun parseCached(p: ByteArray): Int {
    try {
      if (p.size < 11) return 0
      val count = p[10].toInt() and 0xFF
      if (count <= 0) return 0
      if (11 + count * 12 > p.size) return 0
      var i = 0
      while (i < count) {
        try {
          val id = ByteBuffer.wrap(p, 11 + i * 12, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
          synchronized(recs) {
            censoAdd(censoCached, id)
            if (!recs.containsKey(id) && !reqMultDone.contains(id) && !deadIds.contains(id) && reqMultPend.size < 20000) reqMultPend.add(id)
          }
        } catch (_: Throwable) {}
        i += 1
      }
      return count
    } catch(_: Throwable) { return 0 }
  }
  private fun parseKill(p: ByteArray): Int {
    try {
      if (p.size < 1) return 0
      var o = 0
      val count = p[o].toInt() and 0xFF
      o += 1
      if (count <= 0) return 0
      var got = 0
      var guard = count.coerceAtMost(256)
      while (guard > 0) {
        guard -= 1
        if (o + 4 > p.size) break
        val id = ByteBuffer.wrap(p, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        // CITA-LE kill-id: OMV PacketsBig.cs:8388 LocalID LE
        o += 4
        if (got == 0) lastKillId = id
        try {
          val had = synchronized(recs) { recs.containsKey(id) }
          if (had) {
            try { noteKill(id) } catch(_: Throwable) {}
            try { synchronized(recs) { recs.remove(id); pendingShapes.remove(id); pendingTextures.remove(id); pendingMeshes.remove(id); reqMultPend.remove(id); reqMultDone.remove(id); reqMultTime.remove(id) } } catch (_: Throwable) {}
            try { nKillHit++ } catch (_: Throwable) {}
          } else {
            try { nKillMiss++ } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
        got += 1
      }
      return got
    } catch(_: Throwable) { return 0 }
  }
  fun ingest(msgId: Int, payload: ByteArray, zeroCoded: Boolean = false): String? {
    try {
      val now = System.currentTimeMillis()
      if (msgId == 15) {
        var n = parseTerse(payload, now)
        if (n == 0 && zeroCoded) {
          try {
            val z = zeroExpand(payload)
            if (z.size != payload.size) {
              val n2 = parseTerse(z, now)
              if (n2 > 0) {
                n = n2
                try { nZeroFix++ } catch (_: Throwable) {}
                if (!zeroFixLogged) { zeroFixLogged = true; return "PRIMS-ZEROFIX f=15 n=" + n2 }
              }
            }
          } catch (_: Throwable) {}
        }
        nTerse += 1
        nObjTerse += n
        if (hexFam.add(15)) return "PRIMS-HEX f=15 len=" + payload.size + " count=" + (if (payload.size > 10) (payload[10].toInt() and 0xFF) else -1) + " head=" + hexPrev(payload, 60)
        if (n > 0 && famShown.add(15)) {
          return "PRIMS-TERSE id=" + firstTerseId + " p=" + firstTerseX + "," + firstTerseY + "," + firstTerseZ + " obj=" + count()
        }
      } else if (msgId == 13) {
        var n = parseComp(payload, now)
        if (n == 0) {
          try {
            val z = zeroExpand(payload)
            if (z.size != payload.size) {
              val n2 = parseComp(z, now)
              if (n2 > 0) {
                n = n2
                try { nZeroFix++ } catch (_: Throwable) {}
                if (!zeroFixLogged) { zeroFixLogged = true; return "PRIMS-ZEROFIX f=13 n=" + n2 }
              }
            }
          } catch (_: Throwable) {}
        }
        nComp += 1
        nObjComp += n
        if (hexFam.add(13)) return "PRIMS-HEX f=13 len=" + payload.size + " count=" + (if (payload.size > 10) (payload[10].toInt() and 0xFF) else -1) + " head=" + hexPrev(payload, 16) + " dlen0=" + (if (payload.size > 16) u16at(payload, 15) else -1)
        if (n > 0 && famShown.add(13)) {
          val s = sample(now)
          if (s != null) return "PRIMS-COMP id=" + s.id + " p=" + fmtP(s) + " esc=" + fmtS(s) + " obj=" + count()
          return "PRIMS-COMP n=" + n + " obj=" + count()
        }
      } else if (msgId == 12) {
        var n = parseFull(payload, now)
        if (n == 0) {
          try {
            val z = zeroExpand(payload)
            if (z.size != payload.size) {
              val n2 = parseFull(z, now)
              if (n2 > 0) {
                n = n2
                try { nZeroFix++ } catch (_: Throwable) {}
                if (!zeroFixLogged) { zeroFixLogged = true; return "PRIMS-ZEROFIX f=12 n=" + n2 }
              }
            }
          } catch (_: Throwable) {}
        }
        var txLine: String? = null
        try { if (pendingTexQ.isNotEmpty()) txLine = pendingTexQ.removeAt(0) } catch(_: Throwable) {}
        if (txLine != null) { try { texEmitTotal++ } catch(_: Throwable) {}; return txLine }
        var sxLine: String? = null
        try { sxLine = sixtyLine; sixtyLine = null } catch(_: Throwable) {}
        try { if (sxLine != null) sixtySticky = sxLine } catch(_: Throwable) {}
        try { if (sxLine != null && sxLine.startsWith("SIXTY-OFF") && now - sixtyLastEmit < 10000L) sxLine = null } catch(_: Throwable) {}
        try { if (sxLine != null && sxLine.startsWith("SIXTY-OFF")) sixtyLastEmit = now } catch(_: Throwable) {}
        if (sxLine != null) return sxLine
        var fxLine: String? = null
        try { if (fullQ.isNotEmpty()) fxLine = fullQ.removeAt(0) } catch(_: Throwable) {}
        if (fxLine != null) return fxLine
        var exLine: String? = null
        try { if (extraQ.isNotEmpty()) exLine = extraQ.removeAt(0) } catch(_: Throwable) {}
        if (exLine == "HISTO") return brHistLine()
        if (exLine == "TERSEN") return terseLine()
        if (exLine == "ATTN") {
          val atN = try { synchronized(recs) { recs.values.count { it.isAttachment } } } catch(_: Throwable) { -1 }
          val atEstado = "ATTACH-ESTADO attach=" + atN
          try { attachEstadoLatch = atEstado } catch(_: Throwable) {}
          return atEstado
        }
        if (exLine != null) return exLine
        var atLine: String? = null
        try { atLine = attachMuestra; attachMuestra = null } catch(_: Throwable) {}
        if (atLine != null) return atLine
        nFull += 1
        nObjFull += n
        if (hexFam.add(12)) return "PRIMS-HEX f=12 len=" + payload.size + " count=" + (if (payload.size > 10) (payload[10].toInt() and 0xFF) else -1) + " head=" + hexPrev(payload, 16)
        if (n > 0 && famShown.add(12)) {
          val s = sample(now)
          if (s != null) return "PRIMS-FULL id=" + s.id + " p=" + fmtP(s) + " esc=" + fmtS(s) + " obj=" + count()
          return "PRIMS-FULL n=" + n + " obj=" + count()
        }
      } else if (msgId == 14) {
        val n = parseCached(payload)
        nCached += 1
        if (famShown.add(14)) return "PRIMS-CACHED n=" + n + " (solo id+crc, sin geometria)"
      } else if (msgId == 16) {
        val n = parseKill(payload)
        nKill += 1
        if (famShown.add(16)) return "PRIMS-KILL n=" + n + " id=" + lastKillId + " hit=" + nKillHit + " miss=" + nKillMiss + " obj=" + count()
      } else {
        return null
      }
      if (now - lastTexSum >= 30000L) {
        lastTexSum = now
        try {
          var con = 0
          var tot = 0
          synchronized(recs) { for (r in recs.values) { tot += 1; if (hasRealTex(r)) con += 1 } }
          val texLine2 = "TEX-ESTADO con=" + con + " sin=" + (tot - con) + " obj=" + tot + " emit=" + texEmitTotal
          try { texEstadoLatch = texLine2 } catch(_: Throwable) {}
          return texLine2
        } catch(_: Throwable) {}
      }
      if (now - lastSum >= 30000L) {
        lastSum = now
        try { extraQ.add("HISTO") } catch(_: Throwable) {}
        try { extraQ.add("TERSEN") } catch(_: Throwable) {}
        try { extraQ.add("ATTN") } catch(_: Throwable) {}
        try { attachArmed = true } catch(_: Throwable) {}
        val estLine = "PRIMS-ESTADO terse=" + nTerse + "/" + nObjTerse + "(q=" + nTerseQ + " f=" + nTerseF + ") comp=" + nComp + "/" + nObjComp + " full=" + nFull + "/" + nObjFull + " cached=" + nCached + " kill=" + nKill + "(hit=" + nKillHit + " miss=" + nKillMiss + ") fuera=" + nFueraRango + " lenMalo=" + nLenMalo + " escMala=" + nEscMala + " zeroFix=" + nZeroFix + " obj=" + count() + " reqMultPend=" + (try { synchronized(recs) { reqMultPend.size } } catch(_: Throwable) { -1 }) + " reqMultSent=" + nReqMultSent + " reqMultPk=" + nReqMultPk + " FUERA-MUESTRA " + (if (fueraMuestra.isEmpty()) "ninguna" else fueraMuestra)
        try { estadoLatch = estLine } catch(_: Throwable) {}
        try { diagLatch = sixtySticky + " | " + brHistLine() + " | " + shapeLine() } catch(_: Throwable) {}
        try { lastEstadoMs = now } catch(_: Throwable) {}
        return estLine
      }
      return null
    } catch(_: Throwable) { return null }
  }
  fun shapeLine(): String {
    try {
      var has = 0
      var tot = 0
      val hist = LinkedHashMap<Int, Int>()
      synchronized(recs) {
        for (r in recs.values) {
          if (r.tipo == 47) continue
          tot++
          if (r.hasShape) has++
          val k = r.pathCurve
          try { hist[k] = (hist[k] ?: 0) + 1 } catch(_: Throwable) {}
        }
      }
      var hs = ""
      for (e in hist.entries.sortedByDescending { it.value }.take(6)) {
        hs += e.key.toString() + ":" + e.value.toString() + ","
      }
      return "SHAPE-N tot=" + tot + " has=" + has + " paths=" + hs
    } catch(_: Throwable) { return "SHAPE-N error" }
  }
  fun shapeMuestra(): String {
    try {
      val arr = ArrayList<String>()
      synchronized(recs) {
        val shaped = recs.values.filter { it.tipo != 47 && it.hasShape }
        val sorted = shaped.sortedBy { r -> (r.x - pubAx) * (r.x - pubAx) + (r.y - pubAy) * (r.y - pubAy) + (r.z - pubAz) * (r.z - pubAz) }
        for (r in sorted.take(3)) {
          arr.add(r.id.toString() + " xyz=" + "%.1f,%.1f,%.1f".format(r.x, r.y, r.z) + " path=" + r.pathCurve + " prof=" + r.profileCurve + " pb=" + r.shPb + " pe=" + r.shPe + " qb=" + r.shQb + " qe=" + r.shQe + " dist=" + Math.sqrt((r.x - pubAx) * (r.x - pubAx) + (r.y - pubAy) * (r.y - pubAy) + (r.z - pubAz) * (r.z - pubAz)).toInt() + "m")
        }
      }
      return "SHAPE-MUESTRA " + (if (arr.isEmpty()) "sin-formas" else arr.joinToString(" | "))
    } catch(_: Throwable) { return "SHAPE-MUESTRA error" }
  }
  fun fullTexLine(): String {
    return "FULL-TEX conTex=" + nFullTex + " sinTex=" + nFullSinTex
  }
  // 7.85: posición MUNDO de un prim para ordenar la publicación. Las
  // x/y/z de un hijo son LOCALES al padre (el renderer ya lo compone
  // en poseOf); ordenar por la cruda escondía paredes hijas de
  // linksets: un hijo local (5,0,1) de una raíz en (115,120,24)
  // ordenaba a ~170 m del avatar y caía fuera del presupuesto de
  // 1800 aunque su sitio real estuviera a 8 m. Misma matemática que
  // poseOf (cadena de hasta 3 niveles: hijo, padre, abuelo).
  // 8.04: si la cadena se rompe (el padre no está en recs), se devuelve
  // null y publish ordena ese hijo al FINAL: su posición real se
  // desconoce y con la local como global robaba presupuesto a objetos
  // colocables (y el renderer 8.04 ya no lo dibuja hasta que el padre
  // esté presente, así que publicarlo el último no lo esconde).
  private fun qMulP(ax: Float, ay: Float, az: Float, aw: Float, bx: Float, by: Float, bz: Float, bw: Float) = floatArrayOf(aw * bx + ax * bw + ay * bz - az * by, aw * by - ax * bz + ay * bw + az * bx, aw * bz + ax * by - ay * bx + az * bw, aw * bw - ax * bx - ay * by - az * bz)
  private fun qRotP(qx: Float, qy: Float, qz: Float, qw: Float, x: Double, y: Double, z: Double): DoubleArray {
    val tx = 2.0 * (qy * z - qz * y); val ty = 2.0 * (qz * x - qx * z); val tz = 2.0 * (qx * y - qy * x)
    return doubleArrayOf(x + qw * tx + (qy * tz - qz * ty), y + qw * ty + (qz * tx - qx * tz), z + qw * tz + (qx * ty - qy * tx))
  }
  // Solo se llama con el candado de recs tomado (publish). Devuelve
  // la posición mundo (x, y, z) del registro, o null si es hijo de un
  // padre ausente (cadena rota: posición real desconocida).
  private fun worldPosLocked(r: Prim): DoubleArray? {
    if (r.parentId <= 0L) return doubleArrayOf(r.x, r.y, r.z)
    val chain = ArrayList<Prim>(3)
    var cur: Prim? = r
    var broken = false
    while (cur != null && chain.size < 3) {
      chain.add(cur)
      val nxt = if (cur.parentId > 0L) recs[cur.parentId] else null
      if (cur.parentId > 0L && nxt == null) broken = true
      cur = nxt
    }
    if (broken) return null
    var wx = chain.last().x
    var wy = chain.last().y
    var wz = chain.last().z
    var qx = chain.last().rotX
    var qy = chain.last().rotY
    var qz = chain.last().rotZ
    var qw = chain.last().rotW
    var i = chain.size - 2
    while (i >= 0) {
      val c = chain[i]
      val v = qRotP(qx, qy, qz, qw, c.x, c.y, c.z)
      wx += v[0]; wy += v[1]; wz += v[2]
      val q = qMulP(qx, qy, qz, qw, c.rotX, c.rotY, c.rotZ, c.rotW)
      val l = Math.sqrt((q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]).toDouble()).coerceAtLeast(1e-6).toFloat()
      qx = q[0] / l; qy = q[1] / l; qz = q[2] / l; qw = q[3] / l
      i--
    }
    return doubleArrayOf(wx, wy, wz)
  }
  fun publish(ax: Double, ay: Double, az: Double): List<Prim> {
    try {
      synchronized(recs) {
        val now = System.currentTimeMillis()
        val it = recs.values.iterator()
        while (it.hasNext()) {
          val r = it.next()
          if (r.tipo == 47 && now - r.seen > 300000L) it.remove()
        }
        val all = recs.values.filter { r ->
          // Attachments/HUD objects are delivered with viewer-relative coordinates around the origin.
          // Do not let those consume the world-object render budget when they have no region-space type.
          val viewerRelative = r.tipo == -1 &&
            r.x > -10.0 && r.x < 10.0 && r.y > -10.0 && r.y < 10.0 &&
            r.z > -200.0 && r.z < 2000.0
          !viewerRelative
        }.toList()
        try { recsLast = all.size } catch (_: Throwable) {}
        // Distance is the primary interest rule. Readiness is not allowed to
        // push a nearby wall/object behind a far object that happens to be decoded.
        // This mirrors the viewer's interest/priority model: nearest world first.
        // 7.85: ordenar por posición MUNDO (worldPosLocked), no por la
        // cruda: los hijos llevan coordenadas locales al padre y con la
        // cruda una pared cercana ordenaba a cientos de metros y se
        // quedaba fuera del presupuesto (ver worldPosLocked).
        val sorted = all.sortedBy { r ->
          val w = worldPosLocked(r) ?: return@sortedBy Double.MAX_VALUE
          (w[0] - ax) * (w[0] - ax) +
            (w[1] - ay) * (w[1] - ay) +
            (w[2] - az) * (w[2] - az)
        }
        if (recs.size > 4000) {
          var i = 0
          for (r in sorted) {
            i += 1
            if (i > 4000) {
              try { noteEvict(r, ax, ay, az) } catch(_: Throwable) {}
              try { recs.remove(r.id) } catch(_: Throwable) {}
              try { nEvict++ } catch(_: Throwable) {}
            }
          }
        }
        val pubList = sorted.take(WorldRenderConfig.OBJECT_PUBLISH_BUDGET).map { r -> r.copy() }.toMutableList()
        // 8.13: el hijo cercano no pierde a su padre: si la raíz del
        // linkset quedó fuera del presupuesto, chainResolved() oculta
        // al hijo (pared a 2 m con padre a >30 m). Se añaden los
        // padres que falten, hasta 3 niveles (recs topea en 4000: pub
        // no crece sin cota; el orden ya es por posición mundo).
        try {
          val pubIds = HashSet<Long>(pubList.size + 64)
          for (r in pubList) { try { pubIds.add(r.id) } catch(_: Throwable) {} }
          for (r in pubList.toList()) {
            var cur = try { r.parentId } catch(_: Throwable) { 0L }
            var lvl = 0
            while (cur != 0L && lvl < 3 && !pubIds.contains(cur)) {
              val p = try { recs[cur] } catch(_: Throwable) { null } ?: break
              try { pubList.add(p.copy()) } catch(_: Throwable) { break }
              try { pubIds.add(cur) } catch(_: Throwable) {}
              cur = try { p.parentId } catch(_: Throwable) { 0L }
              lvl++
            }
          }
        } catch(_: Throwable) {}
        val pub: List<Prim> = pubList
        try { pubLast = pub.size } catch (_: Throwable) {}
        try { pubAx = ax } catch(_: Throwable) {}
        try { pubAy = ay } catch(_: Throwable) {}
        try { pubAz = az } catch(_: Throwable) {}
        try { updatePubDiff(pub) } catch(_: Throwable) {}
        try { maybeAdvReq() } catch(_: Throwable) {}
        return pub
      }
    } catch(_: Throwable) { return emptyList() }
  }
}
