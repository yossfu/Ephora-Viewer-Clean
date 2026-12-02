package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import com.ephora.sl.R

/**
 * Panel Landmarks (7.80, spec §7.5): esqueleto.
 *
 * Lista con estado vacío honesto. En Lumiya no hay pantalla propia de
 * landmarks: son la carpeta Landmarks del inventario; este panel lee esa
 * misma carpeta cuando el inventario esté cableado (H4). "Crear landmark
 * aquí" no crea nada falso: muestra la nota de que crear landmarks
 * necesita el inventario conectado (H4).
 */
class LandmarksPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "landmarks"
  override val title = "Landmarks"
  override val layoutRes = R.layout.panel_landmarks

  override fun onBind() {
    find<Button>(R.id.landmarksCreate)?.setOnClickListener {
      setVisible(R.id.landmarksNote, true)
    }
  }

  override fun onShow() {
    setVisible(R.id.landmarksNote, false)
  }
}
