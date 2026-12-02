package com.ephora.sl.ui.panels

import android.content.Context
import com.ephora.sl.AgentLoop
import com.ephora.sl.AvatarAppearanceState
import com.ephora.sl.LoginManager
import com.ephora.sl.R

/**
 * Panel Mi avatar (7.80): perfil propio con DATOS REALES y nada más.
 *
 * - Nombre: LoginManager.Session.firstLast ("Nombre.Apellido"); si no hay
 *   sesión, "Sin sesión".
 * - Posición: AgentLoop.px/py/pz (predicción del loop).
 * - Resumen de baked: AvatarAppearanceState.bakedLine() tal cual (UUID
 *   baked del avatar propio, 8 primeros caracteres + (ph) si son
 *   placeholders; nunca el UUID completo ni session_id/agent_id).
 *
 * El perfil completo (grupos, picks, primera vida) llega próximamente
 * (nota del layout). Solo lectura: no se envía ningún paquete.
 */
class AvatarPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "avatar"
  override val title = "Mi avatar"
  override val layoutRes = R.layout.panel_avatar

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    val name = try { LoginManager.Session.firstLast } catch (_: Throwable) { "" }
    try {
      setText(R.id.avatarName, if (name.isBlank()) "Sin sesión" else name)
    } catch (_: Throwable) {}
    try {
      setText(
        R.id.avatarPos,
        "Posición: " + "%.1f".format(AgentLoop.px) + ", " +
          "%.1f".format(AgentLoop.py) + ", " + "%.1f".format(AgentLoop.pz)
      )
    } catch (_: Throwable) {}
    try {
      setText(R.id.avatarBaked, AvatarAppearanceState.bakedLine())
    } catch (_: Throwable) {
      try { setText(R.id.avatarBaked, "Sin datos de apariencia") } catch (_: Throwable) {}
    }
  }
}
