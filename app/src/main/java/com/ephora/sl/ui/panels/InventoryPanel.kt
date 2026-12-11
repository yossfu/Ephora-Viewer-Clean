package com.ephora.sl.ui.panels

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.ephora.sl.InventoryManager
import com.ephora.sl.LoginManager
import com.ephora.sl.OutfitManager
import com.ephora.sl.R
import com.ephora.sl.WorldMapManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Panel Inventario (7.80, spec §7.2; Bloque 2 en 8.24): navegador REAL.
 *
 * Raíces: Mi inventario (Session.inventoryRoot) + Biblioteca (FetchLib2,
 * Session.inventoryLibRoot) + acceso rápido a Landmarks. Al entrar en una
 * carpeta se descarga bajo demanda (FetchInventoryDescendents2, caché en
 * InventoryManager) con botón "Subir / Atrás" y buscador local por nombre.
 *
 * Al tocar un ítem: prenda clásica -> vestir (AgentIsNowWearing Low 383);
 * objeto -> poner como attachment (RezSingleAttachmentFromInv Low 395,
 * AttachmentPt 0 = su último punto); landmark -> teleport (Low 65);
 * resto -> estado honesto con su tipo. La fila Landmarks expone
 * onOpenLandmarks para que MainActivity abra el panel Landmarks.
 */
class InventoryPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "inventory"
  override val title = "Inventario"
  override val layoutRes = R.layout.panel_inventory

  /** Abrir el panel Landmarks (lo cablea MainActivity). */
  var onOpenLandmarks: (() -> Unit)? = null

  private data class Crumb(val folderId: String, val name: String, val lib: Boolean)
  private val stack = ArrayList<Crumb>()
  private var filter = ""
  private var loading = false
  /** 8.27 (punto 1): id en carga + carpetas que ya fallaron (no reintentar en bucle). */
  private var loadingId = ""
  private val failedOnce = HashSet<String>()

  override fun onBind() {
    val search = find<EditText>(R.id.invSearch)
    search?.setOnEditorActionListener { _, actionId, event ->
      val isSearch = actionId == EditorInfo.IME_ACTION_SEARCH ||
        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)
      if (isSearch) {
        filter = try { search.text?.toString()?.trim() ?: "" } catch (_: Throwable) { "" }
        render()
        true
      } else {
        false
      }
    }
  }

  override fun onShow() {
    filter = ""
    try { find<EditText>(R.id.invSearch)?.setText("") } catch (_: Throwable) {}
    val root = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
    if (root.isBlank()) {
      setText(R.id.invDetail, ctx.getString(R.string.inv_no_session))
      render()
      return
    }
    if (stack.isEmpty()) {
      stack.add(Crumb("", ctx.getString(R.string.inv_title), false))
    }
    render()
  }

  private fun currentLib(): Boolean = stack.lastOrNull()?.lib == true

  private fun loadFolder(id: String, lib: Boolean) {
    if (loading) return
    if (id.isBlank()) return
    loading = true
    loadingId = id
    setText(R.id.invDetail, ctx.getString(R.string.inv_loading))
    // 8.26 (punto 1): barra de progreso visible durante la descarga (el
    // render() la retira con removeAllViews al llegar los datos).
    try {
      find<LinearLayout>(R.id.invFolderList)?.addView(android.widget.ProgressBar(ctx).apply {
        isIndeterminate = true
        setPadding(0, 16, 0, 16)
      })
    } catch (_: Throwable) {}
    CoroutineScope(Dispatchers.IO).launch {
      try { InventoryManager.fetchFolder(id, lib) } catch (_: Throwable) {}
      // 8.27 (punto 1): apagar SIEMPRE el indicador, incluso si el post falla
      // (vista desmontada) o la red devolvió vacío. Sin esto el panel se
      // quedaba en "Cargando carpeta…" para siempre (inventario infinito).
      try {
        val ok = try {
          root.post {
            try {
              loading = false
              loadingId = ""
              render()
            } catch (_: Throwable) {
              try { loading = false } catch (_: Throwable) {}
              try { loadingId = "" } catch (_: Throwable) {}
            }
          }
          true
        } catch (_: Throwable) { false }
        if (!ok) { try { loading = false } catch (_: Throwable) {} }
      } catch (_: Throwable) {
        try { loading = false } catch (_: Throwable) {}
        try { loadingId = "" } catch (_: Throwable) {}
      }
    }
  }

  private fun render() {
    try {
      val box = find<LinearLayout>(R.id.invFolderList) ?: return
      box.removeAllViews()
      val root = try { LoginManager.Session.inventoryRoot } catch (_: Throwable) { "" }
      if (root.isBlank()) {
        setVisible(R.id.invDetail, true)
        return
      }
      val top = stack.size <= 1 && stack.firstOrNull()?.folderId.isNullOrEmpty()
      if (!top) {
        val rowBack = navRow(ctx.getString(R.string.inv_back)) {
          if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            filter = ""
            render()
          }
        }
        box.addView(rowBack)
      }
      if (top) {
        box.addView(titleRow(ctx.getString(R.string.inv_folder_system)))
        val rowMine = navRow("📁 " + ctx.getString(R.string.inv_folder_mine)) {
          stack.add(Crumb(root, ctx.getString(R.string.inv_folder_mine), false))
          filter = ""
          loadFolder(root, false)
        }
        box.addView(rowMine)
        val lib = try { LoginManager.Session.inventoryLibRoot } catch (_: Throwable) { "" }
        if (lib.isNotBlank()) {
          val rowLib = navRow("📚 " + ctx.getString(R.string.inv_folder_library)) {
            stack.add(Crumb(lib, ctx.getString(R.string.inv_folder_library), true))
            filter = ""
            loadFolder(lib, true)
          }
          box.addView(rowLib)
        }
        val rowLm = navRow("★ " + ctx.getString(R.string.inv_folder_landmarks)) {
          try { onOpenLandmarks?.invoke() } catch (_: Throwable) {}
        }
        box.addView(rowLm)
        setText(R.id.invDetail, ctx.getString(R.string.inv_pick_root))
        setVisible(R.id.invDetail, true)
        return
      }
      val cur = stack.last()
      val page = InventoryManager.cached(cur.folderId)
      if (page == null) {
        // 8.27 (punto 1): sin reintento infinito. Si ya está cargando, mostrar
        // espera; si ya falló una vez, mostrar esqueleto/vacío + Reintentar
        // (el fetch fallido NO cachea, así que sin esta puerta render() ->
        // loadFolder() -> render() era el "inventario infinito cargando").
        if (loading && loadingId == cur.folderId) {
          setText(R.id.invDetail, ctx.getString(R.string.inv_loading))
          setVisible(R.id.invDetail, true)
          return
        }
        if (failedOnce.contains(cur.folderId)) {
          setText(R.id.invDetail, "Sin conexión o carpeta vacía. Pulsa Reintentar.")
          setVisible(R.id.invDetail, true)
          box.addView(navRow("↻ Reintentar") {
            failedOnce.remove(cur.folderId)
            filter = ""
            loadFolder(cur.folderId, cur.lib)
          })
          return
        }
        failedOnce.add(cur.folderId)
        loadFolder(cur.folderId, cur.lib)
        return
      }
      // Llegó (aunque sea vacía): limpiar la marca de fallo para reintentos futuros.
      try { failedOnce.remove(cur.folderId) } catch (_: Throwable) {}
      val q = filter.lowercase()
      val folders = page.folders.filter { q.isEmpty() || it.name.lowercase().contains(q) }
      val items = page.items.filter { q.isEmpty() || it.name.lowercase().contains(q) }
      if (folders.isEmpty() && items.isEmpty()) {
        setText(R.id.invDetail, ctx.getString(R.string.empty_inventory_folder))
        setVisible(R.id.invDetail, true)
      } else {
        var shown = 0
        for (f in folders) {
          if (shown >= 300) break
          shown++
          val name = "📁 " + (if (f.name.isNotBlank()) f.name else f.folderId.take(8))
          val rowF = navRow(name) {
            stack.add(Crumb(f.folderId, f.name, cur.lib))
            filter = ""
            val cached = InventoryManager.cached(f.folderId)
            if (cached == null) loadFolder(f.folderId, cur.lib) else render()
          }
          box.addView(rowF)
        }
        for (it in items) {
          if (shown >= 300) break
          shown++
          box.addView(itemRow(it))
        }
        setText(
          R.id.invDetail,
          cur.name + ": " + ctx.getString(R.string.inv_counts, folders.size, items.size)
        )
        setVisible(R.id.invDetail, true)
      }
    } catch (_: Throwable) {}
  }

  private fun titleRow(text: String): View {
    return TextView(ctx).apply {
      this.text = text
      setTextColor(0xFF22D3EE.toInt())
      textSize = 13f
      setPadding(8, 12, 8, 4)
    }
  }

  private fun navRow(text: String, onTap: () -> Unit): View {
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = android.view.Gravity.CENTER_VERTICAL
      setPadding(8, 12, 8, 12)
      isClickable = true
      setBackgroundResource(android.R.drawable.list_selector_background)
    }
    val name = TextView(ctx).apply {
      this.text = text
      setTextColor(0xFFE8EDF7.toInt())
      textSize = 15f
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    row.addView(name)
    row.setOnClickListener { try { onTap() } catch (_: Throwable) {} }
    return row
  }

  private fun kindIcon(item: InventoryManager.InvItem): String {
    return try {
      when {
        OutfitManager.isLandmark(item) -> "★ "
        OutfitManager.isWearableAsset(item) -> "👕 "
        OutfitManager.isAttachableObject(item) -> "📦 "
        item.type == 20 -> "🎭 "
        item.type == 21 -> "✋ "
        item.type == 7 -> "📝 "
        item.type == 24 -> "🔗 "
        else -> "❔ "
      }
    } catch (_: Throwable) { "❔ " }
  }

  private fun itemRow(item: InventoryManager.InvItem): View {
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = android.view.Gravity.CENTER_VERTICAL
      setPadding(8, 12, 8, 12)
      isClickable = true
      setBackgroundResource(android.R.drawable.list_selector_background)
    }
    val icon = TextView(ctx).apply {
      text = kindIcon(item)
      textSize = 16f
      setPadding(6, 6, 6, 6)
    }
    val name = TextView(ctx).apply {
      text = if (item.name.isNotBlank()) item.name else item.itemId.take(8)
      setTextColor(0xFFE8EDF7.toInt())
      textSize = 15f
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
      setPadding(8, 0, 8, 0)
    }
    val state = TextView(ctx).apply {
      text = ctx.getString(R.string.inv_tap_action)
      setTextColor(0xFF9AA3B2.toInt())
      textSize = 13f
    }
    row.addView(icon)
    row.addView(name)
    row.addView(state)
    row.setOnClickListener { doItemAction(item) }
    return row
  }

  private fun doItemAction(item: InventoryManager.InvItem) {
    CoroutineScope(Dispatchers.IO).launch {
      try {
        val msg = when {
          OutfitManager.isLandmark(item) -> {
            val aid = if (item.assetId.isNotBlank()) item.assetId else item.itemId
            val ok = WorldMapManager.teleportLandmark(aid)
            if (ok) ctx.getString(R.string.inv_tp_sent, item.name.take(40))
            else ctx.getString(R.string.inv_tp_fail)
          }
          OutfitManager.isWearableAsset(item) -> OutfitManager.wearWearable(item)
          OutfitManager.isAttachableObject(item) -> OutfitManager.rezAttachment(item, 0)
          else -> ctx.getString(R.string.inv_unsupported, item.type)
        }
        try {
          root.post {
            try {
              setText(R.id.invDetail, msg)
              setVisible(R.id.invDetail, true)
            } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
      } catch (_: Throwable) {}
    }
  }
}
