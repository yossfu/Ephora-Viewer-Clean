package com.ephora.sl

/**
 * 7.85 punto 6 — Shader de skinning GPU para el avatar (módulo NUEVO).
 *
 * El renderer actual (SlWorldRenderer) tiene UN solo programa GLSL y dibuja
 * el avatar como geometría rígida en pose T. Este archivo aporta el vertex
 * shader skinned que comparte el fragment shader existente (FRAGMENT):
 * mismos varyings (vNormal, vUv, vTerrainPos, vLocalPos), mismos uniforms
 * de material (uColor, uUvTransform, uUvRotation, uTexGen, uObjectScale,
 * uTexture, uUseTexture, uTerrainMode...), así que el path de dibujo no
 * cambia salvo el programa y dos atributos más por vértice.
 *
 * Atributos nuevos (por vértice, 2 floats cada uno, del buffer que produce
 * AvatarSkinWeights.makeBuffers):
 *   aBoneIndices: (índice compacto de paleta del joint j,
 *                  índice compacto del joint j+1)
 *   aBoneWeights: (1-f, f) — pesan al joint j y al j+1 respectivamente
 * Uniform nuevo:
 *   uBones[N]: matrices de skinning de la paleta de ESTA malla, en marco
 *     del renderer (las produce AvatarAnimator.skinForPalette).
 *
 * GLSL ES 1.00: indexar un uniform array con un índice dinámico está
 * permitido en el VERTEX shader (la restricción de índices constantes es
 * del fragment shader). Aun así hay drivers antiguos con bugs en esto:
 * PENDIENTE DE VERIFICAR EN EL POCO X4 Pro 5G (si el skinning no se aplica
 * o el programa no linka, el fallback es el path rígido actual).
 *
 * MAX_BONES = 32: tamaño del array uBones. Las paletas reales de las 5
 * mallas .llm son < 30 huesos distintos (verificar con SKEL-WEIGHTS en el
 * teléfono: si alguna paleta supera 32, hay que subir MAX_BONES o partir
 * la malla). El límite real de uniforms del POCO también está pendiente
 * de medir (glGetIntegerv(GL_MAX_VERTEX_UNIFORM_VECTORS)).
 *
 * NOTA DE PRECISIÓN: los índices llegan como floats; el shader hace
 * int(aBoneIndices.x + 0.5). Los índices de paleta son enteros pequeños
 * (< 32), representables exactamente en float.
 */
object AvatarSkinning {

  /** Tamaño del array uBones del shader (mat4 por hueso de la paleta). */
  const val MAX_BONES = 32

  /** Vertex shader skinned; el fragment shader es el FRAGMENT existente. */
  const val VERTEX_SKINNED = """
    attribute vec3 aPosition; attribute vec3 aNormal; attribute vec2 aUv;
    attribute vec2 aBoneIndices; attribute vec2 aBoneWeights;
    uniform mat4 uMvp; uniform mat4 uBones[32];
    varying vec3 vNormal; varying vec2 vUv; varying vec3 vTerrainPos; varying vec3 vLocalPos;
    void main(){
      int i0 = int(aBoneIndices.x + 0.5);
      int i1 = int(aBoneIndices.y + 0.5);
      mat4 skin = uBones[i0] * aBoneWeights.x + uBones[i1] * aBoneWeights.y;
      vec3 pos = (skin * vec4(aPosition, 1.0)).xyz;
      vec3 nrm = (skin * vec4(aNormal, 0.0)).xyz;
      gl_Position = uMvp * vec4(pos, 1.0);
      vNormal = nrm; vUv = vec2(aUv.x, 1.0 - aUv.y); vTerrainPos = pos; vLocalPos = pos;
    }
  """

  /** Nombres de los atributos/uniforms nuevos (para glGetAttrib/UniformLocation). */
  const val ATTR_BONE_INDICES = "aBoneIndices"
  const val ATTR_BONE_WEIGHTS = "aBoneWeights"
  const val UNIFORM_BONES = "uBones"
}
