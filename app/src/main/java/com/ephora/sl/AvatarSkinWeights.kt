package com.ephora.sl

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.floor

/**
 * 7.85 punto 6 — Decodificación de los pesos de skinning de los .llm (módulo NUEVO).
 *
 * Cada peso float del .llm codifica DOS cosas (visor oficial,
 * LLViewerJointMesh::updateGeometry, código original citado por James Cook
 * en sldev 2007-04, y el shader GPU actual que hace la misma decodificación):
 *   j = floor(w)          -> índice en la LISTA EXPANDIDA del mesh
 *   f = w - floor(w)      -> interpolación hacia el siguiente joint (j+1)
 *   peso(j) = 1 - f ; peso(j+1) = f
 * Es decir, f pesa al joint SIGUIENTE (j+1), no al anterior. El caso
 * especial w == 1.0f tras restar el piso significa "totalmente el joint j+1".
 *
 * DISCREPANCIA CON LINKPOINT — RESUELTA A FAVOR DEL VISOR OFICIAL:
 * Linkpoint SLPolyMesh.applySkeletonSlow hace `jointIndex1 = floor(w) - 1`
 * (resta 1). Eso contradice el código oficial, que usa floor(w) directamente
 * como índice en gJointMat (la lista expandida). La resta de Linkpoint es
 * un artefacto de SU propio formato convertido (su jointMap es 1-based);
 * Ephora lee los pesos CRUDOS del .llm igual que el visor oficial, así que
 * NO se resta 1. La verificación empírica queda en [check]: si la lectura
 * con -1 fuera la correcta, maxJ saldría fuera de rango de la lista
 * expandida y `clamped` sería > 0 en el teléfono. Si [check] muestra
 * clamped=0 en las 5 mallas, la lectura floor(w) queda confirmada en vivo.
 *
 * Salida: por vértice, dos índices COMPACTOS de paleta (0..N-1, donde N es
 * el nº de huesos distintos que usa la malla, típicamente < 30) y dos pesos
 * que suman 1. La paleta compacta es lo que cabe en el uniform
 * uJointVectors[N] del shader GLES 2.0 (8.20: MAX_BONES = 52, 3 vec4
 * por hueso; el diseño no asume más de 52 huesos por malla).
 *
 * Los buffers que produce [makeBuffers] son los que el integrador bindea
 * como atributos aBoneIndices / aBoneWeights junto al buffer de posiciones
 * de LegacyAvatarMesh.expand().
 */
object AvatarSkinWeights {

  /** Resultado decodificado para una malla .llm. */
  data class SkinnedMesh(
    val meshName: String,
    val vertexCount: Int,
    /** Huesos distintos usados, en orden de primera aparición (índices de esqueleto). */
    val palette: IntArray,
    /** Por vértice: índice compacto en [palette] del joint j. */
    val indexA: IntArray,
    /** Por vértice: índice compacto en [palette] del joint j+1. */
    val indexB: IntArray,
    /** Por vértice: f (peso del joint B); el peso de A es 1-f. */
    val weightB: FloatArray,
    /** Vértices cuyo j+1 se salió de la lista expandida (debería ser 0). */
    val clamped: Int,
    /** Vértices con una sola influencia (f < 1e-4). */
    val single: Int,
    val minJ: Int,
    val maxJ: Int
  )

  /** Buffers listos para GL: 2 floats por vértice en cada uno. */
  data class SkinnedBuffers(
    /** (indexA, indexB) como floats; el shader hace int() / floor(). */
    val indices: FloatBuffer,
    /** (1-f, f). */
    val weights: FloatBuffer,
    val vertexCount: Int
  )

  /**
   * Decodifica los pesos crudos de [mesh] contra su lista expandida.
   * Devuelve null si el esqueleto no está cargado o el mesh no trae pesos
   * (weights.size != vertices). Nunca lanza.
   */
  fun decode(mesh: LegacyAvatarMesh.Mesh, expanded: IntArray): SkinnedMesh? {
    if (!AvatarSkeleton.ready) return null
    val n = mesh.vertices
    if (n <= 0 || mesh.weights.size != n || expanded.isEmpty()) return null
    val paletteMap = HashMap<Int, Int>()
    val paletteList = ArrayList<Int>()
    fun compact(boneIdx: Int): Int {
      val found = paletteMap[boneIdx]
      if (found != null) return found
      val idx = paletteList.size
      paletteList.add(boneIdx)
      paletteMap[boneIdx] = idx
      return idx
    }
    val indexA = IntArray(n)
    val indexB = IntArray(n)
    val weightB = FloatArray(n)
    var clamped = 0
    var single = 0
    var minJ = Int.MAX_VALUE
    var maxJ = Int.MIN_VALUE
    for (i in 0 until n) {
      var w = mesh.weights[i]
      if (!w.isFinite() || w < 0f) w = 0f
      val jFloat = floor(w)
      var j = jFloat.toInt()
      var f = w - jFloat
      if (j < 0) { j = 0; f = 0f }
      if (j >= expanded.size) {
        // Fuera de rango: sujetar al último joint (no crashear; contar).
        j = expanded.size - 1
        f = 0f
        clamped++
      }
      var j2 = j + 1
      if (j2 >= expanded.size) {
        j2 = j
        f = 0f
        clamped++
      }
      if (f < 1e-4f) {
        f = 0f
        j2 = j
        single++
      } else if (f > 0.9999f) {
        // w == 1.0f tras restar el piso: totalmente el joint j+1 (caso oficial).
        f = 1f
      }
      if (j < minJ) minJ = j
      if (j > maxJ) maxJ = j
      val boneA = expanded[j]
      val boneB = expanded[j2]
      indexA[i] = compact(boneA)
      indexB[i] = compact(boneB)
      weightB[i] = f
    }
    if (minJ == Int.MAX_VALUE) minJ = 0
    if (maxJ == Int.MIN_VALUE) maxJ = 0
    return SkinnedMesh(
      meshName = mesh.name,
      vertexCount = n,
      palette = paletteList.toIntArray(),
      indexA = indexA,
      indexB = indexB,
      weightB = weightB,
      clamped = clamped,
      single = single,
      minJ = minJ,
      maxJ = maxJ
    )
  }

  /** Construye los dos FloatBuffers GL a partir de un SkinnedMesh. */
  fun makeBuffers(skinned: SkinnedMesh): SkinnedBuffers {
    val n = skinned.vertexCount
  // 8.21: buffers GL siempre directos (regla Adreno: nada de wrap()).
    val idx = ByteBuffer.allocateDirect(n * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    val wgt = ByteBuffer.allocateDirect(n * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    for (i in 0 until n) {
      idx.put(skinned.indexA[i].toFloat())
      idx.put(skinned.indexB[i].toFloat())
      val f = skinned.weightB[i]
      wgt.put(1f - f)
      wgt.put(f)
    }
    idx.position(0)
    wgt.position(0)
    return SkinnedBuffers(idx, wgt, n)
  }

  /**
   * Verificación empírica (la que decide la discrepancia floor vs floor-1):
   * decodifica y devuelve una línea para el reporte. `clamped=0` en las 5
   * mallas confirma la lectura oficial; `clamped>0` indica que la lectura
   * está desplazada (o que la lista expandida es corta) y hay que revisar.
   */
  fun check(mesh: LegacyAvatarMesh.Mesh): String {
    if (!AvatarSkeleton.ready) return "SKEL-WEIGHTS mesh=" + mesh.name + " sin-esqueleto"
    val expanded = AvatarSkeleton.expandedFor(mesh)
    val skinned = decode(mesh, expanded)
      ?: return "SKEL-WEIGHTS mesh=" + mesh.name + " sin-pesos"
    return "SKEL-WEIGHTS mesh=" + mesh.name + " verts=" + skinned.vertexCount +
      " expanded=" + expanded.size + " palette=" + skinned.palette.size +
      " minJ=" + skinned.minJ + " maxJ=" + skinned.maxJ +
      " clamped=" + skinned.clamped + " single=" + skinned.single
  }
}
