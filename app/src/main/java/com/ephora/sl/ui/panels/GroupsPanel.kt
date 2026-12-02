package com.ephora.sl.ui.panels

import android.content.Context
import com.ephora.sl.R

/**
 * Panel Grupos (7.80, spec §7.7): esqueleto honesto.
 *
 * La app aún no parsea la lista de grupos (AgentGroupDataUpdate, Low 389;
 * llenado en H5/H7), así que no hay ninguna fuente real de grupos que
 * mostrar. El layout muestra el estado vacío honesto y la nota de que el
 * chat de grupo se cablea en H5. Nunca se inventan grupos, miembros ni
 * roles. Cuando llegue la lista, este panel la construirá en onShow()
 * como hacen FriendsPanel y ObjectPanel.
 */
class GroupsPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "groups"
  override val title = "Grupos"
  override val layoutRes = R.layout.panel_groups
}
