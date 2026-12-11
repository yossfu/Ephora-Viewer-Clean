package com.ephora.sl

import android.content.Context
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 7.85 punto 6 — Esqueleto del avatar (módulo NUEVO, sin tocar archivos existentes).
 *
 * Parsea `assets/avatar/avatar_skeleton.xml` (el mismo archivo que el build
 * ya descarga en cada compilación y que ningún .kt leía hasta ahora) y ofrece:
 *   - la lista plana de huesos en pre-orden (133 huesos Bento, raíz mPelvis),
 *   - la "lista expandida" por malla .llm (regla oficial de
 *     LLAvatarJointMesh::setupJoint, indra/llappearance/llavatarjointmesh.cpp
 *     L624-711: recorrido DFS desde la raíz; por cada joint de piel se inserta
 *     su ancestro base más cercano y luego el joint; la lista es lo que
 *     indexa la parte entera del peso .llm),
 *   - matrices de bind (reposo) y sus inversas, FK y matrices de skinning
 *     M_skin = M_mundo_animada * M_mundo_reposo^-1,
 *   - conversión de coordenadas SL (x adelante, y izquierda, z arriba) al
 *     marco del renderer (x, z, -y).
 *
 * Fuentes verificadas 2026-12-09:
 *   - avatar_skeleton.xml (Kaleaon/Linkpoint, mismo URL del preBuild):
 *     <linden_skeleton num_bones="133" num_collision_volumes="26"
 *     version="2.0">, raíz mPelvis pos "0 0 1.067", pivot "0 0 1.067015",
 *     alias "hip avatar_mPelvis". Todas las `rot` vistas son cero.
 *   - La fórmula M_skin = M_anim * inv(M_rest) es la ecuación estándar de
 *     skinning y coincide con la del visor oficial hasta el truco de pivots
 *     (mRootToJointSkinOffset): con rotaciones de reposo cero, la rotación
 *     de reposo en mundo es identidad para todos los huesos, así que ambas
 *     formulaciones coinciden; la diferencia pivot-vs-pos es < 1 mm.
 *
 * NO implementa visualParams, morphs ni attachments (después de 7.85).
 * Nada de esto está probado en el teléfono todavía.
 */
object AvatarSkeleton {

  private const val TAG = "EphoraAvatarSkel"

  /** Un hueso del avatar_skeleton.xml. `children` son índices en [bones]. */
  data class Bone(
    val name: String,
    val index: Int,
    val parent: Int,
    val pos: FloatArray,      // posición de reposo, marco SL, relativa al padre
    val rot: FloatArray,      // rotación de reposo (Euler XYZ, radianes; hoy 0,0,0)
    val pivot: FloatArray,    // pivot del XML; se guarda, no se usa en 7.85
    val end: FloatArray,      // extremo del hueso; se guarda, no se usa en 7.85
    val support: String,      // "base" o "extended" (por defecto "base")
    val group: String,
    val aliases: List<String>,
    val children: MutableList<Int> = ArrayList()
  )

  @Volatile var ready = false
    private set
  /** Lista plana en pre-orden; bones[0] es la raíz (mPelvis). */
  var bones: List<Bone> = emptyList()
    private set
  var rootIndex = -1
    private set
  private val indexByName = HashMap<String, Int>()
  private val indexByAlias = HashMap<String, Int>()

  /** Matrices de bind en mundo (reposo), 16 floats por hueso, column-major. */
  private var bind: FloatArray = FloatArray(0)
  /** Inversas de [bind] (transformación rígida inversa). */
  private var invBind: FloatArray = FloatArray(0)

  /** Lista expandida por malla .llm (clave: nombre del asset .llm). */
  private val expandedByMesh = HashMap<String, IntArray>()

  /** Número de huesos del XML (133 en el archivo actual). */
  val boneCount: Int get() = bones.size
  fun boneIndex(name: String): Int = indexByName[name] ?: -1
  fun boneIndexByAlias(alias: String): Int = indexByAlias[alias] ?: -1
  fun boneName(index: Int): String = bones.getOrNull(index)?.name ?: "?"

  fun pelvisIndex(): Int = indexByName["mPelvis"] ?: -1
  fun pelvisRestPos(): FloatArray {
    val i = pelvisIndex()
    if (i < 0) return floatArrayOf(0f, 0f, 1.067f)
    return bones[i].pos.copyOf()
  }

  /**
   * Carga y parsea avatar_skeleton.xml desde assets/avatar/. Devuelve true
   * si el esqueleto quedó listo. Idempotente; el segundo llamado no re-parsea.
   * No lanza excepciones.
   */
  fun load(context: Context): Boolean {
    if (ready) return true
    return try {
      val parsed = parse(context.assets.open("avatar/avatar_skeleton.xml"))
      if (parsed == null) {
        Log.w(TAG, "load: parse devolvió null")
        false
      } else {
        bones = parsed
        indexByName.clear()
        indexByAlias.clear()
        for (b in bones) {
          indexByName[b.name] = b.index
          for (a in b.aliases) indexByAlias[a] = b.index
        }
        rootIndex = if (bones.isEmpty()) -1 else 0
        buildBind()
        expandedByMesh.clear()
        ready = true
        Log.w(TAG, "load: huesos=" + bones.size + " raíz=" + boneName(rootIndex))
        true
      }
    } catch (e: Throwable) {
      Log.w(TAG, "load falló: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
      false
    }
  }

  /** Parsea el XML. La jerarquía es el anidado de <bone>; <collision_volume> se salta. */
  private fun parse(stream: java.io.InputStream): List<Bone>? {
    val out = ArrayList<Bone>()
    val parser: XmlPullParser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setInput(stream, "UTF-8")
    // Pila de índices de hueso abiertos (el padre actual es el tope).
    val stack = ArrayList<Int>()
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
      if (event == XmlPullParser.START_TAG) {
        val tag = parser.name
        if (tag == "bone") {
          val name = parser.getAttributeValue(null, "name") ?: ""
          if (name.isEmpty()) return null
          val parent = if (stack.isEmpty()) -1 else stack[stack.size - 1]
          val bone = Bone(
            name = name,
            index = out.size,
            parent = parent,
            pos = parseVec3(parser.getAttributeValue(null, "pos")),
            rot = parseVec3(parser.getAttributeValue(null, "rot")),
            pivot = parseVec3(parser.getAttributeValue(null, "pivot")),
            end = parseVec3(parser.getAttributeValue(null, "end")),
            support = parser.getAttributeValue(null, "support") ?: "base",
            group = parser.getAttributeValue(null, "group") ?: "",
            aliases = (parser.getAttributeValue(null, "aliases") ?: "")
              .split(" ").map { it.trim() }.filter { it.isNotEmpty() }
          )
          if (parent >= 0) out[parent].children.add(bone.index)
          out.add(bone)
          stack.add(bone.index)
        } else if (tag == "collision_volume") {
          // Los volúmenes de colisión no son huesos ni joints de piel:
          // se saltan por completo (sus hijos no existen en el XML actual).
          // Se marca con -2 para no confundir la pila con un hueso.
          stack.add(-2)
        }
      } else if (event == XmlPullParser.END_TAG) {
        val tag = parser.name
        if (tag == "bone" || tag == "collision_volume") {
          if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
        }
      }
      event = parser.next()
    }
    try { stream.close() } catch (_: Throwable) {}
    if (out.isEmpty()) return null
    return out
  }

  private fun parseVec3(s: String?): FloatArray {
    if (s.isNullOrBlank()) return FloatArray(3)
    val parts = s.trim().split(" ", "\t")
    val out = FloatArray(3)
    for (i in 0 until 3) {
      val v = parts.getOrNull(i)?.toFloatOrNull()
      out[i] = if (v == null || !v.isFinite()) 0f else v
    }
    return out
  }

  /**
   * Lista expandida para una malla .llm, replicando LLAvatarJointMesh::setupJoint:
   * DFS en pre-orden desde la raíz; por cada joint que es joint de piel (está
   * en mesh.joints): ancestro = el ancestro más cercano con support="base"
   * (empezando por el padre; la raíz es su propio ancestro); si la última
   * entrada ya es ese ancestro, se añade solo el joint; si no, se añade el
   * ancestro y luego el joint. Los duplicados son intencionales (el visor
   * oficial los tiene: la entrada de ancestro lleva skin joint NULL pero su
   * matriz de mundo se sube igual) y la compactación de paleta de
   * AvatarSkinWeights los elimina.
   */
  fun expandedFor(mesh: LegacyAvatarMesh.Mesh): IntArray {
    val key = mesh.name
    expandedByMesh[key]?.let { return it }
    val skin = HashSet<Int>()
    for (n in mesh.joints) {
      val idx = indexByName[n]
      if (idx != null) skin.add(idx)
    }
    val out = ArrayList<Int>()
    fun baseAncestor(boneIdx: Int): Int {
      var a = bones[boneIdx].parent
      while (a >= 0 && bones[a].support != "base") a = bones[a].parent
      return if (a >= 0) a else boneIdx
    }
    fun dfs(boneIdx: Int) {
      if (skin.contains(boneIdx)) {
        val anc = baseAncestor(boneIdx)
        if (anc == boneIdx) {
          if (out.isEmpty() || out[out.size - 1] != boneIdx) out.add(boneIdx)
        } else if (out.isNotEmpty() && out[out.size - 1] == anc) {
          out.add(boneIdx)
        } else {
          out.add(anc)
          out.add(boneIdx)
        }
      }
      for (c in bones[boneIdx].children) dfs(c)
    }
    if (rootIndex >= 0) dfs(rootIndex)
    val arr = out.toIntArray()
    expandedByMesh[key] = arr
    return arr
  }

  /** FK de reposo: matrices de bind en mundo para todos los huesos. */
  private fun buildBind() {
    val n = bones.size
    bind = FloatArray(n * 16)
    invBind = FloatArray(n * 16)
    val local = FloatArray(16)
    val restQ = FloatArray(4)
    for (i in 0 until n) {
      val b = bones[i]
      AnimMath.quatFromEulerXYZ(b.rot, restQ)
      AnimMath.makeLocal(b.pos, restQ, local)
      if (b.parent < 0) {
        local.copyInto(bind, i * 16, 0, 16)
      } else {
        AnimMath.multiplyMM(bind, i * 16, bind, b.parent * 16, local, 0)
      }
      AnimMath.invertRigid(bind, i * 16, invBind, i * 16)
    }
  }

  /**
   * FK con rotaciones/posiciones locales por hueso (marco SL).
   * localRot[i] = cuaternión (x,y,z,w); localPos[i] = (x,y,z) en el marco del padre.
   * Escribe las matrices de mundo en [out] (16 floats por hueso, column-major).
   * El llamador pasa la rotación/posición de reposo para los huesos sin animar.
   */
  fun computeWorldMatrices(localRot: Array<FloatArray>, localPos: Array<FloatArray>, out: FloatArray) {
    val local = FloatArray(16)
    for (i in bones.indices) {
      val b = bones[i]
      AnimMath.makeLocal(localPos[i], localRot[i], local)
      if (b.parent < 0) {
        local.copyInto(out, i * 16, 0, 16)
      } else {
        AnimMath.multiplyMM(out, i * 16, out, b.parent * 16, local, 0)
      }
    }
  }

  /** Matrices de skinning: skin[j] = world[j] * invBind[j] (marco SL). */
  fun skinMatrices(world: FloatArray, out: FloatArray) {
    for (i in bones.indices) {
      AnimMath.multiplyMM(out, i * 16, world, i * 16, invBind, i * 16)
    }
  }

  /**
   * Convierte una matriz 4x4 de marco SL a marco del renderer (x, z, -y):
   * M' = R * M * R^T con R = rotX(-90°). Solo rotación + traslación.
   * `m` y `out` pueden ser el mismo array (se usa un temporal interno).
   */
  fun toRendererSpace(m: FloatArray, off: Int, out: FloatArray, outOff: Int) {
    AnimMath.toRendererSpace(m, off, out, outOff)
  }

  /** Rotaciones de reposo (cuaterniones) para todos los huesos. */
  fun restRotations(): Array<FloatArray> {
    val out = Array(bones.size) { FloatArray(4) }
    for (i in bones.indices) {
      AnimMath.quatFromEulerXYZ(bones[i].rot, out[i])
    }
    return out
  }

  /** Posiciones de reposo (copia) para todos los huesos. */
  fun restPositions(): Array<FloatArray> {
    return Array(bones.size) { bones[it].pos.copyOf() }
  }

  /**
   * 8.15 — Copia la matriz de bind en mundo (reposo) del hueso.
   * out = bind[b] (marco SL, column-major). false si no hay esqueleto.
   */
  fun bindWorld(bone: Int, out: FloatArray, outOff: Int): Boolean {
    if (!ready || bone < 0 || bone >= bones.size) return false
    if (out.size < outOff + 16 || bind.size < (bone + 1) * 16) return false
    return try {
      bind.copyInto(out, outOff, bone * 16, bone * 16 + 16)
      true
    } catch (_: Throwable) { false }
  }

  /**
   * 8.15 — Matriz de mundo del hueso desde una pose muestreada.
   * pose.skin[b] = world[b] * invBind[b], así que world[b] =
   * skin[b] * bind[b] (marco SL, column-major). Nunca lanza.
   */
  fun boneWorldFromSkin(skin: FloatArray, bone: Int, out: FloatArray, outOff: Int): Boolean {
    if (!ready || bone < 0 || bone >= bones.size) return false
    if (skin.size < (bone + 1) * 16 || out.size < outOff + 16) return false
    return try {
      AnimMath.multiplyMM(out, outOff, skin, bone * 16, bind, bone * 16)
      true
    } catch (_: Throwable) { false }
  }

  /**
   * 8.15 — Hueso del esqueleto para un attachmentPoint de ObjectUpdate
   * (State del prim attachment, 1..38; 0 = sin punto). Tabla del visor
   * oficial (attachment points): 1 pecho, 2 cráneo, 3/4 hombros, 5/6
   * manos, 7/8 pies, 9 espalda, 10 pelvis, 11 boca, 12 barbilla, 13/14
   * orejas, 15/16 ojos, 17 nariz, 18-21 brazos, 22-27 piernas, 28
   * estómago, 29/30 pectorales, 31+ HUD (cabeza: siguen la mirada).
   * Devuelve el índice del hueso o -1 si no hay esqueleto/punto.
   */
  fun boneForAttachmentPoint(point: Int): Int {
    if (!ready) return -1
    val name = when (point) {
      1 -> "mChest"
      2 -> "mSkull"
      3 -> "mShoulderLeft"
      4 -> "mShoulderRight"
      5 -> "mWristLeft"
      6 -> "mWristRight"
      7 -> "mAnkleLeft"
      8 -> "mAnkleRight"
      9 -> "mChest"
      10 -> "mPelvis"
      11 -> "mFaceTeethLower"
      12 -> "mFaceChin"
      13 -> "mFaceEar1Left"
      14 -> "mFaceEar1Right"
      15 -> "mEyeLeft"
      16 -> "mEyeRight"
      17 -> "mFaceNoseCenter"
      18 -> "mShoulderRight"
      19 -> "mElbowRight"
      20 -> "mShoulderLeft"
      21 -> "mElbowLeft"
      22 -> "mHipRight"
      23 -> "mHipRight"
      24 -> "mKneeRight"
      25 -> "mHipLeft"
      26 -> "mHipLeft"
      27 -> "mKneeLeft"
      28 -> "mTorso"
      29 -> "mChest"
      30 -> "mChest"
      31, 32, 33, 34, 35, 36, 37, 38 -> "mHead"
      else -> "mPelvis"
    }
    val idx = indexByName[name] ?: -1
    if (idx >= 0) return idx
    // Respaldo por si un exportador usa otro nombre: pelvis.
    return pelvisIndex()
  }

  /** Diagnóstico para el reporte: huesos, raíz, listas expandidas construidas. */
  fun status(): String {
    if (!ready) return "SKEL no-cargado"
    val ex = expandedByMesh.entries.joinToString(" ") { it.key + "=" + it.value.size }
    return "SKEL huesos=" + bones.size + " raiz=" + boneName(rootIndex) +
      " pelvisZ=" + "%.3f".format(pelvisRestPos()[2]) +
      (if (ex.isEmpty()) "" else " expanded[" + ex + "]")
  }
}

/**
 * Matemáticas de cuaterniones/matrices 4x4 column-major (convención
 * android.opengl.Matrix). Sin dependencias de Filament ni de ningún motor.
 * Interno al módulo de animación 7.85.
 */
internal object AnimMath {

  /** out = a * b (column-major, 16 floats cada una, con offsets). */
  fun multiplyMM(out: FloatArray, outOff: Int, a: FloatArray, aOff: Int, b: FloatArray, bOff: Int) {
    val tmp = FloatArray(16)
    for (c in 0 until 4) {
      for (r in 0 until 4) {
        var s = 0f
        for (k in 0 until 4) s += a[aOff + k * 4 + r] * b[bOff + c * 4 + k]
        tmp[c * 4 + r] = s
      }
    }
    tmp.copyInto(out, outOff, 0, 16)
  }

  /** Matriz local T(pos) * R(quat) (sin escala; la escala de visualParams es post-7.85). */
  fun makeLocal(pos: FloatArray, q: FloatArray, out: FloatArray) {
    quatToMatrix(q, out)
    out[12] = pos[0]; out[13] = pos[1]; out[14] = pos[2]
    out[15] = 1f
  }

  /** Cuaternión (x,y,z,w) -> matriz de rotación 3x3 en una 4x4 identidad. */
  fun quatToMatrix(q: FloatArray, out: FloatArray) {
    val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
    val xx = x * x; val yy = y * y; val zz = z * z
    val xy = x * y; val xz = x * z; val yz = y * z
    val wx = w * x; val wy = w * y; val wz = w * z
    out[0] = 1f - 2f * (yy + zz); out[1] = 2f * (xy + wz); out[2] = 2f * (xz - wy); out[3] = 0f
    out[4] = 2f * (xy - wz); out[5] = 1f - 2f * (xx + zz); out[6] = 2f * (yz + wx); out[7] = 0f
    out[8] = 2f * (xz + wy); out[9] = 2f * (yz - wx); out[10] = 1f - 2f * (xx + yy); out[11] = 0f
    out[12] = 0f; out[13] = 0f; out[14] = 0f; out[15] = 1f
  }

  /** Euler XYZ (radianes) -> cuaternión (x,y,z,w). Orden XYZ intrínseco.
   *  Todas las `rot` del XML actual son cero, así que el orden no afecta hoy;
   *  queda documentado como no verificado contra el visor oficial. */
  fun quatFromEulerXYZ(euler: FloatArray, out: FloatArray) {
    val cx = cos(euler[0] * 0.5f); val sx = sin(euler[0] * 0.5f)
    val cy = cos(euler[1] * 0.5f); val sy = sin(euler[1] * 0.5f)
    val cz = cos(euler[2] * 0.5f); val sz = sin(euler[2] * 0.5f)
    // q = qz * qy * qx
    out[0] = sx * cy * cz - cx * sy * sz
    out[1] = cx * sy * cz + sx * cy * sz
    out[2] = cx * cy * sz - sx * sy * cz
    out[3] = cx * cy * cz + sx * sy * sz
  }

  /** Inversa de una transformación rígida (rotación + traslación). */
  fun invertRigid(m: FloatArray, mOff: Int, out: FloatArray, outOff: Int) {
    // R^T en la parte 3x3; t' = -R^T * t.
    for (c in 0 until 3) {
      for (r in 0 until 3) out[outOff + c * 4 + r] = m[mOff + r * 4 + c]
    }
    val tx = m[mOff + 12]; val ty = m[mOff + 13]; val tz = m[mOff + 14]
    out[outOff + 12] = -(out[outOff + 0] * tx + out[outOff + 4] * ty + out[outOff + 8] * tz)
    out[outOff + 13] = -(out[outOff + 1] * tx + out[outOff + 5] * ty + out[outOff + 9] * tz)
    out[outOff + 14] = -(out[outOff + 2] * tx + out[outOff + 6] * ty + out[outOff + 10] * tz)
    out[outOff + 3] = 0f; out[outOff + 7] = 0f; out[outOff + 11] = 0f; out[outOff + 15] = 1f
  }

  /**
   * M' = R * M * R^T con R = rotX(-90°): SL (x,y,z) -> renderer (x,z,-y).
   * Filas de R: (1,0,0), (0,0,1), (0,-1,0). det(R) = +1 (rotación propia).
   */
  fun toRendererSpace(m: FloatArray, mOff: Int, out: FloatArray, outOff: Int) {
    // Extraer la 3x3 y la traslación.
    val a = FloatArray(9)
    for (c in 0 until 3) for (r in 0 until 3) a[r * 3 + c] = m[mOff + c * 4 + r]
    val t = floatArrayOf(m[mOff + 12], m[mOff + 13], m[mOff + 14])
    // R como filas: R[0]=(1,0,0) R[1]=(0,0,1) R[2]=(0,-1,0).
    val r = arrayOf(
      floatArrayOf(1f, 0f, 0f),
      floatArrayOf(0f, 0f, 1f),
      floatArrayOf(0f, -1f, 0f)
    )
    // B = R * A ; B'[r][c] = sum_i R[r][i] * A[i][c].
    val b = FloatArray(9)
    for (rr in 0 until 3) for (cc in 0 until 3) {
      var s = 0f
      for (i in 0 until 3) s += r[rr][i] * a[i * 3 + cc]
      b[rr * 3 + cc] = s
    }
    // C = B * R^T ; R^T filas: (1,0,0), (0,0,-1), (0,1,0).
    val rt = arrayOf(
      floatArrayOf(1f, 0f, 0f),
      floatArrayOf(0f, 0f, -1f),
      floatArrayOf(0f, 1f, 0f)
    )
    val c2 = FloatArray(9)
    for (rr in 0 until 3) for (cc in 0 until 3) {
      var s = 0f
      for (i in 0 until 3) s += b[rr * 3 + i] * rt[i][cc]
      c2[rr * 3 + cc] = s
    }
    for (cc in 0 until 3) for (rr in 0 until 3) out[outOff + cc * 4 + rr] = c2[rr * 3 + cc]
    // t' = R * t.
    out[outOff + 12] = t[0]
    out[outOff + 13] = t[2]
    out[outOff + 14] = -t[1]
    out[outOff + 3] = 0f; out[outOff + 7] = 0f; out[outOff + 11] = 0f; out[outOff + 15] = 1f
  }

  /**
   * 8.15 — Cuaternión (x,y,z,w) desde la 3x3 de una matriz column-major
   * (método de Shepperd: rama según la traza; estable sin bifurcaciones
   * por signo). La matriz debe ser rotación pura (sin escala): el
   * llamador normaliza las columnas si aplica escala.
   */
  fun quatFromMatrix(m: FloatArray, mOff: Int, q: FloatArray) {
    val m00 = m[mOff + 0]; val m01 = m[mOff + 4]; val m02 = m[mOff + 8]
    val m10 = m[mOff + 1]; val m11 = m[mOff + 5]; val m12 = m[mOff + 9]
    val m20 = m[mOff + 2]; val m21 = m[mOff + 6]; val m22 = m[mOff + 10]
    val trace = m00 + m11 + m22
    if (trace > 0f) {
      val s = sqrt(trace + 1f) * 2f
      q[3] = 0.25f * s
      q[0] = (m21 - m12) / s
      q[1] = (m02 - m20) / s
      q[2] = (m10 - m01) / s
    } else if (m00 > m11 && m00 > m22) {
      val s = sqrt(1f + m00 - m11 - m22) * 2f
      q[3] = (m21 - m12) / s
      q[0] = 0.25f * s
      q[1] = (m01 + m10) / s
      q[2] = (m02 + m20) / s
    } else if (m11 > m22) {
      val s = sqrt(1f + m11 - m00 - m22) * 2f
      q[3] = (m02 - m20) / s
      q[0] = (m01 + m10) / s
      q[1] = 0.25f * s
      q[2] = (m12 + m21) / s
    } else {
      val s = sqrt(1f + m22 - m00 - m11) * 2f
      q[3] = (m10 - m01) / s
      q[0] = (m02 + m20) / s
      q[1] = (m12 + m21) / s
      q[2] = 0.25f * s
    }
    quatNormalize(q)
  }

  fun quatNormalize(q: FloatArray) {
    val l = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    if (l > 1e-8f) {
      q[0] /= l; q[1] /= l; q[2] /= l; q[3] /= l
    } else {
      q[0] = 0f; q[1] = 0f; q[2] = 0f; q[3] = 1f
    }
  }

  /** Slerp entre q0 y q1 con t en [0,1]; escribe en out. Con flip de hemisferio. */
  fun slerp(q0: FloatArray, q1: FloatArray, t: Float, out: FloatArray) {
    var d = q0[0] * q1[0] + q0[1] * q1[1] + q0[2] * q1[2] + q0[3] * q1[3]
    val s1 = if (d < 0f) -1f else 1f
    d *= s1
    if (d > 0.9995f) {
      // Casi iguales: nlerp.
      for (i in 0 until 4) out[i] = q0[i] + t * (s1 * q1[i] - q0[i])
      quatNormalize(out)
      return
    }
    val theta = kotlin.math.acos(d.coerceIn(-1f, 1f))
    val sinTheta = sin(theta)
    val a = sin((1f - t) * theta) / sinTheta
    val b = sin(t * theta) / sinTheta
    for (i in 0 until 4) out[i] = a * q0[i] + b * s1 * q1[i]
  }

  fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v
  fun cubicStep(x: Float): Float {
    val c = clamp(x, 0f, 1f)
    return (3f - 2f * c) * c * c
  }
}
