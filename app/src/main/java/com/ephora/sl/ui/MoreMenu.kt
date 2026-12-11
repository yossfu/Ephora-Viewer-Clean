package com.ephora.sl.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.ephora.sl.GfxSettings
import com.ephora.sl.R

/**
 * 7.96 desplegable de la flecha › (sustituye al drawer lateral, orden UI
 * explícita del usuario). En vertical trae el resto del menú (Mundo 3D,
 * Inventario, Objetos, Ir a casa) + tamaño de UI + Configuración/Salir;
 * en apaisado la fila ya trae los 12 iconos y solo trae tamaño de UI +
 * Configuración/Salir. Todo por código (sin XML nuevo que mantener).
 */
class MoreMenu(private val ctx: Context, private val portrait: Boolean, private val cb: Callbacks) {

  interface Callbacks {
    fun onMoreAction(action: String)
  }

  private var pop: PopupWindow? = null

  fun dismiss() {
    try {
      pop?.dismiss()
    } catch (_: Throwable) {}
    pop = null
  }

  private fun paintBase(): android.graphics.drawable.GradientDrawable {
    val bg = android.graphics.drawable.GradientDrawable()
    bg.setColor(0xF2141D33.toInt())
    bg.cornerRadius = 14 * ctx.resources.displayMetrics.density
    bg.setStroke((1 * ctx.resources.displayMetrics.density).toInt(), 0x8038E1FF.toInt())
    return bg
  }

  fun show(anchor: View) {
    try {
      dismiss()
    } catch (_: Throwable) {}
    try {
      val d = ctx.resources.displayMetrics.density
      val col = LinearLayout(ctx)
      col.orientation = LinearLayout.VERTICAL
      val pad = (10 * d).toInt()
      col.setPadding(pad, pad, pad, pad)
      col.background = paintBase()
      if (portrait) addRestGrid(col, d)
      addUiRow(col, d)
      addRowBtn(col, d, "Configuración", "config")
      addRowBtn(col, d, "Salir", "salir")
      val w = PopupWindow(col, (216 * d).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT, true)
      pop = w
      try {
        w.showAsDropDown(anchor, 0, (6 * d).toInt())
      } catch (_: Throwable) {}
    } catch (_: Throwable) {}
  }

  private fun fire(action: String) {
    try {
      dismiss()
    } catch (_: Throwable) {}
    try {
      cb.onMoreAction(action)
    } catch (_: Throwable) {}
  }

  private fun label(parent: LinearLayout, d: Float, text: String) {
    try {
      val t = TextView(ctx)
      t.text = text
      t.textSize = 10f
      t.setTextColor(0xFF38E1FF.toInt())
      t.setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
      parent.addView(t)
    } catch (_: Throwable) {}
  }

  private fun addRestGrid(parent: LinearLayout, d: Float) {
    try {
      label(parent, d, "RESTO DEL MENÚ")
      val row = LinearLayout(ctx)
      row.orientation = LinearLayout.HORIZONTAL
      row.gravity = Gravity.CENTER
      parent.addView(row)
      addGridItem(row, d, R.drawable.ic_mundo, "Mundo 3D", "mundo")
      addGridItem(row, d, R.drawable.ic_backpack, "Inventario", "inv")
      addGridItem(row, d, R.drawable.ic_object, "Objetos", "obj")
      addGridItem(row, d, R.drawable.ic_home, "Ir a casa", "casa")
    } catch (_: Throwable) {}
  }

  private fun addGridItem(row: LinearLayout, d: Float, icon: Int, name: String, action: String) {
    try {
      val cell = LinearLayout(ctx)
      cell.orientation = LinearLayout.VERTICAL
      cell.gravity = Gravity.CENTER
      val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
      cell.layoutParams = lp
      cell.setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
      cell.isClickable = true
      cell.isFocusable = true
      try {
        cell.background = ctx.getDrawable(R.drawable.more_tile_bg)
      } catch (_: Throwable) {}
      val iv = ImageView(ctx)
      try {
        iv.setImageResource(icon)
      } catch (_: Throwable) {}
      val sz = (22 * d).toInt()
      iv.layoutParams = LinearLayout.LayoutParams(sz, sz)
      cell.addView(iv)
      val t = TextView(ctx)
      t.text = name
      t.textSize = 9f
      t.gravity = Gravity.CENTER
      t.setTextColor(0xFFE8EDF7.toInt())
      cell.addView(t)
      cell.setOnClickListener { try { fire(action) } catch (_: Throwable) {} }
      row.addView(cell)
    } catch (_: Throwable) {}
  }

  private fun addUiRow(parent: LinearLayout, d: Float) {
    try {
      label(parent, d, "TAMAÑO DE UI")
      val row = LinearLayout(ctx)
      row.orientation = LinearLayout.HORIZONTAL
      parent.addView(row)
      addUiBtn(row, d, "Chica", "uichica")
      addUiBtn(row, d, "Normal", "uinormal")
      addUiBtn(row, d, "Grande", "uigrande")
    } catch (_: Throwable) {}
  }

  private fun paintBtn(fill: Int, edge: Int, radiusDp: Float): android.graphics.drawable.GradientDrawable {
    val d = ctx.resources.displayMetrics.density
    val bg = android.graphics.drawable.GradientDrawable()
    bg.setColor(fill)
    bg.cornerRadius = radiusDp * d
    bg.setStroke((1 * d).toInt(), edge)
    return bg
  }

  private fun addUiBtn(row: LinearLayout, d: Float, name: String, action: String) {
    try {
      val b = Button(ctx)
      val lp = LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f)
      b.layoutParams = lp
      b.background = paintBtn(0xFF101A33.toInt(), 0xFF2B3A55.toInt(), 8f)
      b.text = if (name == GfxSettings.uiScaleLabel) "● " + name else name
      b.textSize = 10f
      b.setTextColor(0xFFE8EDF7.toInt())
      b.setOnClickListener { try { fire(action) } catch (_: Throwable) {} }
      row.addView(b)
    } catch (_: Throwable) {}
  }

  private fun addRowBtn(parent: LinearLayout, d: Float, name: String, action: String) {
    try {
      val b = Button(ctx)
      b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (44 * d).toInt())
      b.background = paintBtn(0xFF161F33.toInt(), 0x5938E1FF.toInt(), 9f)
      b.text = name
      b.textSize = 12f
      b.setTextColor(if (action == "salir") 0xFFFF9A9A.toInt() else 0xFFE8EDF7.toInt())
      b.setOnClickListener { try { fire(action) } catch (_: Throwable) {} }
      parent.addView(b)
    } catch (_: Throwable) {}
  }
}
