package com.ephora.sl.ui.panels

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import com.ephora.sl.BuildConfig
import com.ephora.sl.GfxSettings
import com.ephora.sl.R
import com.ephora.sl.TexFetch
import com.ephora.sl.WorldRenderConfig

/**
 * Panel Configuración (7.80, spec §7.9; 7.84: sección Gráficos real).
 *
 * La sección Diagnóstico conserva las vistas que MainActivity ya cableaba
 * por findViewById (console, botones Caps/UDP/Stream/Subir, techBox,
 * login técnico...): MainActivity las cablea, este panel no las toca.
 *
 * Gráficos (7.84 D3): 7 controles reales sobre GfxSettings
 * (SharedPreferences "ephora_gfx"): distancia de dibujo, workers HTTP,
 * caché de texturas, calidad, rescate UDP, objetos visibles y ventana de
 * mesh. Cada cambio se guarda y se aplica a WorldRenderConfig en caliente,
 * salvo los workers HTTP (se crean al arrancar: se aplican al reiniciar
 * la app y la línea de estado lo dice). La línea de estado muestra los
 * valores EFECTIVOS en uso, no solo los pedidos. No hay sombras,
 * partículas, agua ni antialiasing: no existen en el renderer (GLES 2.0
 * a mano) y ofrecerlos sería funcionalidad falsa; la "compresión de
 * texturas" honesta es la calidad (resolución máxima de decodificación).
 *
 * Caché: el botón solo muestra la nota honesta (la limpieza real llega
 * con H4/H8); no borra nada. Cuenta: Cerrar sesión dispara onLogout y
 * MainActivity ejecuta el cierre real. No se envía ningún paquete.
 */
class SettingsPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "settings"
  override val title = "Configuración"
  override val layoutRes = R.layout.panel_settings

  /** Lo cablea MainActivity: cerrar la sesión real. */
  var onLogout: (() -> Unit)? = null

  private var gfxWired = false

  override fun onBind() {
    try {
      find<Button>(R.id.settingsLogout)?.setOnClickListener {
        try { onLogout?.invoke() } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    try {
      find<Button>(R.id.settingsClearCache)?.setOnClickListener {
        try { setVisible(R.id.settingsClearCacheNote, true) } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    wireGfx()
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    try {
      setText(R.id.settingsVersion, "Versión: " + BuildConfig.VERSION_NAME)
    } catch (_: Throwable) {}
    refreshGfx()
  }

  // 7.84 D3: un Spinner por ajuste. El listener compara el valor elegido
  // con el valor ACTUAL de GfxSettings: el setSelection inicial (y el de
  // refreshGfx tras un reset) dispara onItemSelected con el valor ya
  // vigente y el guard lo ignora; solo un cambio real guarda y aplica.
  private fun wireSpinner(spId: Int, options: List<String>, get: () -> String, set: (String) -> Unit) {
    val s = find<Spinner>(spId) ?: return
    try {
      val adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, options)
      adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
      s.adapter = adapter
      s.setSelection(options.indexOf(get()).coerceAtLeast(0), false)
      s.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          try {
            val picked = options.getOrNull(position) ?: return
            if (picked == get()) return
            set(picked)
            try { GfxSettings.save(ctx) } catch (_: Throwable) {}
            try { WorldRenderConfig.applyGfxSettings() } catch (_: Throwable) {}
            refreshGfx()
          } catch (_: Throwable) {}
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
    } catch (_: Throwable) {}
  }

  private fun wireGfx() {
    if (gfxWired) return
    gfxWired = true
    try { wireSpinner(R.id.gfxDist, listOf("64", "96", "128", "192", "256"), { GfxSettings.drawDistanceM.toString() }, { GfxSettings.drawDistanceM = it.toIntOrNull() ?: 128 }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxWorkers, listOf("2", "4", "8"), { GfxSettings.textureWorkers.toString() }, { GfxSettings.textureWorkers = it.toIntOrNull() ?: 8 }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxCache, listOf("192", "384", "768"), { GfxSettings.textureCacheBitmaps.toString() }, { GfxSettings.textureCacheBitmaps = it.toIntOrNull() ?: 384 }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxQuality, listOf("Alto", "Media", "Baja"), { GfxSettings.textureQuality }, { GfxSettings.textureQuality = it }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxUdp, listOf("2", "4", "6"), { GfxSettings.udpRescue.toString() }, { GfxSettings.udpRescue = it.toIntOrNull() ?: 6 }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxObjects, listOf("900", "1800", "3600"), { GfxSettings.objectBudget.toString() }, { GfxSettings.objectBudget = it.toIntOrNull() ?: 1800 }) } catch (_: Throwable) {}
    try { wireSpinner(R.id.gfxMesh, listOf("192", "384", "768"), { GfxSettings.meshWindow.toString() }, { GfxSettings.meshWindow = it.toIntOrNull() ?: 384 }) } catch (_: Throwable) {}
    try {
      find<Button>(R.id.gfxReset)?.setOnClickListener {
        try {
          GfxSettings.resetToDefaults(ctx)
          WorldRenderConfig.applyGfxSettings()
          refreshGfx()
          try { toast("Gráficos restablecidos a los valores por defecto") } catch (_: Throwable) {}
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }

  // 7.84 D5: el panel re-lee GfxSettings y muestra los valores EFECTIVOS
  // en uso (no los pedidos): workers en uso vs pedidos (los pedidos se
  // aplican al reiniciar), y el resto ya aplicado en caliente.
  private fun refreshGfx() {
    try {
      val spinners = listOf(
        R.id.gfxDist to GfxSettings.drawDistanceM.toString(),
        R.id.gfxWorkers to GfxSettings.textureWorkers.toString(),
        R.id.gfxCache to GfxSettings.textureCacheBitmaps.toString(),
        R.id.gfxQuality to GfxSettings.textureQuality,
        R.id.gfxUdp to GfxSettings.udpRescue.toString(),
        R.id.gfxObjects to GfxSettings.objectBudget.toString(),
        R.id.gfxMesh to GfxSettings.meshWindow.toString()
      )
      for ((spId, value) in spinners) {
        try {
          val s = find<Spinner>(spId) ?: continue
          val adapter = s.adapter as? ArrayAdapter<String> ?: continue
          var idx = -1
          for (i in 0 until adapter.count) if (adapter.getItem(i) == value) { idx = i; break }
          if (idx >= 0) s.setSelection(idx, false)
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    try {
      val workersInUse = try { TexFetch.workerCount() } catch (_: Throwable) { -1 }
      val workersTxt = if (workersInUse < 0) "?" else workersInUse.toString()
      setText(R.id.gfxStatus,
        "En uso: distancia " + WorldRenderConfig.VISUAL_RADIUS_METERS.toInt() + " m · workers HTTP " + workersTxt + " (pedidos " + GfxSettings.textureWorkers + ", se aplican al reiniciar) · caché " + GfxSettings.textureCacheBitmaps + " bitmaps · calidad " + GfxSettings.textureQuality + " (máx " + GfxSettings.maxTextureDimension() + " px) · rescate UDP " + WorldRenderConfig.UDP_TEXTURE_ACTIVE + " · objetos " + WorldRenderConfig.OBJECT_PUBLISH_BUDGET + " · mesh " + WorldRenderConfig.MESH_VISIBLE_WINDOW)
    } catch (_: Throwable) {}
  }
}
