package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import com.ephora.sl.AgentLoop
import com.ephora.sl.R
import com.ephora.sl.WorldMapManager

/**
 * Panel Mapa (7.80, spec §7.1; Bloque 1 en 8.23).
 *
 * Datos reales: posición propia (AgentLoop.px/py/pz, predicción) y gente
 * cercana (AgentLoop.nearLine / nearPos, CoarseLocationUpdate ya parseado),
 * más fondo con los tiles del mapa de SL (WorldMapManager, región actual
 * + 8 vecinas).
 *
 * El tap sobre el mapa guarda las coordenadas y muestra "Teleportar aquí
 * (X, Y)"; el teleport lo ejecuta MainActivity (onTeleportHere, con su
 * diálogo de confirmación), igual que el TP a casa.
 */
class MapPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "map"
  override val title = "Mapa"
  override val layoutRes = R.layout.panel_map

  /** Teleport a home (lo cablea MainActivity, con diálogo de confirmación). */
  var onTeleportHome: (() -> Unit)? = null

  /** Abrir el diálogo "Ir a coordenadas…" (lo cablea MainActivity). */
  var onOpenTpDialog: (() -> Unit)? = null

  /** Teleport al punto tocado (lo cablea MainActivity, con confirmación). */
  var onTeleportHere: ((Double, Double) -> Unit)? = null

  private var canvas: MapCanvas? = null
  private var tapX = -1.0
  private var tapY = -1.0

  override fun onBind() {
    canvas = find(R.id.mapCanvas)
    canvas?.onTap = { x, y ->
      tapX = x
      tapY = y
      setText(R.id.mapTapCoords, "Tocaste: %.0f, %.0f".format(x, y))
      try {
        val b = find<Button>(R.id.mapBtnTpHere)
        b?.text = ctx.getString(R.string.map_tp_here, x.toInt(), y.toInt())
        b?.visibility = android.view.View.VISIBLE
      } catch (_: Throwable) {}
    }
    find<Button>(R.id.mapBtnCenter)?.setOnClickListener {
      canvas?.centerOnMe()
      refresh()
    }
    find<Button>(R.id.mapBtnHome)?.setOnClickListener { onTeleportHome?.invoke() }
    find<Button>(R.id.mapBtnCoords)?.setOnClickListener { onOpenTpDialog?.invoke() }
    find<Button>(R.id.mapBtnZoomIn)?.setOnClickListener { canvas?.zoomIn() }
    find<Button>(R.id.mapBtnZoomOut)?.setOnClickListener { canvas?.zoomOut() }
    find<Button>(R.id.mapBtnTpHere)?.setOnClickListener {
      if (tapX >= 0 && tapY >= 0) {
        try { onTeleportHere?.invoke(tapX, tapY) } catch (_: Throwable) {}
      }
    }
    // Los tiles llegan en segundo plano: al llegar, repintar el mapa.
    try {
      WorldMapManager.onTilesChanged = {
        try { root.post { try { refresh() } catch (_: Throwable) {} } } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    tapX = -1.0
    tapY = -1.0
    try { find<Button>(R.id.mapBtnTpHere)?.visibility = android.view.View.GONE } catch (_: Throwable) {}
    try { WorldMapManager.ensureTilesFor(AgentLoop.regionHandle) } catch (_: Throwable) {}
    refresh()
  }

  override fun refresh() {
    try {
      setText(
        R.id.mapPos,
        "Tú: %.0f, %.0f, %.0f".format(AgentLoop.px, AgentLoop.py, AgentLoop.pz)
      )
      setText(R.id.mapNearby, AgentLoop.nearLine)
      canvas?.refreshData()
    } catch (_: Throwable) {}
  }
}
