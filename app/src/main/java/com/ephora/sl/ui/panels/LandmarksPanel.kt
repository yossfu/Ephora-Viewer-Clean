package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import com.ephora.sl.InventoryManager
import com.ephora.sl.LoginManager
import com.ephora.sl.R
import com.ephora.sl.WorldMapManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Panel Landmarks (7.80, spec §7.5; Bloque 2 en 8.24).
 *
 * En Lumiya no hay pantalla propia: son la carpeta Landmarks del
 * inventario. Este panel carga automáticamente los ítems con
 * AssetType 3 (Landmark) de la carpeta Landmarks (FolderType 3) vía
 * InventoryManager y los publica en WorldMapManager (landmarksProvider).
 * Al tocar un landmark aparece "Teleportar" (TeleportLandmarkRequest,
 * Low 65) con su asset ID. Sin sesión/carpeta, estado vacío honesto.
 */
class LandmarksPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "landmarks"
  override val title = "Landmarks"
  override val layoutRes = R.layout.panel_landmarks

  private var selected: WorldMapManager.Landmark? = null
  private var loading = false

  override fun onBind() {
    find<Button>(R.id.landmarksCreate)?.setOnClickListener {
      setVisible(R.id.landmarksNote, true)
    }
    find<ListView>(R.id.landmarksList)?.setOnItemClickListener { _, _, pos, _ ->
      try {
        val lm = WorldMapManager.landmarks().getOrNull(pos) ?: return@setOnItemClickListener
        selected = lm
        val b = find<Button>(R.id.landmarksTp)
        b?.text = ctx.getString(R.string.landmarks_tp_to, lm.name)
        setVisible(R.id.landmarksTp, true)
      } catch (_: Throwable) {}
    }
    find<Button>(R.id.landmarksTp)?.setOnClickListener {
      val lm = selected ?: return@setOnClickListener
      CoroutineScope(Dispatchers.IO).launch {
        try {
          val ok = WorldMapManager.teleportLandmark(lm.assetId)
          try {
            root.post {
              try {
                toast(
                  if (ok) ctx.getString(R.string.landmarks_tp_sent, lm.name)
                  else ctx.getString(R.string.landmarks_tp_fail)
                )
              } catch (_: Throwable) {}
            }
          } catch (_: Throwable) {}
        } catch (_: Throwable) {}
      }
    }
  }

  override fun onShow() {
    setVisible(R.id.landmarksNote, false)
    selected = null
    setVisible(R.id.landmarksTp, false)
    val rootId = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
    if (rootId.isBlank()) {
      showEmpty()
      return
    }
    val cached = InventoryManager.cachedLandmarks()
    if (cached.isNotEmpty()) {
      showList(cached)
      // Refrescar en segundo plano por si hubo cambios.
      refreshQuiet()
    } else {
      setVisible(R.id.landmarksList, false)
      setVisible(R.id.landmarksEmpty, true)
      // 8.26 (punto 1): progreso visible en el propio panel (hilo Main).
      try { find<android.widget.TextView>(R.id.landmarksEmpty)?.text = ctx.getString(R.string.landmarks_loading) } catch (_: Throwable) {}
      refreshQuiet()
    }
  }

  private fun refreshQuiet() {
    if (loading) return
    loading = true
    CoroutineScope(Dispatchers.IO).launch {
      val lms = try { InventoryManager.landmarks() } catch (_: Throwable) { emptyList() }
      try {
        root.post {
          try {
            loading = false
            if (lms.isEmpty()) showEmpty() else showList(lms)
          } catch (_: Throwable) {}
        }
      } catch (_: Throwable) {}
    }
  }

  private fun showList(lms: List<WorldMapManager.Landmark>) {
    try {
      setVisible(R.id.landmarksEmpty, false)
      val lv = find<ListView>(R.id.landmarksList)
      lv?.adapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, lms.map { it.name })
      setVisible(R.id.landmarksList, true)
    } catch (_: Throwable) {}
  }

  private fun showEmpty() {
    try {
      setVisible(R.id.landmarksList, false)
      setVisible(R.id.landmarksEmpty, true)
    } catch (_: Throwable) {}
  }
}
