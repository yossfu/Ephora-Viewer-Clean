package com.ephora.sl

import android.content.Context

/**
 * 7.84 D1: ajustes gráficos reales, persistentes en SharedPreferences
 * "ephora_gfx". Los 7 ajustes existen en el renderer/transporte y se
 * cablean en WorldRenderConfig / TexFetch / ImageAssets (D2); el panel
 * de Config los controla (D3). Sin sombras, partículas, agua ni
 * antialiasing: no existen en el renderer y ofrecerlos sería falso.
 *
 * Qué aplica en caliente y qué al reiniciar:
 * - en caliente (próximo frame/publish/kick): distancia, rescate UDP,
 *   objetos, mesh, caché (límite de evicción) y calidad (nuevas
 *   decodificaciones).
 * - al reiniciar la app: trabajadores de texturas (el pool se crea una
 *   vez en el init de TexFetch).
 */
object GfxSettings {
  private const val PREFS = "ephora_gfx"

  @Volatile var drawDistanceM = 128
  @Volatile var textureWorkers = 8
  @Volatile var textureCacheBitmaps = 384
  @Volatile var textureQuality = "Alto"
  @Volatile var udpRescue = 6
  @Volatile var objectBudget = 1800
  @Volatile var meshWindow = 384

  fun load(ctx: Context) {
    try {
      val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      drawDistanceM = p.getInt("drawDistanceM", 128).coerceIn(64, 256)
      textureWorkers = p.getInt("textureWorkers", 8).coerceIn(2, 8)
      textureCacheBitmaps = p.getInt("textureCacheBitmaps", 384).coerceIn(192, 768)
      textureQuality = p.getString("textureQuality", "Alto") ?: "Alto"
      if (textureQuality != "Alto" && textureQuality != "Media" && textureQuality != "Baja") textureQuality = "Alto"
      udpRescue = p.getInt("udpRescue", 6).coerceIn(2, 6)
      objectBudget = p.getInt("objectBudget", 1800).coerceIn(900, 3600)
      meshWindow = p.getInt("meshWindow", 384).coerceIn(192, 768)
    } catch (_: Throwable) {}
  }

  fun save(ctx: Context) {
    try {
      ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putInt("drawDistanceM", drawDistanceM)
        .putInt("textureWorkers", textureWorkers)
        .putInt("textureCacheBitmaps", textureCacheBitmaps)
        .putString("textureQuality", textureQuality)
        .putInt("udpRescue", udpRescue)
        .putInt("objectBudget", objectBudget)
        .putInt("meshWindow", meshWindow)
        .apply()
    } catch (_: Throwable) {}
  }

  fun resetToDefaults(ctx: Context) {
    drawDistanceM = 128
    textureWorkers = 8
    textureCacheBitmaps = 384
    textureQuality = "Alto"
    udpRescue = 6
    objectBudget = 1800
    meshWindow = 384
    save(ctx)
  }

  /** 7.84 D2: dimensión máxima al decodificar una textura. */
  fun maxTextureDimension(): Int = when (textureQuality) {
    "Media" -> 512
    "Baja" -> 256
    else -> 1024
  }
}
