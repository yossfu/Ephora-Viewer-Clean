package com.ephora.sl.ui.panels

import android.content.Context
import com.ephora.sl.AvatarAppearanceState
import com.ephora.sl.R

/**
 * Panel Vestuarios (7.80, spec §7.4): esqueleto.
 *
 * Atuendo actual: la lectura de initial-outfit (ya se recibe en el
 * login, sin usar) se cablea en H4. Como dato real hoy se muestra la
 * línea de baked del avatar propio (AvatarAppearanceState.bakedLine()).
 * La lista de outfits muestra el estado vacío honesto: los outfits son
 * carpetas del inventario y vestir/desvestir llega con H4
 * (UpdateAvatarAppearance).
 */
class OutfitsPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "outfits"
  override val title = "Vestuarios"
  override val layoutRes = R.layout.panel_outfits

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    try {
      setText(R.id.outfitsBaked, AvatarAppearanceState.bakedLine())
    } catch (_: Throwable) {}
  }
}
