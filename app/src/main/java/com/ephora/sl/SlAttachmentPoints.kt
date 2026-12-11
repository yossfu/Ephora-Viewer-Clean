package com.ephora.sl

/**
 * 8.21 — Tabla oficial de 55 SLAttachmentPoint de Lumiya
 * (SLAttachmentPoint.kt: id, nombre, hueso, offset local position y
 * rotation). En Second Life el attachment NO va en el origen del hueso:
 * va en hueso + offset local (position/rotation) del punto, y el prim
 * aporta su propio offset local encima. Los HUD (id 31..38) nunca se
 * dibujan en el mundo. Coordenadas SL (x fwd, y left, z up), igual que
 * el marco SL de attachmentAnchor().
 *
 * Huesos que nuestro avatar_skeleton.xml no trae (anillos, cola, alas,
 * cara alternativa, ingle, patas: mHandRing1*, mTail*, mWing4*,
 * mFaceJaw, mFaceEar1*, mFaceEyeAlt*, mFaceTongueTip, mGroin,
 * mHindLimb4*): boneName se conserva para el diagnóstico pero la
 * resolución cae a boneForAttachmentPoint() (pelvis) si boneIndex < 0.
 * "Avatar Center" (40) es la raíz en Lumiya (bone null): aquí mPelvis,
 * que es nuestra raíz.
 */
object SlAttachmentPoints {
  data class Entry(
    val id: Int,
    val name: String,
    val boneName: String,
    val px: Float, val py: Float, val pz: Float,
    val qx: Float, val qy: Float, val qz: Float, val qw: Float
  )

  private val ALL = arrayOf(
    Entry(1, "Chest", "mChest", 0.15f, 0.0f, -0.1f, 0.5f, 0.5f, 0.5f, 0.5f),
    Entry(2, "Skull", "mHead", 0.0f, 0.0f, 0.15f, 0.0f, 0.0f, 0.707107f, 0.707107f),
    Entry(3, "Left Shoulder", "mCollarLeft", 0.0f, 0.0f, 0.08f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(4, "Right Shoulder", "mCollarRight", 0.0f, 0.0f, 0.08f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(5, "Left Hand", "mWristLeft", 0.0f, 0.08f, -0.02f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(6, "Right Hand", "mWristRight", 0.0f, -0.08f, -0.02f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(7, "Left Foot", "mFootLeft", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(8, "Right Foot", "mFootRight", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(9, "Spine", "mChest", -0.15f, 0.0f, -0.1f, -0.5f, -0.5f, 0.5f, 0.5f),
    Entry(10, "Pelvis", "mPelvis", 0.0f, 0.0f, -0.15f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(11, "Mouth", "mHead", 0.12f, 0.0f, 0.001f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(12, "Chin", "mHead", 0.12f, 0.0f, -0.04f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(13, "Left Ear", "mHead", 0.015f, 0.08f, 0.017f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(14, "Right Ear", "mHead", 0.015f, -0.08f, 0.017f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(15, "Left Eyeball", "mEyeLeft", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(16, "Right Eyeball", "mEyeRight", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(17, "Nose", "mHead", 0.1f, 0.0f, 0.05f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(18, "R Upper Arm", "mShoulderRight", 0.01f, -0.13f, 0.01f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(19, "R Forearm", "mElbowRight", 0.0f, -0.12f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(20, "L Upper Arm", "mShoulderLeft", 0.01f, 0.15f, -0.01f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(21, "L Forearm", "mElbowLeft", 0.0f, 0.113f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(22, "Right Hip", "mHipRight", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(23, "R Upper Leg", "mHipRight", -0.017f, 0.041f, -0.31f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(24, "R Lower Leg", "mKneeRight", -0.044f, -0.007f, -0.262f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(25, "Left Hip", "mHipLeft", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(26, "L Upper Leg", "mHipLeft", -0.019f, -0.034f, -0.31f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(27, "L Lower Leg", "mKneeLeft", -0.044f, -0.007f, -0.261f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(28, "Stomach", "mPelvis", 0.092f, 0.0f, 0.088f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(29, "Left Pec", "mTorso", 0.104f, 0.082f, 0.247f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(30, "Right Pec", "mTorso", 0.104f, -0.082f, 0.247f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(31, "Center 2", "mHead", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(32, "Top Right", "mHead", 0.0f, -0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(33, "Top", "mHead", 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(34, "Top Left", "mHead", 0.0f, 0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(35, "Center", "mHead", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(36, "Bottom Left", "mHead", 0.0f, 0.5f, -0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(37, "Bottom", "mHead", 0.0f, 0.0f, -0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(38, "Bottom Right", "mHead", 0.0f, -0.5f, -0.5f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(39, "Neck", "mNeck", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(40, "Avatar Center", "mPelvis", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(41, "Left Ring Finger", "mHandRing1Left", -0.006f, 0.019f, -0.002f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(42, "Right Ring Finger", "mHandRing1Right", -0.006f, -0.019f, -0.002f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(43, "Tail Base", "mTail1", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(44, "Tail Tip", "mTail6", -0.025f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(45, "Left Wing", "mWing4Left", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(46, "Right Wing", "mWing4Right", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(47, "Jaw", "mFaceJaw", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(48, "Alt Left Ear", "mFaceEar1Left", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(49, "Alt Right Ear", "mFaceEar1Right", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(50, "Alt Left Eye", "mFaceEyeAltLeft", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(51, "Alt Right Eye", "mFaceEyeAltRight", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(52, "Tongue", "mFaceTongueTip", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(53, "Groin", "mGroin", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(54, "Left Hind Foot", "mHindLimb4Left", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f),
    Entry(55, "Right Hind Foot", "mHindLimb4Right", 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f)
  )

  private val byId = HashMap<Int, Entry>(64)

  init {
    for (e in ALL) byId[e.id] = e
  }

  /** Punto por attachmentId decodificado (1..55, Lumiya
   * SLObjectInfo.attachmentIDFromState: nibbles intercambiados del
   * State de ObjectUpdate); null si no existe. */
  fun forId(id: Int): Entry? = byId[id]

  /** HUD (31..38): nunca se dibujan en el mundo (Lumiya los filtra). */
  fun isHUD(id: Int): Boolean = id in 31..38

  /**
   * Hueso del esqueleto para un attachmentPoint: hueso Lumiya si existe
   * en avatar_skeleton.xml; si no, boneForAttachmentPoint() (pelvis).
   */
  fun boneForPoint(point: Int): Int {
    if (!AvatarSkeleton.ready) return -1
    val e = byId[point]
    if (e != null) {
      val idx = AvatarSkeleton.boneIndex(e.boneName)
      if (idx >= 0) return idx
    }
    return AvatarSkeleton.boneForAttachmentPoint(point)
  }
}
