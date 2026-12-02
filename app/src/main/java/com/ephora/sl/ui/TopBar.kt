package com.ephora.sl.ui

import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import com.ephora.sl.R

/**
 * Barra superior estilo Genshin de la 7.80: siempre visible y translúcida
 * sobre el mundo 3D.
 *
 * De izquierda a derecha: ☰ menú (abre el drawer) · nombre de la región +
 * posición (toca -> abre el Mapa) · Chat (con insignia real de no leídos)
 * · Mapa · Inventario · Ajustes.
 *
 * En vertical se condensa: quedan ☰, región, Chat y Ajustes; Mapa e
 * Inventario pasan al drawer. La barra se oculta sola tras 5 s sin tocar
 * en modo inmersivo (lo gestiona MainActivity); reaparece al tocar arriba.
 */
class TopBar(private val root: View, private val cb: Callbacks) {

  interface Callbacks {
    fun onMenu()
    fun onChat()
    fun onMap()
    fun onInventory()
    fun onSettings()
    fun onRegion()
  }

  private val btnMenu: ImageButton? = root.findViewById(R.id.topMenu)
  private val regionText: TextView? = root.findViewById(R.id.topRegion)
  private val btnChat: ImageButton? = root.findViewById(R.id.topChat)
  private val badge: TextView? = root.findViewById(R.id.topChatBadge)
  private val btnMap: ImageButton? = root.findViewById(R.id.topMap)
  private val btnInv: ImageButton? = root.findViewById(R.id.topInv)
  private val btnSettings: ImageButton? = root.findViewById(R.id.topSettings)

  init {
    try { btnMenu?.setOnClickListener { try { cb.onMenu() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { btnChat?.setOnClickListener { try { cb.onChat() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { btnMap?.setOnClickListener { try { cb.onMap() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { btnInv?.setOnClickListener { try { cb.onInventory() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { btnSettings?.setOnClickListener { try { cb.onSettings() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { regionText?.setOnClickListener { try { cb.onRegion() } catch (_: Throwable) {} } } catch (_: Throwable) {}
  }

  /** Texto del centro: posición propia + gente cercana (sin nombre de región:
   *  el nombre aún no lo entrega ninguna fuente del cliente; H3 lo añade). */
  fun setRegionText(text: String) {
    try { regionText?.text = text } catch (_: Throwable) {}
  }

  /** Insignia real de mensajes no leídos; sin mensajes, no hay insignia. */
  fun setUnread(n: Int) {
    try {
      if (n > 0) {
        badge?.visibility = View.VISIBLE
        badge?.text = if (n > 99) "99+" else n.toString()
      } else {
        badge?.visibility = View.GONE
      }
    } catch (_: Throwable) {}
  }

  /** En vertical se esconden Mapa e Inventario (viven en el drawer). */
  fun applyOrientation(portrait: Boolean) {
    try {
      btnMap?.visibility = if (portrait) View.GONE else View.VISIBLE
      btnInv?.visibility = if (portrait) View.GONE else View.VISIBLE
    } catch (_: Throwable) {}
  }
}
