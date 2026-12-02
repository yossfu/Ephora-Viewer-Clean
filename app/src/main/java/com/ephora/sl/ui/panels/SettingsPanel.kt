package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import com.ephora.sl.BuildConfig
import com.ephora.sl.R
import com.ephora.sl.WorldRenderConfig

/**
 * Panel Configuración (7.80, spec §7.9): secciones Conexión, 3D,
 * Rendimiento, Chat, Apariencia, Caché, Cuenta y Diagnóstico.
 *
 * La sección Diagnóstico conserva las vistas que MainActivity ya cableaba
 * por findViewById (console, botones Caps/UDP/Stream/Subir, techBox,
 * login técnico...): MainActivity las cablea, este panel no las toca.
 *
 * Valores reales mostrados (onShow): versión de BuildConfig y las
 * constantes de WorldRenderConfig (radio visual, texturas UDP activas,
 * peticiones por kick, ventana de mesh, presupuesto de objetos). Lo que
 * aún no hace nada dice "próximamente" en el layout.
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
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    try {
      setText(R.id.settingsVersion, "Versión: " + BuildConfig.VERSION_NAME)
    } catch (_: Throwable) {}
    try {
      setText(R.id.settingsValRadius, "Radio visual: " + WorldRenderConfig.VISUAL_RADIUS_METERS.toString() + " m")
    } catch (_: Throwable) {}
    try {
      setText(R.id.settingsValTexActive, "Texturas UDP activas: " + WorldRenderConfig.UDP_TEXTURE_ACTIVE.toString())
    } catch (_: Throwable) {}
    try {
      setText(R.id.settingsValTexKick, "Peticiones de textura por kick: " + WorldRenderConfig.TEXTURE_REQUESTS_PER_KICK.toString())
    } catch (_: Throwable) {}
    try {
      setText(R.id.settingsValMesh, "Ventana de mesh visible: " + WorldRenderConfig.MESH_VISIBLE_WINDOW.toString())
    } catch (_: Throwable) {}
    try {
      setText(R.id.settingsValObjBudget, "Presupuesto de objetos: " + WorldRenderConfig.OBJECT_PUBLISH_BUDGET.toString())
    } catch (_: Throwable) {}
  }
}
