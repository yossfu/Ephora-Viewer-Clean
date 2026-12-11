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
 * Uniforms nuevos (arquitectura probada de Lumiya, MeshRiggingData +
 * RiggedMeshProgram, OpenGL ES 2.0 en Adreno):
 *   uJointVectors[156]: paleta como 3 vec4 por hueso (filas 0, 1 y 2 de
 *     cada matriz 4x4 column-major: [m0,m4,m8,m12, m1,m5,m9,m13,
 *     m2,m6,m10,m14]). 52 huesos x 3 = 156 vec4 (equivale al
 *     fitsGL20() <= 52 de Lumiya).
 *   uBindShapeMatrix: bind_shape_matrix del header skin del .mesh
 *     (identidad para las mallas base .llm del avatar).
 *
 * Por qué vec4 y no mat4 (8.20, reporte 8.18: SIGSEGV Adreno): un
 * `uniform mat4 uBones[56]` son 224 vec4 solo de huesos (+ MVP y resto
 * = 228+, al límite de los 256 de Adreno) y el indexado dinámico de
 * mat4 por hueso tumbaba el driver. Con 3 vec4 por hueso el total es
 * 156 + 4 (MVP) + 4 (bind) = 164 vec4 de vértice, con holgura, y el
 * indexado dinámico de vec4 en el VERTEX shader es el camino que
 * Lumiya usa en producción en estos mismos drivers.
 *
 * GLSL ES 1.00: indexar un uniform array con un índice dinámico está
 * permitido en el VERTEX shader (la restricción de índices constantes es
 * del fragment shader).
 *
 * 8.20: MAX_BONES = 52 (eran 56): 52*3+8 = 164 vec4; paletas mayores
 * caen a vía rígida en lugar de desbordar el array de uniforms.
 *
 * NOTA DE PRECISIÓN: los índices llegan como floats; el shader hace
 * int(clamp(x + 0.5, 0, 51)). Los índices de paleta son enteros
 * pequeños (< 52), representables exactamente en float.
 */
object AvatarSkinning {

  /** Huesos máximos por paleta (3 vec4 por hueso en uJointVectors). */
  // 8.20: 52 (eran 56): 52*3 = 156 vec4 de huesos + MVP + bind =
  // 164 vec4 de vértice (holgura bajo los 256 de Adreno); paletas
  // mayores caen a vía rígida en lugar de desbordar el uniform.
  const val MAX_BONES = 52

  /** Vertex shader skinned; el fragment shader es el FRAGMENT existente. */
  const val VERTEX_SKINNED = """
    attribute vec3 aPosition; attribute vec3 aNormal; attribute vec2 aUv;
    attribute vec2 aBoneIndices; attribute vec2 aBoneWeights;
    uniform mat4 uMvp; uniform mat4 uBindShapeMatrix; uniform vec4 uJointVectors[156];
    varying vec3 vNormal; varying vec2 vUv; varying vec3 vTerrainPos; varying vec3 vLocalPos;
    vec3 applyBone(int idx, vec4 v, float w) {
      int b = idx * 3;
      return vec3(dot(uJointVectors[b], v), dot(uJointVectors[b+1], v), dot(uJointVectors[b+2], v)) * w;
    }
    void main() {
      vec4 basePos = uBindShapeMatrix * vec4(aPosition, 1.0);
      int i0 = int(clamp(aBoneIndices.x + 0.5, 0.0, 51.0));
      int i1 = int(clamp(aBoneIndices.y + 0.5, 0.0, 51.0));
      vec3 pos = applyBone(i0, basePos, aBoneWeights.x) + applyBone(i1, basePos, aBoneWeights.y);
      vec4 baseNrm = uBindShapeMatrix * vec4(aNormal, 0.0);
      vec3 nrm = applyBone(i0, baseNrm, aBoneWeights.x) + applyBone(i1, baseNrm, aBoneWeights.y);
      gl_Position = uMvp * vec4(pos, 1.0);
      vNormal = nrm; vUv = vec2(aUv.x, 1.0 - aUv.y); vTerrainPos = pos; vLocalPos = pos;
    }
  """

  /** Nombres de los atributos/uniforms nuevos (para glGetAttrib/UniformLocation). */
  const val ATTR_BONE_INDICES = "aBoneIndices"
  const val ATTR_BONE_WEIGHTS = "aBoneWeights"
  const val UNIFORM_BONES = "uJointVectors"
  const val UNIFORM_BIND_SHAPE = "uBindShapeMatrix"
}
