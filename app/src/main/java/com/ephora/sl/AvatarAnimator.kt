package com.ephora.sl

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 7.85 punto 6 — Animador del avatar (módulo NUEVO).
 *
 * Estado por agente + muestreo de pose + matrices de skinning.
 *
 * Flujo por frame (lo hace el integrador desde el hilo GL):
 *   AvatarAnimator.update(agentUuid, nowMs)   // reconcilia con AvatarAnimationState
 *   val pose = AvatarAnimator.samplePose(agentUuid, nowMs)  // null si no hay esqueleto
 *   val bones = AvatarAnimator.skinForPalette(pose, palette) // uJointVectors del shader
 *
 * MEZCLA POR PRIORIDAD DE JOINT (no por animación): cada joint de cada
 * animación tiene su propio joint_priority, que manda más que el
 * base_priority de la animación. Por joint y por canal (rot/pos por
 * separado, como Linkpoint AnimationData.kt: fArr/fArr2), las animaciones
 * activas se ordenan por joint_priority descendente y cada una toma
 * peso = restante * inFactor * outFactor; el restante se rellena con la
 * pose de reposo. Las rotaciones se acumulan como suma ponderada de
 * cuaterniones (con flip de hemisferio contra el reposo) y se normalizan
 * al final (nlerp por acumulación, igual que Linkpoint); las posiciones
 * son absolutas en el marco del padre y se mezclan linealmente.
 *
 * TEMPORIZACIÓN (transcripción fiel de Linkpoint AnimationData.kt:
 * getInAnimationTime / getInFactor / getOutFactor / cubicStep, que a su vez
 * siguen al visor oficial): loop envuelve entre loop_in y loop_out; al
 * parar, la animación termina su iteración y hace ease-out; el peso
 * efectivo es inFactor * outFactor. La rama loop+parada de getOutFactor
 * es una transcripción directa SIN verificación en vivo (caso raro).
 *
 * mPelvis: sus pos keys son absolutas en el marco del avatar (no relativas
 * al padre). El offset respecto al reposo se aplica como traslación de la
 * raíz y se limita a ±0.5 m por eje (plan §3.5); si se limita, se registra
 * pelvisClamped para el debug. Los joints no-pelvis usan sus pos keys como
 * posición absoluta en el marco del padre.
 *
 * hand_pose se parsea en AnimParser pero NO se aplica en 7.85 (las manos
 * son huesos; la pose de mano es un enum que el visor aplica sobre los
 * dedos y no está mapeado todavía).
 *
 * Los arrays de PoseResult son REUTILIZADOS por agente (no se retienen
 * entre frames sin copiar). Nunca lanza excepciones.
 */
object AvatarAnimator {

  /** Límite del offset de pelvis aplicado (m, por eje). */
  const val PELVIS_CLAMP = 0.5f

  /** Resultado de una pose muestreada (marco SL; convertir con skinForPalette). */
  data class PoseResult(
    /** Matrices de skinning, 16 floats por hueso, column-major, marco SL. */
    val skin: FloatArray,
    /** Offset de pelvis aplicado respecto al reposo (x,y,z), marco SL. */
    val pelvisOffset: FloatArray,
    val pelvisClamped: Boolean,
    val activeAnims: Int,
    val animIds: List<String>,
    val sampleMs: Long
  )

  private class RunningAnim(
    val animId: String,
    var seqId: Int,
    var data: AnimParser.AnimData?,
    val startMs: Long,
    var stopMs: Long = -1L,
    /** jointMap[hueso] = índice del joint en data.joints, o -1. Se construye al cargar data. */
    var jointMap: IntArray? = null
  )

  private class AgentAnim(val agentUuid: String) {
    val running = ArrayList<RunningAnim>()
    var world: FloatArray = FloatArray(0)
    var skin: FloatArray = FloatArray(0)
    var localRot: Array<FloatArray> = emptyArray()
    var localPos: Array<FloatArray> = emptyArray()
    var lastPose: PoseResult? = null
    var nPoses = 0L
  }

  private val lock = Any()
  private val agents = LinkedHashMap<String, AgentAnim>()
  private var restRot: Array<FloatArray>? = null
  private var restPos: Array<FloatArray>? = null
  @Volatile private var nStarted = 0L
  @Volatile private var nStopped = 0L
  @Volatile private var nDropped = 0L
  @Volatile private var nPelvisClamped = 0L

  private fun agentState(agentUuid: String): AgentAnim {
    val key = agentUuid.lowercase()
    synchronized(lock) {
      val existing: AgentAnim? = agents[key]
      if (existing != null) return existing
      val created = AgentAnim(key)
      agents[key] = created
      if (agents.size > 64) {
        val oldest = agents.entries.minByOrNull { it.value.lastPose?.sampleMs ?: 0L }?.key
        if (oldest != null && oldest != key) agents.remove(oldest)
      }
      return created
    }
  }

  private fun ensureRest() {
    if (restRot != null && restPos != null) return
    restRot = AvatarSkeleton.restRotations()
    restPos = AvatarSkeleton.restPositions()
  }

  private fun buildJointMap(data: AnimParser.AnimData): IntArray {
    val map = IntArray(AvatarSkeleton.boneCount) { -1 }
    for (ji in data.joints.indices) {
      val boneIdx = AvatarSkeleton.boneIndex(data.joints[ji].name)
      if (boneIdx >= 0) map[boneIdx] = ji
    }
    return map
  }

  // 7.93: UUIDs de animaciones por defecto del visor oficial
  // (indra/llcharacter/llanimationstates.cpp): el visor anima su
  // propio avatar en local; el sim no siempre manda su AvatarAnimation.
  const val ANIM_STAND = "2408fe9e-df1d-1d7d-f4ff-1384fa7b350f"
  const val ANIM_WALK = "6ed24bd8-91aa-4b12-ccc7-c97c857ab4e0"
  const val ANIM_SIT = "1a5fe8ac-a804-8a5d-7cbd-56bd83184568"
  // 7.93: último modo local del avatar propio (para SELF-ANIM).
  @Volatile private var lastSelfFallback = "-"

  /**
   * Reconcilia las animaciones en curso con lo último recibido por UDP.
   * Se llama una vez por frame y agente visible (hilo GL). No lanza.
   * 7.93: seatedSelf indica si el avatar propio va sentado (va en su
   * rec: parentId != 0); activa SIT local si el sim no manda la suya.
   */
  fun update(agentUuid: String, nowMs: Long, seatedSelf: Boolean = false) {
    if (!AvatarSkeleton.ready || agentUuid.isEmpty()) return
    val state = agentState(agentUuid)
    val rx = try { AvatarAnimationState.animsFor(agentUuid) } catch (_: Throwable) { emptyList() }
    // 7.93: fallback local SOLO del avatar propio (el visor oficial lo
    // anima en local: el sim no siempre manda su AvatarAnimation y sin
    // esto el propio queda en T). STAND quieto, WALK en movimiento, SIT
    // sentado. Con datos frescos del sim no se toca nada.
    val ownId = try { LoginManager.Session.agentId } catch (_: Throwable) { "" }
    val isSelf = ownId.isNotBlank() && agentUuid.equals(ownId, ignoreCase = true)
    val lastRx = try { AvatarAnimationState.lastRxMs(agentUuid) } catch (_: Throwable) { 0L }
    val rxStale = lastRx == 0L || System.currentTimeMillis() - lastRx > 15_000L
    var fbId = ""
    if (isSelf && (rx.isEmpty() || rxStale)) {
      val moving = try { (AgentLoop.lastMovementFlags and 0x0F) != 0 } catch (_: Throwable) { false }
      if (seatedSelf) fbId = ANIM_SIT
      if (fbId.isEmpty() && moving) fbId = ANIM_WALK
      if (fbId.isEmpty()) fbId = ANIM_STAND
    }
    try { if (isSelf) lastSelfFallback = if (fbId.isEmpty()) "sim" else fbId.take(8) } catch (_: Throwable) {}
    // 7.93: si el sim ya listaba esta misma animación (aunque obsoleta),
    // se conserva su seqId para no reiniciarla al entrar el fallback.
    var fbSeq = 1
    if (fbId.isNotEmpty()) fbSeq = try { rx.firstOrNull { it.animId.equals(fbId, ignoreCase = true) }?.seqId ?: 1 } catch (_: Throwable) { 1 }
    val eff: List<AvatarAnimationState.RxAnim> = if (fbId.isNotEmpty()) listOf(AvatarAnimationState.RxAnim(fbId, fbSeq)) else rx
    val rxById = HashMap<String, AvatarAnimationState.RxAnim>()
    for (a in eff) rxById[a.animId.lowercase()] = a
    // Arrancar las nuevas (o reiniciar si cambió el seqId).
    for (a in eff) {
      val key = a.animId.lowercase()
      val existing: RunningAnim? = state.running.firstOrNull { it.animId == key }
      if (existing == null) {
        val data: AnimParser.AnimData? = try { AnimAssetFetcher.get(key) } catch (_: Throwable) { null }
        if (data == null) {
          if (try { AnimAssetFetcher.failed(key) } catch (_: Throwable) { false }) continue
          try { AnimAssetFetcher.request(key) } catch (_: Throwable) {}
        }
        val ra = RunningAnim(key, a.seqId, data, nowMs)
        if (data != null) ra.jointMap = buildJointMap(data)
        state.running.add(ra)
        nStarted++
      } else if (existing.seqId != a.seqId) {
        // El sim reinició la misma animación: volver a empezar.
        val data: AnimParser.AnimData? = existing.data
          ?: try { AnimAssetFetcher.get(key) } catch (_: Throwable) { null }
        val restarted = RunningAnim(key, a.seqId, data, nowMs)
        if (data != null) restarted.jointMap = buildJointMap(data)
        state.running.remove(existing)
        state.running.add(restarted)
        nStarted++
      } else {
        // Sigue activa: si estaba parada, reanudar (el sim la volvió a listar).
        if (existing.stopMs >= 0L) {
          existing.stopMs = -1L
        }
        // Datos que llegaron tarde.
        if (existing.data == null) {
          val data: AnimParser.AnimData? = try { AnimAssetFetcher.get(key) } catch (_: Throwable) { null }
          if (data != null) {
            existing.data = data
            existing.jointMap = buildJointMap(data)
          }
        }
      }
    }
    // Parar las que ya no lista el sim.
    for (ra in state.running) {
      if (!rxById.containsKey(ra.animId) && ra.stopMs < 0L) {
        ra.stopMs = nowMs
        nStopped++
      }
    }
    // Soltar las paradas con peso 0 y las pendientes agotadas.
    val it = state.running.iterator()
    while (it.hasNext()) {
      val ra = it.next()
      val data: AnimParser.AnimData? = ra.data
      if (data == null) {
        if (nowMs - ra.startMs > 30_000L || try { AnimAssetFetcher.failed(ra.animId) } catch (_: Throwable) { false }) {
          it.remove()
          nDropped++
        }
        continue
      }
      if (ra.stopMs >= 0L) {
        val f = (nowMs - ra.startMs).toFloat() / 1000f
        val f2 = (nowMs - ra.stopMs).toFloat() / 1000f
        if (weight(data, f, f2) <= 0.001f) {
          it.remove()
          nDropped++
        }
      }
    }
  }

  /** Peso efectivo de una animación (inFactor * outFactor), en [0,1]. */
  fun weight(data: AnimParser.AnimData, f: Float, f2: Float): Float {
    return inFactor(data, f) * outFactor(data, f, f2)
  }

  /** Tiempo dentro de la animación (s), con loop entre loopIn y loopOut. */
  fun inAnimationTime(data: AnimParser.AnimData, f: Float, f2: Float): Float {
    if (!data.loop) return min(f, data.duration)
    if (f < data.loopIn) return f
    if (f2 < 0f) {
      return if (data.loopOut > data.loopIn) {
        data.loopIn + (f - data.loopIn) % (data.loopOut - data.loopIn)
      } else {
        data.loopIn
      }
    }
    val f3: Float = if (data.loopOut > data.loopIn) {
      val stopT = f - f2
      (stopT - floor((stopT - data.loopIn) / (data.loopOut - data.loopIn)) * (data.loopOut - data.loopIn)) + f2
    } else {
      data.loopOut + f2
    }
    return min(f3, data.duration)
  }

  /** Factor de entrada (ease-in con cubicStep). */
  fun inFactor(data: AnimParser.AnimData, f: Float): Float {
    if (f >= data.easeIn || data.easeIn < 0.001f) return 1f
    val v = AnimMath.cubicStep(f / data.easeIn)
    return if (v > 1f) 1f else v
  }

  /** Factor de salida (ease-out; 1 mientras no se para o no llega al final). */
  fun outFactor(data: AnimParser.AnimData, f: Float, f2: Float): Float {
    if (f2 >= 0f) {
      if (!data.loop) {
        var stop = f2
        val f4 = f - (data.duration - data.easeOut)
        if (f4 > 0f) stop = max(f2, f4)
        return outFactorSingle(data, stop)
      } else if (data.loopOut >= data.duration) {
        return outFactorSingle(data, f2)
      } else {
        val f3 = f - f2
        val endPoint: Float = if (data.loopOut > data.loopIn) {
          floor((f3 - data.loopIn) / (data.loopOut - data.loopIn)) * (data.loopOut - data.loopIn) +
            data.loopIn + data.duration
        } else {
          data.duration + f3
        }
        return outFactorSingle(data, f - max(endPoint - data.easeOut, f3))
      }
    } else if (data.loop) {
      return 1f
    } else {
      val f3 = f - (data.duration - data.easeOut)
      return if (f3 >= 0f) outFactorSingle(data, f3) else 1f
    }
  }

  private fun outFactorSingle(data: AnimParser.AnimData, x: Float): Float {
    if (x < 0f) return 1f
    if (data.easeOut < 0.001f) return 0f
    val v = AnimMath.cubicStep(1f - x / data.easeOut)
    return if (v < 0f) 0f else v
  }

  /**
   * Muestrea la pose del agente en nowMs. Devuelve null si el esqueleto no
   * está cargado. Con ninguna animación activa devuelve la pose de reposo
   * (skin = identidad por hueso). Los arrays del PoseResult se reutilizan
   * por agente: copiarlos si hay que retenerlos más allá del frame.
   */
  fun samplePose(agentUuid: String, nowMs: Long): PoseResult? {
    if (!AvatarSkeleton.ready || agentUuid.isEmpty()) return null
    ensureRest()
    val cachedRestRot: Array<FloatArray> = restRot ?: return null
    val cachedRestPos: Array<FloatArray> = restPos ?: return null
    val state = agentState(agentUuid)
    val n = AvatarSkeleton.boneCount
    if (state.world.size != n * 16) {
      state.world = FloatArray(n * 16)
      state.skin = FloatArray(n * 16)
      state.localRot = Array(n) { FloatArray(4) }
      state.localPos = Array(n) { FloatArray(3) }
    }
    val localRot = state.localRot
    val localPos = state.localPos
    val pelvisIdx = AvatarSkeleton.pelvisIndex()

    // Animaciones activas con su peso y su tiempo interno.
    val activeCount = state.running.size
    val activeIdx = IntArray(activeCount)
    val activeWeight = FloatArray(activeCount)
    val activeTime = FloatArray(activeCount)
    var nActive = 0
    for (i in 0 until activeCount) {
      val ra = state.running[i]
      val data: AnimParser.AnimData? = ra.data
      if (data == null || ra.jointMap == null) continue
      val f = (nowMs - ra.startMs).toFloat() / 1000f
      val f2 = if (ra.stopMs < 0L) -1f else (nowMs - ra.stopMs).toFloat() / 1000f
      val w = weight(data, f, f2)
      if (w <= 0.001f) continue
      activeIdx[nActive] = i
      activeWeight[nActive] = w
      activeTime[nActive] = inAnimationTime(data, f, f2)
      nActive++
    }

    val tmpQ = FloatArray(4)
    val tmpP = FloatArray(3)
    val accQ = FloatArray(4)
    val accP = FloatArray(3)
    val order = IntArray(maxOf(8, nActive))
    var pelvisOffsetX = 0f
    var pelvisOffsetY = 0f
    var pelvisOffsetZ = 0f
    var pelvisClamped = false

    for (b in 0 until n) {
      val restQ = cachedRestRot[b]
      val restP = cachedRestPos[b]
      // Contribuidores de este hueso, ordenados por joint_priority desc.
      var cCount = 0
      for (a in 0 until nActive) {
        val ra = state.running[activeIdx[a]]
        val jm: IntArray = ra.jointMap ?: continue
        val ji = if (b < jm.size) jm[b] else -1
        if (ji < 0) continue
        if (cCount < order.size) order[cCount++] = a
      }
      // Ordenación por burbuja (nActive es pequeño, típicamente 1-3).
      for (i in 0 until cCount) {
        for (j in i + 1 until cCount) {
          val raI = state.running[activeIdx[order[i]]]
          val raJ = state.running[activeIdx[order[j]]]
          val priI = raI.data?.joints?.getOrNull(raI.jointMap?.get(b) ?: -1)?.priority ?: 0
          val priJ = raJ.data?.joints?.getOrNull(raJ.jointMap?.get(b) ?: -1)?.priority ?: 0
          if (priJ > priI) {
            val t = order[i]; order[i] = order[j]; order[j] = t
          }
        }
      }
      // Canal de rotación.
      var remR = 1f
      var totR = 0f
      accQ[0] = 0f; accQ[1] = 0f; accQ[2] = 0f; accQ[3] = 0f
      for (c in 0 until cCount) {
        val a = order[c]
        val ra = state.running[activeIdx[a]]
        val data: AnimParser.AnimData? = ra.data
        if (data == null) continue
        val ji = ra.jointMap?.get(b) ?: -1
        if (ji < 0) continue
        val w = remR * activeWeight[a]
        if (w <= 0f) continue
        if (!data.rotAt(ji, activeTime[a], tmpQ)) continue
        // Flip de hemisferio contra el reposo (referencia estable).
        val dot = tmpQ[0] * restQ[0] + tmpQ[1] * restQ[1] + tmpQ[2] * restQ[2] + tmpQ[3] * restQ[3]
        val s = if (dot < 0f) -1f else 1f
        accQ[0] += w * s * tmpQ[0]
        accQ[1] += w * s * tmpQ[1]
        accQ[2] += w * s * tmpQ[2]
        accQ[3] += w * s * tmpQ[3]
        totR += w
        remR -= w
      }
      val restWR = (1f - totR).coerceAtLeast(0f)
      localRot[b][0] = accQ[0] + restWR * restQ[0]
      localRot[b][1] = accQ[1] + restWR * restQ[1]
      localRot[b][2] = accQ[2] + restWR * restQ[2]
      localRot[b][3] = accQ[3] + restWR * restQ[3]
      AnimMath.quatNormalize(localRot[b])
      // Canal de posición (absoluta en el marco del padre; mPelvis en el del avatar).
      var remP = 1f
      var totP = 0f
      accP[0] = 0f; accP[1] = 0f; accP[2] = 0f
      for (c in 0 until cCount) {
        val a = order[c]
        val ra = state.running[activeIdx[a]]
        val data: AnimParser.AnimData? = ra.data
        if (data == null) continue
        val ji = ra.jointMap?.get(b) ?: -1
        if (ji < 0) continue
        val w = remP * activeWeight[a]
        if (w <= 0f) continue
        if (!data.posAt(ji, activeTime[a], tmpP)) continue
        accP[0] += w * tmpP[0]
        accP[1] += w * tmpP[1]
        accP[2] += w * tmpP[2]
        totP += w
        remP -= w
      }
      val restWP = (1f - totP).coerceAtLeast(0f)
      var px = accP[0] + restWP * restP[0]
      var py = accP[1] + restWP * restP[1]
      var pz = accP[2] + restWP * restP[2]
      if (b == pelvisIdx) {
        // El offset de pelvis se limita a ±0.5 m por eje (plan §3.5).
        val ox = (px - restP[0]).coerceIn(-PELVIS_CLAMP, PELVIS_CLAMP)
        val oy = (py - restP[1]).coerceIn(-PELVIS_CLAMP, PELVIS_CLAMP)
        val oz = (pz - restP[2]).coerceIn(-PELVIS_CLAMP, PELVIS_CLAMP)
        if (ox != px - restP[0] || oy != py - restP[1] || oz != pz - restP[2]) {
          pelvisClamped = true
          nPelvisClamped++
        }
        px = restP[0] + ox
        py = restP[1] + oy
        pz = restP[2] + oz
        pelvisOffsetX = ox
        pelvisOffsetY = oy
        pelvisOffsetZ = oz
      }
      localPos[b][0] = px
      localPos[b][1] = py
      localPos[b][2] = pz
    }

    AvatarSkeleton.computeWorldMatrices(localRot, localPos, state.world)
    AvatarSkeleton.skinMatrices(state.world, state.skin)
    state.nPoses++
    val ids = ArrayList<String>(nActive)
    for (a in 0 until nActive) ids.add(state.running[activeIdx[a]].animId.take(8))
    val pose = PoseResult(
      skin = state.skin,
      pelvisOffset = floatArrayOf(pelvisOffsetX, pelvisOffsetY, pelvisOffsetZ),
      pelvisClamped = pelvisClamped,
      activeAnims = nActive,
      animIds = ids,
      sampleMs = nowMs
    )
    state.lastPose = pose
    return pose
  }

  /**
   * Extrae de la pose las matrices de la paleta de una malla y las convierte
   * a joint-vectors del shader (marco del renderer). Igual que
   * MeshRiggingData.UpdateRiggedMatrices en Lumiya: cada matriz 4x4
   * column-major se empaqueta como sus filas 0, 1 y 2
   * ([m0,m4,m8,m12, m1,m5,m9,m13, m2,m6,m10,m14], 12 floats por hueso).
   * Escribe en [out] (palette.size*12 floats); si [out] es null, reserva
   * uno nuevo. Devuelve [out].
   */
  private val paletteScratch = FloatArray(16)
  private fun packRows(m16: FloatArray, mOff: Int, out: FloatArray, outOff: Int) {
    out[outOff] = m16[mOff]; out[outOff + 1] = m16[mOff + 4]; out[outOff + 2] = m16[mOff + 8]; out[outOff + 3] = m16[mOff + 12]
    out[outOff + 4] = m16[mOff + 1]; out[outOff + 5] = m16[mOff + 5]; out[outOff + 6] = m16[mOff + 9]; out[outOff + 7] = m16[mOff + 13]
    out[outOff + 8] = m16[mOff + 2]; out[outOff + 9] = m16[mOff + 6]; out[outOff + 10] = m16[mOff + 10]; out[outOff + 11] = m16[mOff + 14]
  }
  fun skinForPalette(pose: PoseResult, palette: IntArray, out: FloatArray?): FloatArray {
    val result: FloatArray = if (out != null && out.size == palette.size * 12) out else FloatArray(palette.size * 12)
    for (i in palette.indices) {
      val bone = palette[i]
      AvatarSkeleton.toRendererSpace(pose.skin, bone * 16, paletteScratch, 0)
      packRows(paletteScratch, 0, result, i * 12)
    }
    return result
  }

  /**
   * 8.15 — Matrices de skinning para una malla riggeada (ropa/pelo mesh).
   * bones[p] = hueso del esqueleto de la entrada p de la paleta;
   * corr[p] = bindMundoEphora(bone) * invBindMesh(joint) precalculada en
   * la decodificación (corrige la diferencia entre el bind del modelador
   * y el del XML; si el mesh trae el bind del esqueleto SL, corr es
   * identidad y equivale a skinForPalette). M = skin_b * corr_p en marco
   * SL, convertida al marco del renderer. Si corr no cuadra (tamaño),
   * esa entrada cae a skinForPalette (corr = identidad).
   * 8.20: salida en joint-vectors (12 floats por hueso, como
   * skinForPalette): lo que sube a uJointVectors con glUniform4fv.
   */
  private val meshScratch = FloatArray(16)
  fun skinForMesh(pose: PoseResult, bones: IntArray, corr: FloatArray, out: FloatArray?): FloatArray {
    val result: FloatArray = if (out != null && out.size == bones.size * 12) out else FloatArray(bones.size * 12)
    val corrOk = corr.size == bones.size * 16
    for (i in bones.indices) {
      val bone = bones[i]
      if (corrOk) {
        try {
          // M = skin_b * corr_p (marco SL); luego al marco del renderer.
          AnimMath.multiplyMM(meshScratch, 0, pose.skin, bone * 16, corr, i * 16)
          AvatarSkeleton.toRendererSpace(meshScratch, 0, paletteScratch, 0)
          packRows(paletteScratch, 0, result, i * 12)
        } catch (_: Throwable) {
          try {
            AvatarSkeleton.toRendererSpace(pose.skin, bone * 16, paletteScratch, 0)
            packRows(paletteScratch, 0, result, i * 12)
          } catch (_: Throwable) {}
        }
      } else {
        try {
          AvatarSkeleton.toRendererSpace(pose.skin, bone * 16, paletteScratch, 0)
          packRows(paletteScratch, 0, result, i * 12)
        } catch (_: Throwable) {}
      }
    }
    return result
  }

  /** true si el agente tiene al menos una animación con peso > 0 ahora mismo. */
  fun hasActiveAnim(agentUuid: String): Boolean {
    val state = try { agentState(agentUuid) } catch (_: Throwable) { return false }
    for (ra in state.running) {
      val data = ra.data ?: continue
      val now = System.currentTimeMillis()
      val f = (now - ra.startMs).toFloat() / 1000f
      val f2 = if (ra.stopMs < 0L) -1f else (now - ra.stopMs).toFloat() / 1000f
      if (weight(data, f, f2) > 0.001f) return true
    }
    return false
  }

  fun reset(agentUuid: String) {
    synchronized(lock) { agents.remove(agentUuid.lowercase()) }
  }

  fun resetAll() {
    synchronized(lock) { agents.clear() }
    nStarted = 0L; nStopped = 0L; nDropped = 0L; nPelvisClamped = 0L
  }

  // 7.93: modo local del avatar propio para el reporte (no toca
  // el formato de ANIM-POSE: línea nueva SELF-ANIM).
  fun selfFallbackLine(): String {
    return try {
      val ownId = try { LoginManager.Session.agentId } catch (_: Throwable) { "" }
      val active = try { ownId.isNotBlank() && hasActiveAnim(ownId) } catch (_: Throwable) { false }
      "SELF-ANIM modo=" + lastSelfFallback + " activo=" + (if (active) "si" else "no")
    } catch(_: Throwable) { "SELF-ANIM error" }
  }

  fun status(): String {
    var active = 0
    var poses = 0L
    var last = "-"
    var lastAnims = ""
    synchronized(lock) {
      for ((_, st) in agents) {
        poses += st.nPoses
        val lp = st.lastPose
        if (lp != null && lp.activeAnims > 0) {
          active++
          last = st.agentUuid.take(8)
          lastAnims = lp.animIds.joinToString(",")
        }
      }
    }
    return "ANIM-POSE agents=" + agentCount() + " active=" + active +
      " poses=" + poses + " started=" + nStarted + " stopped=" + nStopped +
      " dropped=" + nDropped + " pelvisClamp=" + nPelvisClamped +
      " last=" + last + (if (lastAnims.isEmpty()) "" else " [" + lastAnims + "]")
  }

  private fun agentCount(): Int {
    synchronized(lock) { return agents.size }
  }
}
