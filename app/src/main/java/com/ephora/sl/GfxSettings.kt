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
  @Volatile var textureCacheBitmaps = 640
  @Volatile var textureQuality = "Media"
  @Volatile var udpRescue = 6
  @Volatile var objectBudget = 1800
  @Volatile var meshWindow = 384
  // 7.94: caché de texturas en DISCO (persiste entre sesiones). 0 = off.
  // Se lee en caliente (el tope se aplica al podar); la carpeta aplica al
  // elegirla. "" = interna (cacheDir/textures); si no, URI de árbol SAF.
  @Volatile var textureDiskCacheMB = 512
  @Volatile var textureCacheFolderUri = ""
  // 7.96: tamaño de la interfaz (orden UI del usuario): Chica 0.8,
  // Normal 1.0, Grande 1.18. Escala barra superior, botones de acción,
  // palanca y barra de chat. Sin zoom +/- en el mundo.
  @Volatile var uiScaleLabel = "Normal"
  // 7.97: resolución de render en % (como el visor SL: RenderResolution).
  // 70% por defecto: el EGL dibuja a 0.7x y el compositor escala; la
  // mitad de píxeles en el fill-rate, la UI sigue a resolución nativa.
  @Volatile var renderScalePct = 70

  fun load(ctx: Context) {
    try {
      val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      drawDistanceM = p.getInt("drawDistanceM", 128).coerceIn(64, 256)
      textureWorkers = p.getInt("textureWorkers", 8).coerceIn(2, 8)
      textureCacheBitmaps = p.getInt("textureCacheBitmaps", 640).coerceIn(192, 1024)
      textureQuality = p.getString("textureQuality", "Media") ?: "Media"
      if (textureQuality != "Alto" && textureQuality != "Media" && textureQuality != "Baja") textureQuality = "Media"
      udpRescue = p.getInt("udpRescue", 6).coerceIn(2, 6)
      objectBudget = p.getInt("objectBudget", 1800).coerceIn(900, 3600)
      meshWindow = p.getInt("meshWindow", 384).coerceIn(192, 768)
      textureDiskCacheMB = p.getInt("textureDiskCacheMB", 512).coerceIn(0, 4096)
      textureCacheFolderUri = p.getString("textureCacheFolderUri", "") ?: ""
      uiScaleLabel = p.getString("uiScaleLabel", "Normal") ?: "Normal"
      if (uiScaleLabel != "Chica" && uiScaleLabel != "Grande") uiScaleLabel = "Normal"
      renderScalePct = p.getInt("renderScalePct", 70).coerceIn(40, 100)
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
      .putInt("textureDiskCacheMB", textureDiskCacheMB)
      .putString("textureCacheFolderUri", textureCacheFolderUri)
      .putString("uiScaleLabel", uiScaleLabel)
      .putInt("renderScalePct", renderScalePct)
      .apply()
    } catch (_: Throwable) {}
  }

  fun resetToDefaults(ctx: Context) {
    drawDistanceM = 128
    textureWorkers = 8
    textureCacheBitmaps = 640
    textureQuality = "Media"
    udpRescue = 6
    objectBudget = 1800
    meshWindow = 384
    textureDiskCacheMB = 512
    textureCacheFolderUri = ""
    uiScaleLabel = "Normal"
    renderScalePct = 70
    save(ctx)
  }

  /** 7.84 D2: dimensión máxima al decodificar una textura. */
  fun maxTextureDimension(): Int = when (textureQuality) {
    "Media" -> 512
    "Baja" -> 256
    else -> 1024
  }

  /** 7.96 factor de escala de la interfaz (Chica 0.8, Normal 1.0, Grande 1.18). */
  fun uiScale(): Float = when (uiScaleLabel) {
    "Chica" -> 0.8f
    "Grande" -> 1.18f
    else -> 1f
  }

  /** 7.97 factor de resolución de render (0.4-1.0). */
  fun renderScale(): Float = renderScalePct.coerceIn(40, 100) / 100f
}
