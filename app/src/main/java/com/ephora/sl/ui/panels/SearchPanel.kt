package com.ephora.sl.ui.panels

import android.content.Context
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import com.ephora.sl.R

/**
 * Panel Buscar (7.80, spec §7.3): esqueleto.
 *
 * UI completa con los tres modos de Lumiya (Personas / Lugares / Grupos).
 * Al pulsar Buscar muestra directamente el estado honesto ("La búsqueda
 * aún no está conectada"): sin progreso falso ni resultados inventados.
 * El llenado llega después: DirPlacesQuery (Low 33) para lugares y
 * DirFindQuery (Low 31) para personas y grupos.
 */
class SearchPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "search"
  override val title = "Buscar"
  override val layoutRes = R.layout.panel_search

  override fun onBind() {
    val go: () -> Unit = {
      setText(R.id.searchStatus, ctx.getString(R.string.empty_search))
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
  }

  override fun onShow() {
    setText(R.id.searchStatus, "")
  }
}
