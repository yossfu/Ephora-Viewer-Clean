package com.ephora.sl.ui.panels

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import com.ephora.sl.AgentLoop
import com.ephora.sl.AvatarAppearanceState
import com.ephora.sl.InventoryManager
import com.ephora.sl.LoginManager
import com.ephora.sl.OutfitManager
import com.ephora.sl.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Panel Mi avatar (7.80 + Bloque 2 en 8.24): perfil propio con DATOS
 * REALES y nada más.
 *
 * - Nombre: LoginManager.Session.firstLast ("Nombre.Apellido"); sin
 *   sesión, "Sin sesión".
 * - Posición: AgentLoop.px/py/pz (predicción del loop).
 * - Baked: AvatarAppearanceState.bakedLine() tal cual.
 * - Atuendo actual (Bloque 2): contenido de la carpeta Current Outfit
 *   (COF, FolderType 46) vía InventoryManager, con botón "Quitar" por
 *   prenda/accesorio (AgentIsNowWearing sin ella o DetachAttachmentIntoInv).
 *
 * Solo lectura del perfil + quitar lo puesto: no se envía ningún otro
 * paquete. El perfil completo (grupos, picks) llega próximamente.
 */
class AvatarPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "avatar"
  override val title = "Mi avatar"
  override val layoutRes = R.layout.panel_avatar

  private var cofBox: LinearLayout? = null
  private var cofLoading = false

  override fun onBind() {
    try {
      // 8.27 (punto 2): usar el contenedor con scroll del XML (avatarCofList
      // dentro del ScrollView weight=1). Fallback al box programático si el
      // layout viejo no trae el id (no romper layouts en caché).
      val xmlBox = try { find<LinearLayout>(R.id.avatarCofList) } catch (_: Throwable) { null }
      if (xmlBox != null) {
        cofBox = xmlBox
        // Evitar cabecera duplicada si onBind se llama dos veces.
        val hasHead = try { xmlBox.childCount > 0 } catch (_: Throwable) { true }
        if (!hasHead) {
          val head = TextView(ctx).apply {
            text = ctx.getString(R.string.avatar_cof_title)
            setTextColor(0xFF22D3EE.toInt())
            textSize = 15f
            setPadding(0, 0, 0, 4)
          }
          try { xmlBox.addView(head) } catch (_: Throwable) {}
        }
        return
      }
      val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 12, 0, 0)
      }
      val head = TextView(ctx).apply {
        text = ctx.getString(R.string.avatar_cof_title)
        setTextColor(0xFF22D3EE.toInt())
        textSize = 15f
        setPadding(0, 0, 0, 4)
      }
      box.addView(head)
      (root as? android.view.ViewGroup)?.addView(box)
      cofBox = box
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    val name = try { LoginManager.Session.firstLast } catch (_: Throwable) { "" }
    try {
      setText(R.id.avatarName, if (name.isBlank()) "Sin sesión" else name)
    } catch (_: Throwable) {}
    try {
      setText(
        R.id.avatarPos,
        "Posición: " + "%.1f".format(AgentLoop.px) + ", " +
          "%.1f".format(AgentLoop.py) + ", " + "%.1f".format(AgentLoop.pz)
      )
    } catch (_: Throwable) {}
    try {
      setText(R.id.avatarBaked, AvatarAppearanceState.bakedLine())
    } catch (_: Throwable) {
      try { setText(R.id.avatarBaked, "Sin datos de apariencia") } catch (_: Throwable) {}
    }
    refreshCof()
  }

  private fun refreshCof() {
    val box = cofBox ?: return
    val rootId = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
    if (rootId.isBlank()) return
    if (cofLoading) return
    cofLoading = true
    CoroutineScope(Dispatchers.IO).launch {
      val items = try { InventoryManager.cofItems() } catch (_: Throwable) { emptyList() }
      // 8.27: apagar SIEMPRE el flag, incluso si el post falla.
      try {
        val posted = try {
          root.post {
            try {
              cofLoading = false
              while (box.childCount > 1) { try { box.removeViewAt(1) } catch (_: Throwable) { break } }
              if (items.isEmpty()) {
                box.addView(TextView(ctx).apply {
                  text = ctx.getString(R.string.avatar_cof_empty)
                  setTextColor(0xFF9AA3B2.toInt())
                  textSize = 13f
                })
              } else {
                for (it in items.take(60)) {
                  box.addView(cofRow(it))
                }
              }
            } catch (_: Throwable) {
              try { cofLoading = false } catch (_: Throwable) {}
            }
          }
          true
        } catch (_: Throwable) { false }
        if (!posted) { try { cofLoading = false } catch (_: Throwable) {} }
      } catch (_: Throwable) {
        try { cofLoading = false } catch (_: Throwable) {}
      }
    }
  }

  private fun cofRow(item: InventoryManager.InvItem): android.view.View {
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = android.view.Gravity.CENTER_VERTICAL
      setPadding(0, 10, 0, 10)
    }
    val name = TextView(ctx).apply {
      text = if (item.name.isNotBlank()) item.name else item.itemId.take(8)
      setTextColor(0xFFE8EDF7.toInt())
      textSize = 14f
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val quit = TextView(ctx).apply {
      text = ctx.getString(R.string.avatar_cof_remove)
      setTextColor(0xFF22D3EE.toInt())
      textSize = 14f
      setPadding(16, 8, 16, 8)
      isClickable = true
    }
    quit.setOnClickListener {
      CoroutineScope(Dispatchers.IO).launch {
        val msg = try { OutfitManager.removeWorn(item) } catch (_: Throwable) { "Error al quitar" }
        try {
          root.post {
            try {
              toast(msg)
              refreshCof()
            } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
      }
    }
    row.addView(name)
    row.addView(quit)
    return row
  }
}
