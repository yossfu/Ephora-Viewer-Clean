package com.ephora.sl.ui

import android.view.View
import com.ephora.sl.R

/**
 * 7.96 barra superior como fila de iconos del menú (orden UI explícita
 * del usuario): sin nombre de región, sin drawer. Vertical: chat (con
 * insignia real de no leídos), mapa, landmarks, avatar, vestuarios,
 * buscar + flecha ›. Apaisado suma amigos, grupos, mundo, inventario,
 * objetos y casa (los layouts por orientación ya lo resuelven: los ids
 * que no existen devuelven null y no se cablean).
 */
class TopBar(private val root: View, private val cb: Callbacks) {

  interface Callbacks {
    fun onTopAction(action: String)
  }

  private fun wire(id: Int, action: String) {
    try {
      root.findViewById<View>(id)?.setOnClickListener { try { cb.onTopAction(action) } catch (_: Throwable) {} }
    } catch (_: Throwable) {}
  }

  init {
    wire(R.id.topChat, "chat")
    wire(R.id.topMap, "map")
    wire(R.id.topLandmark, "land")
    wire(R.id.topAvatar, "avatar")
    wire(R.id.topOutfit, "vest")
    wire(R.id.topSearch, "buscar")
    wire(R.id.topFriends, "amigos")
    wire(R.id.topGroups, "grupos")
    wire(R.id.topMundo, "mundo")
    wire(R.id.topInv, "inv")
    wire(R.id.topObj, "obj")
    wire(R.id.topCasa, "casa")
    wire(R.id.topMore, "more")
  }

  /** Insignia real de mensajes no leídos; sin mensajes, no hay insignia. */
  fun setUnread(n: Int) {
    try {
      val badge = root.findViewById<View>(R.id.topChatBadge) ?: return
      if (n > 0) {
        badge.visibility = View.VISIBLE
        try { (badge as? android.widget.TextView)?.text = if (n > 99) "99+" else n.toString() } catch (_: Throwable) {}
      } else {
        badge.visibility = View.GONE
      }
    } catch (_: Throwable) {}
  }

  /** 7.96 sin-op a propósito: el nombre de la región ya no se muestra
   * en la barra (orden del usuario); la posición sigue en el Mapa y en
   * el reporte (POS-SIM/POS-COARSE intactos). */
  fun setRegionText(text: String) {
  }

  /** 7.96 sin-op a propósito: la fila la resuelven los layouts por
   * orientación (layout-port / layout-land). */
  fun applyOrientation(portrait: Boolean) {
  }
}
