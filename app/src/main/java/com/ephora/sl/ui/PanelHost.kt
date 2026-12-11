package com.ephora.sl.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.ephora.sl.R
import com.ephora.sl.ui.panels.BasePanel

/**
 * Gestor de paneles de la 7.80.
 *
 * Un solo panel abierto a la vez, flotando sobre el mundo 3D (el render
 * sigue vivo detrás). Apaisado: hoja lateral derecha al 40 % del ancho.
 * Vertical: bottom sheet al 70 % de la altura (el tirador alterna
 * 70 % <-> completo). Al girar, el panel abierto se reancla a su nueva
 * forma sin perder su estado (es la misma vista, solo cambia el contenedor).
 *
 * Los paneles se inflan todos al arrancar (addPanel) para que MainActivity
 * pueda encontrar por id las vistas que ya cableaba (chat, consola).
 */
class PanelHost(
  private val activity: Activity,
  private val slot: FrameLayout
) {
  private val panels = LinkedHashMap<String, BasePanel>()
  private var container: View? = null
  private var body: FrameLayout? = null
  private var headerTitle: TextView? = null
  private var current: BasePanel? = null
  private var expanded = false

  /** Se dispara al abrir un panel (id). Lo usa MainActivity (p. ej. Chat -> showList). */
  var onPanelOpened: ((String) -> Unit)? = null
  var onPanelClosed: (() -> Unit)? = null

  fun addPanel(panel: BasePanel) {
    panels[panel.id] = panel
    ensureContainer()
    try {
      val b = body ?: return
      // Quitar del padre anterior si lo tenía (re-inflado tras girar).
      try { (panel.root.parent as? android.view.ViewGroup)?.removeView(panel.root) } catch (_: Throwable) {}
      panel.root.visibility = View.GONE
      b.addView(panel.root, FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    } catch (_: Throwable) {}
  }

  fun openPanel(id: String): Boolean {
    val panel = panels[id] ?: return false
    try {
      ensureContainer()
      val cont = container ?: return false
      if (cont.visibility != View.VISIBLE) cont.visibility = View.VISIBLE
      current?.let { if (it !== panel) { try { it.onHide() } catch (_: Throwable) {}; try { it.root.visibility = View.GONE } catch (_: Throwable) {} } }
      current = panel
      try { headerTitle?.text = panel.title } catch (_: Throwable) {}
      try { panel.root.visibility = View.VISIBLE } catch (_: Throwable) {}
      try { panel.onShow() } catch (_: Throwable) {}
      try { onPanelOpened?.invoke(id) } catch (_: Throwable) {}
      return true
    } catch (_: Throwable) { return false }
  }

  fun closePanel() {
    try {
      current?.let { try { it.onHide() } catch (_: Throwable) {}; try { it.root.visibility = View.GONE } catch (_: Throwable) {} }
      current = null
      try { container?.visibility = View.GONE } catch (_: Throwable) {}
      expanded = false
      try { onPanelClosed?.invoke() } catch (_: Throwable) {}
    } catch (_: Throwable) {}
  }

  fun isOpen(): Boolean = try { current != null && container?.visibility == View.VISIBLE } catch (_: Throwable) { false }

  fun currentId(): String? = try { current?.id } catch (_: Throwable) { null }

  fun refreshCurrent() {
    try { current?.refresh() } catch (_: Throwable) {}
  }

  fun refreshAll() {
    try { for (p in panels.values) { try { p.refresh() } catch (_: Throwable) {} } } catch (_: Throwable) {}
  }

  /** Alterna el tamaño del panel (vertical: 70 % <-> completo; apaisado: 40 % <-> 60 %). */
  fun toggleExpand() {
    try {
      expanded = !expanded
      applyContainerSize()
    } catch (_: Throwable) {}
  }

  /** Llamar desde MainActivity.onConfigurationChanged. */
  fun onOrientationChanged() {
    try {
      expanded = false
      applyContainerSize()
    } catch (_: Throwable) {}
  }

  private fun ensureContainer() {
    if (container != null) return
    try {
      val inflater = LayoutInflater.from(activity)
      val c = inflater.inflate(R.layout.panel_container, slot, false)
      container = c
      body = c.findViewById(R.id.panelBody)
      headerTitle = c.findViewById(R.id.panelTitle)
      try {
        c.findViewById<Button>(R.id.panelClose)?.setOnClickListener { closePanel() }
      } catch (_: Throwable) {}
      try {
        c.findViewById<Button>(R.id.panelExpand)?.setOnClickListener { toggleExpand() }
      } catch (_: Throwable) {}
      slot.addView(c)
      c.visibility = View.GONE
      applyContainerSize()
    } catch (_: Throwable) {}
  }

  private fun applyContainerSize() {
    try {
      val c = container ?: return
      val dm = activity.resources.displayMetrics
      val portrait = activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
      val lp = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
      if (portrait) {
        lp.width = FrameLayout.LayoutParams.MATCH_PARENT
        lp.height = if (expanded) FrameLayout.LayoutParams.MATCH_PARENT else (dm.heightPixels * 0.70).toInt()
        lp.gravity = Gravity.BOTTOM
      } else {
        lp.width = if (expanded) (dm.widthPixels * 0.60).toInt() else (dm.widthPixels * 0.40).toInt()
        lp.height = FrameLayout.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.END
      }
      c.layoutParams = lp
      c.requestLayout()
    } catch (_: Throwable) {}
  }
}
