package com.ephora.sl.ui.panels

import android.content.Context
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioGroup
import com.ephora.sl.R
import com.ephora.sl.WorldMapManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Panel Buscar (7.80, spec §7.3; Bloques 1+2 en 8.23/8.24).
 *
 * Modo Lugares: busca REGIONES (MapNameRequest Low 408 -> MapBlockReply
 * Low 409) y SITIOS/CLUBS (DirPlacesQuery Low 29 -> DirPlacesReply Low 35)
 * con el mismo texto; ambas listas se muestran juntas ([Región]/[Sitio]).
 * Al tocar una región: detalle + "Teleportar" (centro 128,128,25). Al
 * tocar un sitio: pide ParcelInfoRequest (Low 54) y el ParcelInfoReply
 * (Low 55) teleporta solo con sus GlobalX/Y/Z (ver WorldMapManager).
 * Personas/Grupos siguen con estado honesto (DirFindQuery Low 31, después).
 */
class SearchPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "search"
  override val title = "Buscar"
  override val layoutRes = R.layout.panel_search

  private data class Row(
    val label: String,
    val region: WorldMapManager.RegionResult?,
    val place: WorldMapManager.PlaceResult?
  )

  private var rows: List<Row> = emptyList()
  private var selected: Row? = null

  override fun onBind() {
    val go: () -> Unit = {
      val mode = try { find<RadioGroup>(R.id.searchMode)?.checkedRadioButtonId } catch (_: Throwable) { R.id.searchPeople }
      if (mode != R.id.searchPlaces) {
        setText(R.id.searchStatus, ctx.getString(R.string.search_places_only))
        setVisible(R.id.searchResults, false)
        setVisible(R.id.searchDetail, false)
        setVisible(R.id.searchTp, false)
      } else {
        val q = try { find<EditText>(R.id.searchInput)?.text?.toString() ?: "" } catch (_: Throwable) { "" }
        selected = null
        setVisible(R.id.searchDetail, false)
        setVisible(R.id.searchTp, false)
        CoroutineScope(Dispatchers.IO).launch {
          try { WorldMapManager.searchRegion(q) } catch (_: Throwable) {}
          try { WorldMapManager.searchPlaces(q) } catch (_: Throwable) {}
        }
      }
    }
    find<Button>(R.id.searchGo)?.setOnClickListener { go() }
    find<EditText>(R.id.searchInput)?.setOnEditorActionListener { _, actionId, _ ->
      if (actionId == EditorInfo.IME_ACTION_SEARCH) {
        go()
        true
      } else {
        false
      }
    }
    find<ListView>(R.id.searchResults)?.setOnItemClickListener { _, _, pos, _ ->
      try {
        val r = rows.getOrNull(pos) ?: return@setOnItemClickListener
        selected = r
        if (r.region != null) {
          setText(R.id.searchDetail, r.region.name + "\n" + ctx.getString(R.string.search_agents, r.region.agents))
          setVisible(R.id.searchDetail, true)
          find<Button>(R.id.searchTp)?.text = ctx.getString(R.string.search_tp)
          setVisible(R.id.searchTp, true)
        } else if (r.place != null) {
          val p = r.place
          val extra = (if (p.forSale) " · en venta" else "") + (if (p.auction) " · subasta" else "") +
            (if (p.dwell > 0) " · tráfico " + p.dwell else "")
          setText(R.id.searchDetail, p.name + extra)
          setVisible(R.id.searchDetail, true)
          find<Button>(R.id.searchTp)?.text = ctx.getString(R.string.search_tp_place)
          setVisible(R.id.searchTp, true)
        }
      } catch (_: Throwable) {}
    }
    find<Button>(R.id.searchTp)?.setOnClickListener {
      val r = selected ?: return@setOnClickListener
      if (r.region != null) {
        val reg = r.region
        setText(R.id.searchStatus, ctx.getString(R.string.search_tp_sending, reg.name))
        CoroutineScope(Dispatchers.IO).launch {
          try {
            val ok = WorldMapManager.teleportToRegion(reg.gridX, reg.gridY)
            try {
              root.post {
                try {
                  setText(
                    R.id.searchStatus,
                    if (ok) ctx.getString(R.string.search_tp_sent, reg.name)
                    else ctx.getString(R.string.search_tp_fail)
                  )
                } catch (_: Throwable) {}
              }
            } catch (_: Throwable) {}
          } catch (_: Throwable) {}
        }
      } else if (r.place != null) {
        val p = r.place
        CoroutineScope(Dispatchers.IO).launch {
          try { WorldMapManager.requestParcelTeleport(p.parcelId, p.name) } catch (_: Throwable) {}
        }
      }
    }
    try {
      WorldMapManager.onSearchResults = {
        try { root.post { try { renderResults() } catch (_: Throwable) {} } } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }

  private fun renderResults() {
    try {
      val list = ArrayList<Row>()
      for (rg in WorldMapManager.searchResults) {
        list.add(Row(ctx.getString(R.string.search_row_region, rg.name, rg.agents), rg, null))
      }
      for (pl in WorldMapManager.placeResults) {
        list.add(Row(ctx.getString(R.string.search_row_place, pl.name), null, pl))
      }
      rows = list
      val st = WorldMapManager.lastSearchStatus
      if (list.isEmpty()) {
        setText(R.id.searchStatus, if (st.isNotBlank()) st else ctx.getString(R.string.search_no_results))
        setVisible(R.id.searchResults, false)
      } else {
        setText(R.id.searchStatus, st)
        val lv = find<ListView>(R.id.searchResults) ?: return
        lv.adapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, list.map { it.label })
        setVisible(R.id.searchResults, true)
      }
      if (selected == null) {
        setVisible(R.id.searchDetail, false)
        setVisible(R.id.searchTp, false)
      }
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    setText(R.id.searchStatus, "")
    // Si ya había resultados de una búsqueda anterior, mostrarlos.
    try { renderResults() } catch (_: Throwable) {}
  }

  override fun onHide() {
    // El callback vive en el panel (bind una sola vez): no se desregistra.
  }
}
