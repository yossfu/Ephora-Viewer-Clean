package com.ephora.sl.ui.panels

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.ephora.sl.BuildConfig
import com.ephora.sl.GfxSettings
import com.ephora.sl.R
import com.ephora.sl.TexDiskCache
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

  /** 7.94: lo cablea MainActivity: abre el selector de carpeta (SAF). */
  var onPickFolder: (() -> Unit)? = null

  /** Lo cablea MainActivity: aplicar el tamaño de UI elegido. */
  var onUiScale: (() -> Unit)? = null

  /** 7.97: lo cablea MainActivity: aplicar la resolución de render. */
  var onRenderScale: (() -> Unit)? = null

  private var gfxWired = false
  private var uiWired = false
  private var uiRow: LinearLayout? = null
  // 7.94: vistas de la sección de disco (creadas por código para no tocar
  // el layout XML congelado).
  private var diskWired = false
  private var diskSpinner: Spinner? = null
  private var diskBtn: Button? = null
  private var diskState: TextView? = null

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
    wireRenderScale()
    wireDiskCache()
    wireUiScale()
  }

  // 7.97: resolución de render en % (como el visor SL). 70% por
  // defecto: medio fill-rate, la UI no se toca. Vistas por código
  // (XML congelado) y aplica en vivo sin reiniciar.
  private var renderWired = false
  private var renderSpinner: Spinner? = null
  private fun wireRenderScale() {
    if (renderWired) return
    renderWired = true
    try {
      val anchor = find<View>(R.id.gfxStatus) ?: return
      val body = anchor.parent as? LinearLayout ?: return
      val idx = body.indexOfChild(anchor)
      val d = ctx.resources.displayMetrics.density
      val label = TextView(ctx)
      label.text = "Resolución de render (%)"
      label.textSize = 13f
      label.setTextColor(0xFFE8EDF7.toInt())
      label.setPadding(0, (8 * d).toInt(), 0, 0)
      body.addView(label, idx)
      val opts = listOf("40", "50", "60", "70", "80", "90", "100")
      val sp = Spinner(ctx)
      sp.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (48 * d).toInt())
      val adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, opts)
      adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
      sp.adapter = adapter
      sp.setSelection(opts.indexOf(GfxSettings.renderScalePct.toString()).coerceAtLeast(0), false)
      sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          try {
            val picked = opts.getOrNull(position) ?: return
            if (picked == GfxSettings.renderScalePct.toString()) return
            GfxSettings.renderScalePct = picked.toIntOrNull() ?: 70
            try { GfxSettings.save(ctx) } catch (_: Throwable) {}
            try { onRenderScale?.invoke() } catch (_: Throwable) {}
            refreshRender()
            refreshGfx()
          } catch (_: Throwable) {}
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
      body.addView(sp, idx + 1)
      renderSpinner = sp
      val note = TextView(ctx)
      note.text = "70% por defecto (rinde más). 100% = nítido total. Aplica en vivo"
      note.textSize = 12f
      note.setTextColor(0xFF9AA7BD.toInt())
      note.setPadding(0, (2 * d).toInt(), 0, 0)
      body.addView(note, idx + 2)
      refreshRender()
    } catch (_: Throwable) {}
  }

  private fun refreshRender() {
    try {
      val want = GfxSettings.renderScalePct.toString()
      val s = renderSpinner ?: return
      val adapter = s.adapter as? ArrayAdapter<String> ?: return
      var idx = -1
      for (i in 0 until adapter.count) if (adapter.getItem(i) == want) { idx = i; break }
      if (idx >= 0) s.setSelection(idx, false)
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    try {
      setText(R.id.settingsVersion, "Versión: " + BuildConfig.VERSION_NAME)
    } catch (_: Throwable) {}
    refreshGfx()
    refreshRender()
    refreshUiScale()
  }

  // 7.96: tamaño de la interfaz (vistas por código, como la caché 7.94:
  // el XML está congelado salvo orden UI y esto evita tocarlo). Chica /
  // Normal / Grande; MainActivity aplica el factor en caliente.
  private fun wireUiScale() {
    if (uiWired) return
    uiWired = true
    try {
      val anchor = find<View>(R.id.settingsClearCache) ?: return
      val body = anchor.parent as? LinearLayout ?: return
      val idx0 = body.indexOfChild(anchor)
      val d = ctx.resources.displayMetrics.density
      val label = TextView(ctx)
      label.text = "Tamaño de la interfaz"
      label.textSize = 13f
      label.setTextColor(0xFFE8EDF7.toInt())
      label.setPadding(0, (8 * d).toInt(), 0, 0)
      body.addView(label, idx0)
      val row = LinearLayout(ctx)
      row.orientation = LinearLayout.HORIZONTAL
      body.addView(row, idx0 + 1)
      uiRow = row
      for (name in listOf("Chica", "Normal", "Grande")) {
        try {
          val b = Button(ctx)
          val lp = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f)
          b.layoutParams = lp
          b.tag = name
          b.textSize = 13f
          b.setOnClickListener {
            try {
              GfxSettings.uiScaleLabel = name
            } catch (_: Throwable) {}
            try {
              GfxSettings.save(ctx)
            } catch (_: Throwable) {}
            try {
              onUiScale?.invoke()
            } catch (_: Throwable) {}
            try {
              refreshUiScale()
            } catch (_: Throwable) {}
          }
          row.addView(b)
        } catch (_: Throwable) {}
      }
      val note = TextView(ctx)
      note.text = "Achica o agranda la barra superior, los botones, la palanca y el chat"
      note.textSize = 12f
      note.setTextColor(0xFF9AA7BD.toInt())
      note.setPadding(0, (2 * d).toInt(), 0, 0)
      body.addView(note, idx0 + 2)
      refreshUiScale()
    } catch (_: Throwable) {}
  }

  private fun refreshUiScale() {
    try {
      val row = uiRow ?: return
      for (i in 0 until row.childCount) {
        try {
          val b = row.getChildAt(i) as? Button ?: continue
          val name = b.tag as? String ?: continue
          b.text = if (name == GfxSettings.uiScaleLabel) "● " + name else name
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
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

  // 7.94: sección de caché en disco (vistas por código: el XML está
  // congelado). Spinner de tope (0 = off, se aplica en caliente) +
  // botón de carpeta (abre el SAF que cablea MainActivity; si ya hay
  // carpeta, el botón la quita y vuelve a la interna) + estado real.
  private fun wireDiskCache() {
    if (diskWired) return
    diskWired = true
    try {
      val scroll = root as? ScrollView ?: return
      val body = scroll.getChildAt(0) as? LinearLayout ?: return
      val anchor = find<View>(R.id.gfxStatus) ?: return
      var idx = body.indexOfChild(anchor) + 1
      val d = ctx.resources.displayMetrics.density
      val label = TextView(ctx)
      label.text = "Caché de texturas en disco"
      label.textSize = 13f
      label.setTextColor(0xFFE8EDF7.toInt())
      label.setPadding(0, (8 * d).toInt(), 0, 0)
      body.addView(label, idx++)
      val opts = listOf("0", "256", "512", "1024", "2048")
      val sp = Spinner(ctx)
      sp.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (48 * d).toInt())
      val adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, opts)
      adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
      sp.adapter = adapter
      sp.setSelection(opts.indexOf(GfxSettings.textureDiskCacheMB.toString()).coerceAtLeast(0), false)
      sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          try {
            val picked = opts.getOrNull(position) ?: return
            if (picked == GfxSettings.textureDiskCacheMB.toString()) return
            GfxSettings.textureDiskCacheMB = picked.toIntOrNull() ?: 512
            try { GfxSettings.save(ctx) } catch (_: Throwable) {}
            try { TexDiskCache.refresh(null) } catch (_: Throwable) {}
            refreshDisk()
          } catch (_: Throwable) {}
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
      body.addView(sp, idx++)
      diskSpinner = sp
      val note = TextView(ctx)
      note.text = "0 = sin disco. Persiste entre sesiones; el tope se aplica en caliente"
      note.textSize = 12f
      note.setTextColor(0xFF9AA7BD.toInt())
      note.setPadding(0, (2 * d).toInt(), 0, 0)
      body.addView(note, idx++)
      val btn = Button(ctx)
      btn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (48 * d).toInt())
      btn.setOnClickListener {
        try {
          if (GfxSettings.textureCacheFolderUri.isNotBlank()) {
            GfxSettings.textureCacheFolderUri = ""
            try { GfxSettings.save(ctx) } catch (_: Throwable) {}
            try { TexDiskCache.refresh(null) } catch (_: Throwable) {}
            refreshDisk()
            try { toast("Caché en disco: carpeta interna") } catch (_: Throwable) {}
          } else {
            try { onPickFolder?.invoke() } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
      }
      body.addView(btn, idx++)
      diskBtn = btn
      val st = TextView(ctx)
      st.textSize = 12f
      st.setTextColor(0xFF9AA7BD.toInt())
      st.setPadding(0, (6 * d).toInt(), 0, 0)
      body.addView(st, idx++)
      diskState = st
      refreshDisk()
    } catch (_: Throwable) {}
  }

  private fun refreshDisk() {
    try {
      val want = GfxSettings.textureDiskCacheMB.toString()
      val s = diskSpinner ?: return
      val adapter = s.adapter as? ArrayAdapter<String> ?: return
      var idx = -1
      for (i in 0 until adapter.count) if (adapter.getItem(i) == want) { idx = i; break }
      if (idx >= 0) s.setSelection(idx, false)
    } catch (_: Throwable) {}
    try {
      val hasFolder = GfxSettings.textureCacheFolderUri.isNotBlank()
      diskBtn?.text = if (hasFolder) "Quitar carpeta (usar interna)" else "Elegir carpeta de caché"
    } catch (_: Throwable) {}
    try { diskState?.text = TexDiskCache.statusLine() } catch (_: Throwable) {}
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
        "En uso: distancia " + WorldRenderConfig.VISUAL_RADIUS_METERS.toInt() + " m · render " + GfxSettings.renderScalePct + "% · workers HTTP " + workersTxt + " (pedidos " + GfxSettings.textureWorkers + ", se aplican al reiniciar) · caché " + GfxSettings.textureCacheBitmaps + " bitmaps · calidad " + GfxSettings.textureQuality + " (máx " + GfxSettings.maxTextureDimension() + " px) · rescate UDP " + WorldRenderConfig.UDP_TEXTURE_ACTIVE + " · objetos " + WorldRenderConfig.OBJECT_PUBLISH_BUDGET + " · mesh " + WorldRenderConfig.MESH_VISIBLE_WINDOW)
    } catch (_: Throwable) {}
    try { refreshDisk() } catch (_: Throwable) {}
  }
}
