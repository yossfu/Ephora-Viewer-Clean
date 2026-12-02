package com.ephora.sl.ui.panels

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ephora.sl.R

/**
 * Panel Inventario (7.80, spec §7.2): esqueleto.
 *
 * Muestra las carpetas del sistema como estructura visible, cada una con
 * "aún no cargado": el contenido real llega en H4 (FetchInventory2 /
 * FetchInventoryDescendents2 / FetchLib2; hoy esas caps se piden en el
 * seed pero jamás se llaman). Al tocar una carpeta el detalle dice
 * "Esta carpeta aún no está cargada (H4)". El buscador muestra el estado
 * honesto, sin resultados inventados.
 *
 * La fila Landmarks expone onOpenLandmarks para que MainActivity abra el
 * panel Landmarks (misma fuente: carpeta Landmarks del inventario, §7.5).
 */
class InventoryPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "inventory"
  override val title = "Inventario"
  override val layoutRes = R.layout.panel_inventory

  /** Abrir el panel Landmarks (lo cablea MainActivity). */
  var onOpenLandmarks: (() -> Unit)? = null

  private data class Folder(val nameRes: Int, val iconRes: Int, val isLandmarks: Boolean)

  private val folders = listOf(
    Folder(R.string.inv_folder_mine, R.drawable.ic_backpack, false),
    Folder(R.string.inv_folder_library, R.drawable.ic_backpack, false),
    Folder(R.string.inv_folder_landmarks, R.drawable.ic_landmark, true),
    Folder(R.string.inv_folder_clothing, R.drawable.ic_avatar, false),
    Folder(R.string.inv_folder_objects, R.drawable.ic_object, false),
    Folder(R.string.inv_folder_outfits, R.drawable.ic_outfit, false)
  )

  override fun onBind() {
    val list = find<LinearLayout>(R.id.invFolderList) ?: return
    for (f in folders) {
      list.addView(buildRow(f))
    }
    val search = find<EditText>(R.id.invSearch)
    search?.setOnEditorActionListener { _, actionId, event ->
      val isSearch = actionId == EditorInfo.IME_ACTION_SEARCH ||
        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)
      if (isSearch) {
        setText(R.id.invDetail, ctx.getString(R.string.empty_inventory))
        true
      } else {
        false
      }
    }
  }

  private fun buildRow(f: Folder): View {
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = android.view.Gravity.CENTER_VERTICAL
      setPadding(8, 12, 8, 12)
      isClickable = true
      setBackgroundResource(android.R.drawable.list_selector_background)
    }
    val icon = ImageView(ctx).apply {
      setImageResource(f.iconRes)
      layoutParams = LinearLayout.LayoutParams(48, 48)
      setPadding(6, 6, 6, 6)
    }
    val name = TextView(ctx).apply {
      text = ctx.getString(f.nameRes)
      setTextColor(0xFFE8EDF7.toInt())
      textSize = 15f
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
      setPadding(8, 0, 8, 0)
    }
    val state = TextView(ctx).apply {
      text = ctx.getString(R.string.inv_not_loaded)
      setTextColor(0xFF9AA3B2.toInt())
      textSize = 13f
    }
    row.addView(icon)
    row.addView(name)
    row.addView(state)
    row.setOnClickListener {
      if (f.isLandmarks) {
        onOpenLandmarks?.invoke()
      } else {
        setText(R.id.invDetail, "Esta carpeta aún no está cargada (H4)")
      }
    }
    return row
  }

  override fun onShow() {
    setText(R.id.invDetail, ctx.getString(R.string.empty_inventory))
  }
}
