package com.ephora.sl.ui.panels

import android.content.Context
import com.ephora.sl.R

/**
 * Panel Chat (7.80, spec §7.6): pestañas Local / Amigos / Grupos, lista de
 * conversaciones y vista de mensajes.
 *
 * Clase mínima a propósito: MainActivity ya cablea por findViewById todas
 * las vistas del layout (pestañas, lista, conversación, entrada, enviar,
 * reintentar) y gestiona el estado de la conversación. Este panel solo
 * declara id, título y layout.
 */
class ChatPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "chat"
  override val title = "Chat"
  override val layoutRes = R.layout.panel_chat
}
