package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import com.ephora.sl.AvatarAppearanceState
import com.ephora.sl.InventoryManager
import com.ephora.sl.LoginManager
import com.ephora.sl.OutfitManager
import com.ephora.sl.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Panel Vestuarios (7.80, spec §7.4; Bloque 2 en 8.24).
 *
 * Atuendo actual: línea de baked del avatar propio
 * (AvatarAppearanceState.bakedLine()) + estado de la última operación.
 * Lista de outfits: subcarpetas de la carpeta Outfits (FolderType 47,
 * respaldo My Outfits 48) del inventario real; al elegir uno se visten
 * sus prendas y objetos de una vez (RezMultiple firstDetachAll +
 * AgentIsNowWearing + bake). Sin inventario, estado vacío honesto.
 */
class OutfitsPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "outfits"
  override val title = "Vestuarios"
  override val layoutRes = R.layout.panel_outfits

  private var listBox: LinearLayout? = null
  private var loading = false

  override fun onBind() {
    try {
      val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 12, 0, 0)
      }
      (find<android.view.View>(R.id.outfitsBaked)?.parent as? LinearLayout)?.addView(box)
      listBox = box
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    try {
      setText(R.id.outfitsBaked, AvatarAppearanceState.bakedLine())
    } catch (_: Throwable) {}
    loadOutfits()
  }

  private fun loadOutfits() {
    val box = listBox ?: return
    val rootId = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
    if (rootId.isBlank()) return
    if (loading) return
    loading = true
    CoroutineScope(Dispatchers.IO).launch {
      val folders = try { InventoryManager.outfitFolders() } catch (_: Throwable) { emptyList() }
      try {
        root.post {
          try {
            loading = false
            box.removeAllViews()
            try {
              setVisible(R.id.outfitsEmpty, folders.isEmpty())
            } catch (_: Throwable) {}
            for (f in folders.take(100)) {
              val b = Button(ctx).apply {
                text = if (f.name.isNotBlank()) f.name else f.folderId.take(8)
                setTextColor(0xFFE8EDF7.toInt())
                textSize = 14f
                setBackgroundResource(android.R.drawable.list_selector_background)
                setPadding(8, 16, 8, 16)
              }
              b.setOnClickListener { wearOutfit(f.folderId, f.name) }
              box.addView(b)
            }
          } catch (_: Throwable) {}
        }
      } catch (_: Throwable) {}
    }
  }

  private fun wearOutfit(folderId: String, name: String) {
    try {
      setText(R.id.outfitsBaked, ctx.getString(R.string.outfits_wearing, name.take(40)))
      CoroutineScope(Dispatchers.IO).launch {
        val msg = try { OutfitManager.wearOutfit(folderId) } catch (_: Throwable) { "Error al vestir" }
        try {
          root.post {
            try {
              setText(R.id.outfitsBaked, AvatarAppearanceState.bakedLine() + "\n" + msg)
              toast(msg)
            } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }
}
