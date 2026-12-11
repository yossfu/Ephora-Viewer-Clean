package com.ephora.sl

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object AvatarAppearanceState {
  const val TEX_HEAD_BAKED = 8
  const val TEX_UPPER_BAKED = 9
  const val TEX_LOWER_BAKED = 10
  const val TEX_EYES_BAKED = 11
  const val TEX_SKIRT_BAKED = 19
  const val TEX_HAIR_BAKED = 20

  // 7.79: UUIDs de los placeholders IMG_USE_BAKED_* (SL wiki "Internal
  // Textures"). En una TextureEntry significan "usa el baked de este canal",
  // NO son texturas reales: si se piden por GetTexture, el servicio devuelve
  // la imagen azul con el texto BAKED_UPPER (eso era la "textura bake" sobre
  // el avatar). Nunca se aplican ni se piden como textura normal.
  const val BAKED_HEAD_PH = "5a9f4a74-30f2-821c-b88d-70499d3e7183"
  const val BAKED_UPPER_PH = "ae2de45c-d252-50b8-5c6e-19f39ce79317"
  const val BAKED_LOWER_PH = "24daea5f-0539-cfcf-047f-fbc40b2786ba"
  const val BAKED_EYES_PH = "52cc6bb6-2ee5-e632-d3ad-50197b1dcb8a"
  const val BAKED_SKIRT_PH = "43529ce8-7faa-ad92-165a-bc4078371687"
  const val BAKED_HAIR_PH = "09aac1fb-6bce-0bee-7d44-caac6dbb6c63"
  const val BAKED_LEFTARM_PH = "ff62763f-d60a-9855-890b-0c96f8f8cd98"
  const val BAKED_LEFTLEG_PH = "8e915e25-31d1-cc95-ae08-d58a47488251"
  const val BAKED_AUX1_PH = "9742065b-19b5-297c-858a-29711d539043"
  const val BAKED_AUX2_PH = "03642e83-2bd1-4eb9-34b4-4c47ed586d2d"
  const val BAKED_AUX3_PH = "edd51b77-fc10-ce7a-4b3d-011dfc349e4f"
  private val BAKED_PLACEHOLDERS = setOf(
    BAKED_HEAD_PH, BAKED_UPPER_PH, BAKED_LOWER_PH, BAKED_EYES_PH, BAKED_SKIRT_PH,
    BAKED_HAIR_PH, BAKED_LEFTARM_PH, BAKED_LEFTLEG_PH, BAKED_AUX1_PH, BAKED_AUX2_PH, BAKED_AUX3_PH
  )
  fun isBakedPlaceholder(uuid: String): Boolean {
    if (uuid.isBlank()) return false
    return BAKED_PLACEHOLDERS.contains(uuid.trim().lowercase())
  }

  @Volatile var avatarId: String = ""
    private set
  @Volatile var isTrial: Boolean = false
    private set
  @Volatile var visualParams: ByteArray = ByteArray(0)
    private set
  @Volatile var appearanceVersion: Int = 0
    private set
  @Volatile var cofVersion: Int = 0
    private set
  @Volatile var appearanceFlags: Long = 0L
    private set
  @Volatile var hoverX: Float = 0f
    private set
  @Volatile var hoverY: Float = 0f
    private set
  @Volatile var hoverZ: Float = 0f
    private set
  @Volatile var textureEntryLength: Int = 0
    private set
  @Volatile var lastRxMs: Long = 0L
    private set
  // 7.84 B4: última appearance recibida de OTRO agente (la propia es
  // lastRxMs) + appearances que fallaron al parsear.
  @Volatile var lastRxOtherMs: Long = 0L
    private set
  @Volatile var acceptFail: Long = 0L
    private set
  @Volatile private var faces: List<String> = emptyList()
  @Volatile private var attachments: List<Attachment> = emptyList()
  // 7.79: appearances por agente (UUID en minúsculas -> caras). El singleton
  // (faces/avatarId/...) solo refleja el avatar PROPIO; antes la última
  // appearance de CUALQUIER avatar sobrescribía las baked del más cercano.
  private val facesByAgent = HashMap<String, List<String>>()

  data class Attachment(val id: String, val point: Int)

  // Textura utilizable de una cara del avatar PROPIO (singleton). Un
  // placeholder IMG_USE_BAKED_* NO es una textura: devuelve "" (sin textura,
  // blanco) en lugar de la imagen azul BAKED_*.
  fun texture(face: Int): String {
    if (face < 0) return ""
    val list = faces
    val id = if (face < list.size) list[face] else ""
    if (isBakedPlaceholder(id)) return ""
    return id
  }

  // Valor crudo de la cara (sin filtrar placeholders): para diagnóstico.
  fun textureRaw(face: Int): String {
    if (face < 0) return ""
    val list = faces
    return if (face < list.size) list[face] else ""
  }

  // Textura baked de UN agente concreto (para dibujar cada avatar con su
  // propia appearance). "" si no hay appearance de ese agente o la cara es
  // un placeholder.
  fun textureFor(agentUuid: String, face: Int): String {
    if (face < 0 || agentUuid.isBlank()) return ""
    val list = try { synchronized(facesByAgent) { facesByAgent[agentUuid.trim().lowercase()] } } catch(_: Throwable) { null } ?: return ""
    val id = if (face < list.size) list[face] else ""
    if (isBakedPlaceholder(id)) return ""
    return id
  }

  // Todas las texturas pedibles: unión de las caras de TODOS los agentes
  // conocidos (para pedir las baked de cada avatar dibujado), sin
  // placeholders, vacíos ni UUID nulo. Antes solo devolvía las del
  // singleton (las del último avatar que envió su appearance).
  fun textures(): List<String> {
    return try {
      val all = ArrayList<String>()
      synchronized(facesByAgent) { for (l in facesByAgent.values) all.addAll(l) }
      all.addAll(faces)
      all.filter { it.isNotBlank() && it != NULL_UUID && !isBakedPlaceholder(it) }.distinct()
    } catch(_: Throwable) { faces }
  }
  fun attachmentList(): List<Attachment> = attachments

  fun status(): String {
    val nonEmpty = faces.count { it.isNotEmpty() && it != NULL_UUID }
    val ph = placeholderFaces()
    val agents = try { synchronized(facesByAgent) { facesByAgent.size } } catch (_: Throwable) { -1 }
    return "AVATAR-APP id=" + avatarId.take(8) +
      " appearance=" + appearanceVersion +
      " cof=" + cofVersion +
      " visual=" + visualParams.size +
      " tex=" + nonEmpty +
      " attach=" + attachments.size +
      " rx=" + if (lastRxMs == 0L) "-" else (System.currentTimeMillis() - lastRxMs).toString() + "ms" +
      " rxOtro=" + if (lastRxOtherMs == 0L) "-" else (System.currentTimeMillis() - lastRxOtherMs).toString() + "ms" +
      " agents=" + agents +
      " appFail=" + acceptFail +
      (if (ph.isEmpty()) "" else " bakedPh=" + ph.joinToString(","))
  }

  // Nombres de los canales baked cuya cara es un placeholder IMG_USE_BAKED_*.
  fun placeholderFaces(): List<String> {
    val out = ArrayList<String>()
    fun chk(face: Int, name: String) {
      if (isBakedPlaceholder(textureRaw(face))) out.add(name)
    }
    chk(TEX_HEAD_BAKED, "head")
    chk(TEX_UPPER_BAKED, "upper")
    chk(TEX_LOWER_BAKED, "lower")
    chk(TEX_EYES_BAKED, "eyes")
    chk(TEX_SKIRT_BAKED, "skirt")
    chk(TEX_HAIR_BAKED, "hair")
    return out
  }

  // Línea de diagnóstico: UUID baked del avatar propio (8 primeros) + (ph)
  // si son placeholders IMG_USE_BAKED_*.
  fun bakedLine(): String {
    fun s(face: Int): String {
      val id = textureRaw(face)
      if (id.isEmpty()) return "-"
      return id.take(8) + (if (isBakedPlaceholder(id)) "(ph)" else "")
    }
    return "AVATAR-APP id=" + avatarId.take(8) +
      " head=" + s(TEX_HEAD_BAKED) +
      " upper=" + s(TEX_UPPER_BAKED) +
      " lower=" + s(TEX_LOWER_BAKED) +
      " eyes=" + s(TEX_EYES_BAKED) +
      " tex=" + faces.count { it.isNotEmpty() && it != NULL_UUID } +
      " rx=" + if (lastRxMs == 0L) "-" else (System.currentTimeMillis() - lastRxMs).toString() + "ms" +
      " rxOtro=" + if (lastRxOtherMs == 0L) "-" else (System.currentTimeMillis() - lastRxOtherMs).toString() + "ms" +
      " agents=" + (try { synchronized(facesByAgent) { facesByAgent.size } } catch (_: Throwable) { -1 }) +
      " appFail=" + acceptFail
  }

  // 7.95: true si al avatar propio le faltan las baked (sin textura).
  // Sin appearance (lista corta), con caras vacias o nulas, con
  // placeholders IMG_USE_BAKED_* o con las cuatro baked iguales al
  // valor por defecto de la TE (el sim aún no las compuso). Con esto el
  // chequeo del bake ya no se salta la petición por el simple hecho de
  // haber recibido una appearance (la pre-bake trae solo defectos).
  fun needsBake(): Boolean {
    val list = faces
    if (list.size <= TEX_EYES_BAKED) return true
    val ids = ArrayList<String>()
    ids.add(textureRaw(TEX_HEAD_BAKED))
    ids.add(textureRaw(TEX_UPPER_BAKED))
    ids.add(textureRaw(TEX_LOWER_BAKED))
    ids.add(textureRaw(TEX_EYES_BAKED))
    for (id in ids) if (id.isBlank() || id == NULL_UUID) return true
    for (id in ids) if (isBakedPlaceholder(id)) return true
    if (ids.distinct().size <= 1) return true
    return false
  }
  // 7.95: línea nueva de diagnóstico de las baked (no toca AVATAR-APP).
  fun bakedFacesLine(): String {
    fun s(face: Int): String {
      val id = textureRaw(face)
      if (id.isEmpty()) return "-"
      if (id == NULL_UUID) return "nulo"
      if (isBakedPlaceholder(id)) return id.take(8) + "(ph)"
      return id.take(8)
    }
    return "BAKE-CARAS head=" + s(TEX_HEAD_BAKED) + " upper=" + s(TEX_UPPER_BAKED) + " lower=" + s(TEX_LOWER_BAKED) + " eyes=" + s(TEX_EYES_BAKED) + " falta=" + (if (needsBake()) "si" else "no")
  }
  // 8.16: guarda baked que llegan FUERA del UDP AvatarAppearance
  // (respuesta LLSD del POST a UpdateAvatarAppearance o mensajes
  // AgentSetAppearance / AvatarAppearance en EventQueueGet): el reporte
  // 8.15 mostraba BAKE-REQ success=si con AVATAR-APP aún en 9fe17f00
  // porque la respuesta HTTP nunca se extraía. Solo acepta UUIDs reales
  // (sin vacíos, nulos ni placeholders IMG_USE_BAKED_*); también acepta
  // visual_params si traen tamaño válido. Devuelve caras aplicadas.
  // Nunca lanza. Sin líneas de reporte: lo aplicado se refleja en
  // AVATAR-APP / BAKE-CARAS.
  fun acceptBakedTextures(map: Map<Int, String>, visualParams: ByteArray? = null): Int {
    if (map.isEmpty() && (visualParams == null || visualParams.isEmpty())) return 0
    var n = 0
    return try {
      if (map.isNotEmpty()) {
        val mut = faces.toMutableList()
        for ((face, rawId) in map) {
          if (face < 0 || face >= 64) continue
          val u = try { rawId.trim() } catch(_: Throwable) { continue }
          if (u.isEmpty() || u == NULL_UUID || isBakedPlaceholder(u)) continue
          while (mut.size <= face) mut.add("")
          mut[face] = u
          n++
        }
        if (n > 0) {
          faces = mut
          val ownId = try { LoginManager.Session.agentId } catch(_: Throwable) { "" }
          if (!ownId.isBlank()) {
            try {
              synchronized(facesByAgent) {
                val key = ownId.trim().lowercase()
                val cur = (facesByAgent[key] ?: emptyList()).toMutableList()
                while (cur.size < mut.size) cur.add("")
                for ((face, rawId) in map) {
                  if (face < 0 || face >= 64) continue
                  val u = try { rawId.trim() } catch(_: Throwable) { continue }
                  if (u.isEmpty() || u == NULL_UUID || isBakedPlaceholder(u)) continue
                  while (cur.size <= face) cur.add("")
                  cur[face] = u
                }
                facesByAgent[key] = cur
              }
            } catch(_: Throwable) {}
          }
        }
      }
      if (visualParams != null && visualParams.isNotEmpty() && visualParams.size <= 1024) {
        try { this.visualParams = visualParams.copyOf() } catch(_: Throwable) {}
      }
      if (n > 0) { try { lastRxMs = System.currentTimeMillis() } catch(_: Throwable) {} }
      n
    } catch(_: Throwable) { n }
  }

  // 8.16: rastrea en un cuerpo LLSD-XML de EventQueueGet los mensajes
  // AgentSetAppearance / AvatarAppearance (y variantes de appearance) y
  // extrae la lista textures (texture_index -> texture_id) + visual_params
  // (<array> de enteros o <binary> base64). Sin esos nombres, o sin pares
  // índice/UUID válidos, devuelve 0. Nunca lanza.
  fun scanEventQueue(body: String): Int {
    return try {
      if (body.isEmpty()) return 0
      var mi = body.indexOf("AgentSetAppearance")
      if (mi < 0) mi = body.indexOf("AvatarAppearance")
      if (mi < 0) mi = body.indexOf("AppearanceUpdate")
      if (mi < 0) return 0
      val seg = body.substring(mi, (mi + 32768).coerceAtMost(body.length))
      val idxs = ArrayList<Int>()
      var p = 0
      while (idxs.size < 64) {
        val k = seg.indexOf("texture_index", p)
        if (k < 0) break
        val iv = seg.indexOf("<integer>", k)
        if (iv < 0 || iv - k > 200) { p = k + 1; continue }
        val ie = seg.indexOf("</integer>", iv)
        if (ie < 0) break
        val num = seg.substring(iv + 9, ie).trim().toIntOrNull()
        if (num == null) { p = ie + 10; continue }
        idxs.add(num); p = ie + 10
      }
      val ids = ArrayList<String>()
      p = 0
      while (ids.size < 64) {
        val k = seg.indexOf("texture_id", p)
        if (k < 0) break
        val uv = seg.indexOf("<uuid>", k)
        if (uv < 0 || uv - k > 200) { p = k + 1; continue }
        val ue = seg.indexOf("</uuid>", uv)
        if (ue < 0) break
        val u = seg.substring(uv + 6, ue).trim()
        if (u.isEmpty()) { p = ue + 7; continue }
        ids.add(u); p = ue + 7
      }
      val map = HashMap<Int, String>()
      val m = minOf(idxs.size, ids.size)
      for (i in 0 until m) map[idxs[i]] = ids[i]
      var vp: ByteArray? = null
      try {
        val vk = seg.indexOf("visual_params")
        if (vk >= 0) {
          val av = seg.indexOf("<array>", vk)
          val ae = if (av >= 0 && av - vk < 400) seg.indexOf("</array>", av) else -1
          if (av >= 0 && ae > av && ae - av < 8192) {
            val arr = seg.substring(av, ae)
            val nums = ArrayList<Byte>()
            var q = 0
            while (nums.size < 256) {
              val si = arr.indexOf("<integer>", q)
              if (si < 0) break
              val se = arr.indexOf("</integer>", si)
              if (se < 0) break
              val v = arr.substring(si + 9, se).trim().toIntOrNull() ?: break
              nums.add(v.coerceIn(0, 255).toByte()); q = se + 10
            }
            if (nums.size >= 200) vp = ByteArray(nums.size) { nums[it] }
          }
          if (vp == null) {
            val bv = seg.indexOf("<binary>", vk)
            if (bv >= 0 && bv - vk < 400) {
              val be = seg.indexOf("</binary>", bv)
              if (be > bv && be - bv < 4096) {
                val raw = seg.substring(bv + 8, be).trim()
                if (raw.isNotEmpty()) {
                  val dec = try { android.util.Base64.decode(raw, android.util.Base64.DEFAULT) } catch(_: Throwable) { null }
                  if (dec != null && dec.size >= 200) vp = dec
                }
              }
            }
          }
        }
      } catch(_: Throwable) {}
      if (map.isEmpty() && vp == null) 0 else acceptBakedTextures(map, vp)
    } catch(_: Throwable) { 0 }
  }
  fun accept(payload: ByteArray): String? {
    return try {
      var o = 0
      if (payload.size < 19) { try { acceptFail++ } catch(_: Throwable) {}; return null }
      val id = uuidString(payload, o)
      o += 16
      val trial = (payload[o].toInt() and 0xFF) != 0
      o++

      if (o + 2 > payload.size) { try { acceptFail++ } catch(_: Throwable) {}; return null }
      val teLen = u16(payload, o)
      o += 2
      if (teLen < 0 || o + teLen > payload.size) { try { acceptFail++ } catch(_: Throwable) {}; return null }
      val te = payload.copyOfRange(o, o + teLen)
      o += teLen

      var vp = ByteArray(0)
      if (o < payload.size) {
        val n = payload[o].toInt() and 0xFF
        o++
        if (n <= payload.size - o) {
          vp = payload.copyOfRange(o, o + n)
          o += n
        } else {
          o--
        }
      }

      var appVersion = 0
      var cof = 0
      var flags = 0L
      if (o < payload.size) {
        val blocks = payload[o].toInt() and 0xFF
        if (blocks in 0..8 && o + 1 + blocks * 9 <= payload.size) {
          o++
          if (blocks > 0) {
            appVersion = payload[o].toInt() and 0xFF
            o++
            cof = i32(payload, o)
            o += 4
            flags = i32u(payload, o)
            o += 4
          }
        }
      }

      var hx = 0f
      var hy = 0f
      var hz = 0f
      if (o < payload.size) {
        val blocks = payload[o].toInt() and 0xFF
        if (blocks in 0..2 && o + 1 + blocks * 12 <= payload.size) {
          o++
          if (blocks > 0) {
            hx = f32(payload, o); hy = f32(payload, o + 4); hz = f32(payload, o + 8)
            o += 12
          }
        }
      }

      val att = ArrayList<Attachment>()
      if (o < payload.size) {
        val blocks = payload[o].toInt() and 0xFF
        o++
        if (blocks in 0..32) {
          repeat(blocks) {
            if (o + 17 <= payload.size) {
              val aid = uuidString(payload, o)
              o += 16
              val point = payload[o].toInt() and 0xFF
              o++
              att.add(Attachment(aid, point))
            }
          }
        }
      }

      val parsedFaces = parseTextureEntryIds(te)
      // 7.79: guardar la appearance de CADA agente por separado (clave: su
      // UUID), para dibujar cada avatar con sus propias baked.
      try {
        synchronized(facesByAgent) {
          if (facesByAgent.size > 64) facesByAgent.clear()
          facesByAgent[id.trim().lowercase()] = parsedFaces
        }
      } catch(_: Throwable) {}
      // ...y solo reflejar en el singleton la del avatar PROPIO. Antes la
      // última appearance de cualquier avatar sobrescribía las baked del
      // avatar propio/cercano (y sus placeholders IMG_USE_BAKED_* se
      // aplicaban como texturas normales: la "textura bake").
      val ownId = try { LoginManager.Session.agentId } catch(_: Throwable) { "" }
      val isOwn = ownId.isBlank() || id.equals(ownId, ignoreCase = true)
      // 7.84 B4: la recepción se registra para TODOS los agentes (antes
      // lastRxMs solo se actualizaba para el propio, tras el early-return:
      // un avatar ajeno nunca dejaba marca y el bake parecía no llegar).
      val nowRx = System.currentTimeMillis()
      if (isOwn) lastRxMs = nowRx else lastRxOtherMs = nowRx
      if (!isOwn) {
        return "AVATAR-APP otro id=" + id.take(8) + " (guardado, no es el propio)"
      }
      avatarId = id
      isTrial = trial
      visualParams = vp
      appearanceVersion = appVersion
      cofVersion = cof
      appearanceFlags = flags
      hoverX = hx
      hoverY = hy
      hoverZ = hz
      textureEntryLength = teLen
      faces = parsedFaces
      attachments = att
      // 8.26 (punto 2): las baked recién llegadas por UDP entran a la cola
      // de texturas con máxima prioridad (tier 0 = primero) para que la
      // piel/ropa clásica se dibuje cuanto antes. Nunca lanza.
      try {
        val bakedIds = ArrayList<String>()
        for (face in intArrayOf(TEX_HEAD_BAKED, TEX_UPPER_BAKED, TEX_LOWER_BAKED, TEX_EYES_BAKED, TEX_SKIRT_BAKED, TEX_HAIR_BAKED)) {
          val id = if (face < parsedFaces.size) parsedFaces[face] else ""
          if (id.isNotBlank() && id != NULL_UUID && !isBakedPlaceholder(id)) bakedIds.add(id)
        }
        if (bakedIds.isNotEmpty()) TexFetch.requestVisible(bakedIds.distinct(), bakedIds.size)
      } catch (_: Throwable) {}
      // 7.84 B4: lastRxMs ya se actualizó arriba, antes del early-return
      // de los no-propios (antes solo llegaba aquí el propio).
      status()
    } catch (_: Throwable) {
      try { acceptFail++ } catch(_: Throwable) {}
      null
    }
  }

  private fun parseTextureEntryIds(data: ByteArray): List<String> {
    if (data.size < 16) return emptyList()
    val out = MutableList(32) { "" }
    var o = 0
    val defaultId = uuidString(data, o)
    for (i in out.indices) out[i] = defaultId
    o += 16

    fun readBitfield(): Long {
      var bits = 0L
      var width = 0
      while (o < data.size && width < 32) {
        val b = data[o].toInt() and 0xFF
        o++
        bits = (bits shl 7) or (b and 0x7F).toLong()
        width += 7
        if ((b and 0x80) == 0) break
      }
      return bits
    }

    while (o < data.size) {
      val bits = readBitfield()
      if (bits == 0L) break
      if (o + 16 > data.size) break
      val id = uuidString(data, o)
      o += 16
      for (face in 0 until 32) {
        if ((bits and (1L shl face)) != 0L) out[face] = id
      }
    }
    return out
  }

  private fun uuidString(data: ByteArray, off: Int): String {
    if (off < 0 || off + 16 > data.size) return ""
    return try {
      val bb = ByteBuffer.wrap(data, off, 16).order(ByteOrder.BIG_ENDIAN)
      UUID(bb.long, bb.long).toString()
    } catch (_: Throwable) { "" }
  }

  private fun u16(data: ByteArray, off: Int): Int =
    ByteBuffer.wrap(data, off, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

  private fun i32(data: ByteArray, off: Int): Int =
    ByteBuffer.wrap(data, off, 4).order(ByteOrder.LITTLE_ENDIAN).int

  private fun i32u(data: ByteArray, off: Int): Long =
    i32(data, off).toLong() and 0xFFFFFFFFL

  private fun f32(data: ByteArray, off: Int): Float =
    ByteBuffer.wrap(data, off, 4).order(ByteOrder.LITTLE_ENDIAN).float

  private const val NULL_UUID = "00000000-0000-0000-0000-000000000000"
}
