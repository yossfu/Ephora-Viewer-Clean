package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import com.ephora.sl.AgentLoop
import com.ephora.sl.R
import kotlin.math.sqrt

/**
 * Panel Objetos (7.80, spec §7.10): objetos cercanos, datos reales.
 *
 * Fuente: AgentLoop.objetos (List<PrimDecoder.Prim>, ya publicados por el
 * loop) ordenados por distancia a la posición propia (AgentLoop.px/py/pz).
 * Cada fila muestra id local, tipo y distancia en metros. Tocar una fila
 * muestra su posición, tamaño y yaw en el detalle; tocar, sentarse y pagar
 * llegan próximamente (nota del layout) y los nombres de los objetos llegan
 * con sus propiedades (próximamente): nada inventado.
 *
 * Solo lectura: no se envía ningún paquete ni se selecciona nada en el
 * mundo desde aquí.
 */
class ObjectPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "object"
  override val title = "Objetos"
  override val layoutRes = R.layout.panel_object

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    val list = find<LinearLayout>(R.id.objectList) ?: return
    try { list.removeAllViews() } catch (_: Throwable) {}
    val px = try { AgentLoop.px } catch (_: Throwable) { 128.0 }
    val py = try { AgentLoop.py } catch (_: Throwable) { 128.0 }
    val pz = try { AgentLoop.pz } catch (_: Throwable) { 25.0 }
    val sorted = try {
      AgentLoop.objetos.sortedBy { p ->
        val dx = p.x - px
        val dy = p.y - py
        val dz = p.z - pz
        sqrt(dx * dx + dy * dy + dz * dz)
      }
    } catch (_: Throwable) { emptyList() }
    for (p in sorted) {
      val dx = p.x - px
      val dy = p.y - py
      val dz = p.z - pz
      val dist = sqrt(dx * dx + dy * dy + dz * dz)
      val row = Button(ctx)
      row.text = "Prim #" + p.id + " · tipo " + p.tipo + " · " + "%.1f".format(dist) + " m"
      row.textSize = 13f
      try {
        row.setOnClickListener {
          try {
            val detail = "Prim #" + p.id + " · tipo " + p.tipo +
              "\nPosición: " + "%.1f".format(p.x) + ", " + "%.1f".format(p.y) + ", " + "%.1f".format(p.z) +
              "\nTamaño: " + "%.2f".format(p.sx) + " × " + "%.2f".format(p.sy) + " × " + "%.2f".format(p.sz) +
              "\nYaw: " + "%.1f".format(p.yaw) + "°"
            setText(R.id.objectDetail, detail)
            setVisible(R.id.objectDetail, true)
          } catch (_: Throwable) {}
        }
      } catch (_: Throwable) {}
      try { list.addView(row) } catch (_: Throwable) {}
    }
    setVisible(R.id.objectEmpty, sorted.isEmpty())
    if (sorted.isEmpty()) setVisible(R.id.objectDetail, false)
  }
}
