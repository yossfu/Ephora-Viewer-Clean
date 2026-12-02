package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import com.ephora.sl.AgentLoop
import com.ephora.sl.R

/**
 * Panel Mapa (7.80, spec §7.1).
 *
 * Datos reales: posición propia (AgentLoop.px/py/pz, predicción) y gente
 * cercana (AgentLoop.nearLine / nearPos, CoarseLocationUpdate ya parseado).
 * El tap sobre el mapa solo muestra las coordenadas tocadas; el teleport
 * por toque llega en H3 y NO se ejecuta aquí.
 *
 * Acciones: solo callbacks; MainActivity las cablea (TP a casa y diálogo
 * de coordenadas, con sus confirmaciones).
 */
class MapPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "map"
  override val title = "Mapa"
  override val layoutRes = R.layout.panel_map

  /** Teleport a home (lo cablea MainActivity, con diálogo de confirmación). */
  var onTeleportHome: (() -> Unit)? = null

  /** Abrir el diálogo "Ir a coordenadas…" (lo cablea MainActivity). */
  var onOpenTpDialog: (() -> Unit)? = null

  private var canvas: MapCanvas? = null

  override fun onBind() {
    canvas = find(R.id.mapCanvas)
    canvas?.onTap = { x, y ->
      setText(R.id.mapTapCoords, "Tocaste: %.0f, %.0f".format(x, y))
    }
    find<Button>(R.id.mapBtnCenter)?.setOnClickListener {
      canvas?.centerOnMe()
      refresh()
    }
    find<Button>(R.id.mapBtnHome)?.setOnClickListener { onTeleportHome?.invoke() }
    find<Button>(R.id.mapBtnCoords)?.setOnClickListener { onOpenTpDialog?.invoke() }
    find<Button>(R.id.mapBtnZoomIn)?.setOnClickListener { canvas?.zoomIn() }
    find<Button>(R.id.mapBtnZoomOut)?.setOnClickListener { canvas?.zoomOut() }
  }

  override fun onShow() {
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
