package com.ephora.sl

import android.util.Log
import kotlin.math.sqrt

/**
 * 7.85 punto 6 — Parser del formato de animación de Second Life (.anim,
 * LLKeyframeMotion). Módulo NUEVO.
 *
 * FORMATO VERIFICADO 2026-12-09 contra 3 fuentes independientes:
 *   1. Visor oficial, indra/llcharacter/llkeyframemotion.cpp
 *      LLKeyframeMotion::deserialize() (~L2296): versión U16, sub-versión
 *      U16, base_priority S32, duration F32, emote_name (string con
 *      terminador NUL), loop_in F32, loop_out F32, loop S32, ease_in F32,
 *      ease_out F32, hand_pose U32, num_joints U32; por joint: nombre
 *      (NUL), joint_priority S32, num_rot_keys S32, keys de rotación
 *      (tiempo U16, x/y/z U16), num_pos_keys S32, keys de posición
 *      (tiempo U16, x/y/z U16), num_constraints S32.
 *   2. scripts/content_tools/anim_tool.py (traducción Python del mismo
 *      deserialize): U16_to_F32(ival, lower, upper) =
 *      lower + ival/65535*(upper-lower), con snap a cero si |v| <
 *      (upper-lower)/65535; strings NUL-terminadas; LL_MAX_PELVIS_OFFSET=5.0.
 *   3. Hexdump de 118 .anim REALES (Linkpoint assets/anims/): 117/118
 *      parsean exactamente hasta EOF con este layout; el restante
 *      (9b0c1c4e-8ac7-7969-1494-28c874c4f668, Express_Toothsmile) tiene
 *      11 constraints de 86 B cada una y también parsea hasta EOF.
 *
 * DISCREPANCIA U16 vs F32 — RESUELTA: el formato F32 solo existe en la rama
 * `old_version` (versión 0, sub-versión 1) de deserialize() y en el parser
 * obsoleto AnimationSystem.kt de Linkpoint. TODOS los .anim reales del
 * contenido de SL usan la variante U16 (versión 1). Este parser solo acepta
 * versión 1 y devuelve null para versión 0.
 *
 * Dos reglas del visor oficial que se replican aquí:
 *   - constraints: si num_constraints > 10 (o < 0) se IGNORAN (aviso, no
 *     error); si es 0..10 se leen y se descartan (86 B cada una). En 7.85
 *     los constraints no se aplican (solo se validan los bytes).
 *   - w del cuaternión NO viene en el archivo: se reconstruye como
 *     +sqrt(1-x²-y²-z²), igual que en los LLQuaternion del protocolo UDP.
 *
 * Reglas de seguridad: lector con comprobación de límites en cada lectura;
 * cualquier truncado o valor fuera de rango devuelve null (nunca lanza, nunca
 * cuelga el hilo de RX ni el de GL). El llamador registra el fallo por debug.
 *
 * NO implementa visualParams, morphs ni constraints (después de 7.85).
 */
object AnimParser {

  private const val TAG = "EphoraAnimParser"

  /** Máxima duración aceptada (s). El visor oficial rechaza duration >
   *  MAX_ANIM_DURATION; el valor exacto no se verificó, 120 s es un tope
   *  generoso documentado como no verificado. */
  const val MAX_DURATION_S = 120f
  /** Máximo de joints por animación (el visor oficial rechaza 0 y >
   *  LL_CHARACTER_MAX_ANIMATED_JOINTS; el tope exacto no se verificó). */
  const val MAX_JOINTS = 512
  /** Máximo de keys por joint y canal (tope de cordura, no del protocolo). */
  const val MAX_KEYS_PER_JOINT = 65535
  /** LL_MAX_PELVIS_OFFSET (llkeyframemotion.cpp, lljoint.h): ±5 m. */
  const val MAX_PELVIS_OFFSET = 5.0f
  /** Tamaño de un constraint serializado: 86 B. */
  const val CONSTRAINT_BYTES = 86

  data class RotKey(val time: Float, val quat: FloatArray) // quat (x,y,z,w)
  data class PosKey(val time: Float, val pos: FloatArray)  // pos (x,y,z), marco SL
  data class AnimJoint(
    val name: String,
    val priority: Int,
    val rotKeys: List<RotKey>,
    val posKeys: List<PosKey>
  )

  data class AnimData(
    val uuid: String,
    val basePriority: Int,
    val duration: Float,
    val emoteName: String,
    val loopIn: Float,
    val loopOut: Float,
    val loop: Boolean,
    val easeIn: Float,
    val easeOut: Float,
    val handPose: Int,
    val joints: List<AnimJoint>,
    /** true si el archivo traía > 10 constraints y se ignoraron (regla oficial). */
    val constraintsIgnored: Boolean,
    /** Bytes consumidos del archivo (para el diagnóstico). */
    val parsedBytes: Int
  ) {
    /** Índice del joint por nombre, o -1. */
    fun jointIndex(name: String): Int {
      for (i in joints.indices) if (joints[i].name == name) return i
      return -1
    }

    /**
     * Rotación muestreada en el tiempo t (s, dentro de [0, duration]).
     * Interpolación slerp entre keys; fuera de rango se sujeta al primer/
     * último key. Devuelve false si el joint no tiene keys de rotación.
     */
    fun rotAt(jointIdx: Int, t: Float, out: FloatArray): Boolean {
      val keys = joints.getOrNull(jointIdx)?.rotKeys ?: return false
      if (keys.isEmpty()) return false
      if (keys.size == 1 || t <= keys[0].time) {
        keys[0].quat.copyInto(out, 0, 0, 4)
        return true
      }
      val last = keys[keys.size - 1]
      if (t >= last.time) {
        last.quat.copyInto(out, 0, 0, 4)
        return true
      }
      var i = 1
      while (i < keys.size && keys[i].time < t) i++
      val k0 = keys[i - 1]
      val k1 = keys[i]
      val span = k1.time - k0.time
      val f = if (span > 1e-6f) ((t - k0.time) / span).coerceIn(0f, 1f) else 0f
      AnimMath.slerp(k0.quat, k1.quat, f, out)
      return true
    }

    /**
     * Posición muestreada en el tiempo t. Las pos keys son ABSOLUTAS en el
     * marco del padre (no deltas), salvo mPelvis, que es absoluta en el marco
     * del avatar (mundo local). Interpolación lineal. Devuelve false si el
     * joint no tiene keys de posición.
     */
    fun posAt(jointIdx: Int, t: Float, out: FloatArray): Boolean {
      val keys = joints.getOrNull(jointIdx)?.posKeys ?: return false
      if (keys.isEmpty()) return false
      if (keys.size == 1 || t <= keys[0].time) {
        keys[0].pos.copyInto(out, 0, 0, 3)
        return true
      }
      val last = keys[keys.size - 1]
      if (t >= last.time) {
        last.pos.copyInto(out, 0, 0, 3)
        return true
      }
      var i = 1
      while (i < keys.size && keys[i].time < t) i++
      val k0 = keys[i - 1]
      val k1 = keys[i]
      val span = k1.time - k0.time
      val f = if (span > 1e-6f) ((t - k0.time) / span).coerceIn(0f, 1f) else 0f
      for (j in 0 until 3) out[j] = k0.pos[j] + (k1.pos[j] - k0.pos[j]) * f
      return true
    }
  }

  /** 7.95: motivo del último rechazo (siempre visible en ANIM-FETCH). */
  @Volatile var lastFailReason = "-"
    private set
  fun lastFail(): String = try { lastFailReason } catch(_: Throwable) { "-" }
  /** Lector little-endian con comprobación de límites. Nunca lanza. */
  private class Reader(val bytes: ByteArray) {
    var p = 0
    fun need(n: Int): Boolean = n >= 0 && p + n <= bytes.size
    fun u8(): Int {
      if (!need(1)) return -1
      return bytes[p++].toInt() and 0xFF
    }
    fun u16(): Int {
      if (!need(2)) return -1
      val v = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
      p += 2
      return v
    }
    fun s32(): Int {
      if (!need(4)) return 0
      val v = (bytes[p].toInt() and 0xFF) or
        ((bytes[p + 1].toInt() and 0xFF) shl 8) or
        ((bytes[p + 2].toInt() and 0xFF) shl 16) or
        (bytes[p + 3].toInt() shl 24)
      p += 4
      return v
    }
    fun u32(): Long {
      if (!need(4)) return -1L
      val v = s32().toLong() and 0xFFFFFFFFL
      return v
    }
    fun f32(): Float {
      if (!need(4)) return Float.NaN
      val bits = s32()
      return java.lang.Float.intBitsToFloat(bits)
    }
    /** String con terminador NUL; null si no hay NUL antes de EOF. */
    fun cstr(): String? {
      val start = p
      while (p < bytes.size && bytes[p].toInt() != 0) p++
      if (p >= bytes.size) return null
      val s = try { String(bytes, start, p - start, Charsets.UTF_8) } catch (_: Throwable) { return null }
      p++ // saltar el NUL
      return s
    }
    fun skip(n: Int): Boolean {
      if (!need(n)) return false
      p += n
      return true
    }
  }

  /** U16_to_F32 oficial: lower + ival/65535*(upper-lower), snap a cero. */
  fun u16ToF32(u: Int, lower: Float, upper: Float): Float {
    val range = upper - lower
    val v = lower + u.toFloat() * (1f / 65535f) * range
    return if (kotlin.math.abs(v) < range * (1f / 65535f)) 0f else v
  }

  /**
   * Parsea un .anim completo. Devuelve null si el formato es inválido
   * (versión no soportada, truncado, valores fuera de rango). El `uuid` es
   * solo para el diagnóstico (no viene dentro del archivo).
   */
  fun parse(bytes: ByteArray, uuid: String): AnimData? {
    val r = Reader(bytes)
    // Versión U16 + sub-versión U16.
    val version = r.u16()
    val subVersion = r.u16()
    if (version < 0 || subVersion < 0) return fail(uuid, "truncado en versión")
    if (version == 0) return fail(uuid, "old_version F32 no soportado")
    if (version != 1 || (subVersion != 0 && subVersion != 1)) {
      return fail(uuid, "versión $version.$subVersion no soportada")
    }
    val basePriority = r.s32()
    val duration = r.f32()
    if (!duration.isFinite() || duration <= 0f || duration > MAX_DURATION_S) {
      return fail(uuid, "duración inválida $duration")
    }
    val emoteName = r.cstr() ?: return fail(uuid, "emote sin NUL")
    val loopIn = r.f32()
    val loopOut = r.f32()
    val loop = r.s32() != 0
    val easeInRaw = r.f32()
    val easeOutRaw = r.f32()
    if (!loopIn.isFinite() || !loopOut.isFinite() || !easeInRaw.isFinite() || !easeOutRaw.isFinite()) {
      return fail(uuid, "loop/ease no finitos")
    }
    if (easeInRaw < 0f || easeOutRaw < 0f) {
      return fail(uuid, "ease negativo in=" + easeInRaw + " out=" + easeOutRaw)
    }
    // 7.95: algunas animaciones traen ease mayor que la duración
    // (redondeo de autoría); se sujetan en vez de rechazar el .anim.
    var easeInV = easeInRaw
    var easeOutV = easeOutRaw
    if (easeInV > duration) easeInV = duration
    if (easeOutV > duration) easeOutV = duration
    val handPose = r.u32()
    // 7.95: hand_pose es máscara U32 sin tope oficial verificado (el
    // tope 1000 rechazaba .anim válidos); solo se exige lectura sana.
    if (handPose < 0L) return fail(uuid, "hand_pose truncado")
    val numJoints = r.s32()
    if (numJoints < 0 || numJoints > MAX_JOINTS) {
      return fail(uuid, "num_joints $numJoints")
    }
    val joints = ArrayList<AnimJoint>(numJoints)
    for (j in 0 until numJoints) {
      val name = r.cstr() ?: return fail(uuid, "joint $j sin nombre")
      val priority = r.s32()
      val numRot = r.s32()
      if (numRot < 0 || numRot > MAX_KEYS_PER_JOINT) return fail(uuid, "num_rot $numRot en $name")
      val rotKeys = ArrayList<RotKey>(numRot)
      for (k in 0 until numRot) {
        val t = r.u16()
        val x = r.u16(); val y = r.u16(); val z = r.u16()
        if (t < 0 || x < 0 || y < 0 || z < 0) return fail(uuid, "rot truncada en $name")
        val time = u16ToF32(t, 0f, duration)
        val fx = u16ToF32(x, -1f, 1f)
        val fy = u16ToF32(y, -1f, 1f)
        val fz = u16ToF32(z, -1f, 1f)
        // w reconstruida como +sqrt(1-x²-y²-z²) (igual que LLQuaternion en UDP).
        val w2 = 1f - fx * fx - fy * fy - fz * fz
        if (w2 < -0.01f) return fail(uuid, "quat fuera de norma en $name")
        val quat = floatArrayOf(fx, fy, fz, sqrt(if (w2 < 0f) 0f else w2))
        AnimMath.quatNormalize(quat)
        rotKeys.add(RotKey(time, quat))
      }
      val numPos = r.s32()
      if (numPos < 0 || numPos > MAX_KEYS_PER_JOINT) return fail(uuid, "num_pos $numPos en $name")
      val posKeys = ArrayList<PosKey>(numPos)
      for (k in 0 until numPos) {
        val t = r.u16()
        val x = r.u16(); val y = r.u16(); val z = r.u16()
        if (t < 0 || x < 0 || y < 0 || z < 0) return fail(uuid, "pos truncada en $name")
        val time = u16ToF32(t, 0f, duration)
        val px = u16ToF32(x, -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET)
        val py = u16ToF32(y, -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET)
        val pz = u16ToF32(z, -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET)
        posKeys.add(PosKey(time, floatArrayOf(px, py, pz)))
      }
      joints.add(AnimJoint(name, priority, rotKeys, posKeys))
    }
    // Constraints: el visor oficial los lee solo si 0..10; si hay más,
    // avisa y los ignora (sin leerlos). En 7.85 no se aplican.
    var constraintsIgnored = false
    if (r.need(4)) {
      val numConstraints = r.s32()
      if (numConstraints < 0) return fail(uuid, "num_constraints $numConstraints")
      if (numConstraints > 10) {
        constraintsIgnored = true
      } else if (numConstraints > 0) {
        if (!r.skip(numConstraints * CONSTRAINT_BYTES)) {
          return fail(uuid, "constraints truncados")
        }
      }
    }
    return AnimData(
      uuid = uuid,
      basePriority = basePriority,
      duration = duration,
      emoteName = emoteName,
      loopIn = loopIn,
      loopOut = loopOut,
      loop = loop,
      easeIn = easeInV,
      easeOut = easeOutV,
      handPose = handPose.toInt(),
      joints = joints,
      constraintsIgnored = constraintsIgnored,
      parsedBytes = r.p
    )
  }

  private fun fail(uuid: String, why: String): AnimData? {
    try { lastFailReason = uuid.take(8) + ": " + why.take(96) } catch (_: Throwable) {}
    try { Log.w(TAG, "parse $uuid: $why") } catch (_: Throwable) {}
    return null
  }

  /** Una línea de diagnóstico para el reporte (sin URLs ni datos sensibles). */
  fun describe(data: AnimData): String {
    return "ANIM-PARSE id=" + data.uuid.take(8) + " dur=" + "%.2f".format(data.duration) +
      " loop=" + (if (data.loop) "si" else "no") +
      " in=" + "%.2f".format(data.loopIn) + " out=" + "%.2f".format(data.loopOut) +
      " ease=" + "%.2f".format(data.easeIn) + "/" + "%.2f".format(data.easeOut) +
      " joints=" + data.joints.size +
      " emote=" + (if (data.emoteName.isEmpty()) "-" else data.emoteName) +
      (if (data.constraintsIgnored) " constraints=ignorados>10" else "") +
      " bytes=" + data.parsedBytes
  }
}
