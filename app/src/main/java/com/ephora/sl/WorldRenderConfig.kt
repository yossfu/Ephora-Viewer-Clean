package com.ephora.sl

/**
 * Mobile-world streaming policy derived from Second Life's interest management.
 * Start with a small server "Far" distance and increase it after arrival so the
 * simulator prioritizes objects around the avatar before expanding the scene.
 */
object WorldRenderConfig {
  const val START_FAR_METERS = 64f
  // 7.84 D2: estos cinco ya no son const: los gobierna GfxSettings
  // (panel Config). Se leen en caliente en cada frame/publish/kick.
  @Volatile var TARGET_FAR_METERS = 128f
  const val FAR_STEP_SECONDS = 1000L
  const val FAR_STEP_FRACTION = 0.10f

  @Volatile var VISUAL_RADIUS_METERS = 128.0
  // 7.82 C11: ventana de texturas 256 (era 512): solo lo cercano
  // primero; lo lejano llega después por el avance de Far.
  const val TEXTURE_IDS_WINDOW = 256
  const val TEXTURE_REQUESTS_PER_KICK = 48
  // 7.83 C16: edad máxima de un snapshot de texturas dibujadas para que
  // cuente como "dibujado" en textureNeeds(); más viejo = fallback.
  const val DRAWN_TEX_MAX_AGE_MS = 2500L
  // 7.84 A5/D2: rescate UDP (era 4; el default de GfxSettings es 6).
  @Volatile var UDP_TEXTURE_ACTIVE = 6
  @Volatile var MESH_VISIBLE_WINDOW = 384
  @Volatile var OBJECT_PUBLISH_BUDGET = 1800

  /** 7.84 D2: aplica los ajustes de GfxSettings a las constantes vivas. */
  fun applyGfxSettings() {
    try {
      VISUAL_RADIUS_METERS = GfxSettings.drawDistanceM.toDouble()
      TARGET_FAR_METERS = GfxSettings.drawDistanceM.toFloat()
      UDP_TEXTURE_ACTIVE = GfxSettings.udpRescue
      MESH_VISIBLE_WINDOW = GfxSettings.meshWindow
      OBJECT_PUBLISH_BUDGET = GfxSettings.objectBudget
    } catch (_: Throwable) {}
  }

  @Volatile var serverFarMeters: Float = START_FAR_METERS
    private set
  @Volatile var lastFarStepMs: Long = 0L
    private set

  @Synchronized fun reset(now: Long = System.currentTimeMillis()) {
    serverFarMeters = START_FAR_METERS
    lastFarStepMs = now
  }

  @Synchronized fun advanceFar(now: Long = System.currentTimeMillis()): Float {
    if (serverFarMeters >= TARGET_FAR_METERS) {
      serverFarMeters = TARGET_FAR_METERS
      return serverFarMeters
    }
    if (lastFarStepMs == 0L) lastFarStepMs = now
    if (now - lastFarStepMs >= FAR_STEP_SECONDS) {
      val steps = ((now - lastFarStepMs) / FAR_STEP_SECONDS).coerceAtMost(8L)
      repeat(steps.toInt()) {
        serverFarMeters = minOf(
          TARGET_FAR_METERS,
          serverFarMeters + TARGET_FAR_METERS * FAR_STEP_FRACTION
        )
      }
      lastFarStepMs += steps * FAR_STEP_SECONDS
    }
    return serverFarMeters
  }
}
