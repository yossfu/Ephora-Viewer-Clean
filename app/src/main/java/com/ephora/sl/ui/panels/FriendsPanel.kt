package com.ephora.sl.ui.panels

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import com.ephora.sl.ChatManager
import com.ephora.sl.LoginManager
import com.ephora.sl.R

/**
 * Panel Amigos (7.80, spec §7.8): lista REAL del login.
 *
 * Fuente: LoginManager.Session.buddies (uuids del login) + ChatManager
 * .buddyNames (uuid -> nombre) + ChatManager.isOnline(uuid) (presencia
 * real por datagramas de presencia).
 *
 * Honestidad de presencia: isOnline() solo confirma "en línea" cuando el
 * uuid está en los ids online recibidos. Un false NO distingue "sin
 * conexión" de "sin dato de presencia recibido", así que fuera de línea
 * se muestra "estado no disponible" y nunca se etiqueta a nadie como
 * "sin conexión" sin evidencia. Por eso el string friends_offline existe
 * en strings.xml pero este panel no lo usa todavía.
 *
 * Tocar un amigo dispara onOpenChat con su uuid; MainActivity lo cablea
 * para abrir su IM (chat real). No se envía ningún paquete desde aquí.
 */
class FriendsPanel(ctx: Context) : BasePanel(ctx) {
  override val id = "friends"
  override val title = "Amigos"
  override val layoutRes = R.layout.panel_friends

  /** Lo cablea MainActivity: abrir el IM con el amigo (uuid). */
  var onOpenChat: ((String) -> Unit)? = null

  override fun onBind() {
    try {
      find<EditText>(R.id.friendsSearch)?.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
          try { refresh() } catch (_: Throwable) {}
        }
      })
    } catch (_: Throwable) {}
  }

  override fun onShow() {
    refresh()
  }

  override fun refresh() {
    val list = find<LinearLayout>(R.id.friendsList) ?: return
    val query = try {
      find<EditText>(R.id.friendsSearch)?.text.toString().trim().lowercase()
    } catch (_: Throwable) { "" }
    try { list.removeAllViews() } catch (_: Throwable) {}
    var shown = 0
    val buddies = try { LoginManager.Session.buddies } catch (_: Throwable) { emptyList<String>() }
    for (uuid in buddies) {
      val name = try { ChatManager.buddyNames[uuid.lowercase()] } catch (_: Throwable) { null }
      val display = if (!name.isNullOrBlank()) name else "Amigo " + uuid.take(8)
      if (query.isNotEmpty() && !display.lowercase().contains(query)) continue
      val online = try { ChatManager.isOnline(uuid) } catch (_: Throwable) { false }
      val status = if (online) {
        ctx.getString(R.string.friends_online)
      } else {
        ctx.getString(R.string.friends_unknown)
      }
      val row = Button(ctx)
      row.text = display + " · " + status
      row.textSize = 14f
      try { row.setOnClickListener { try { onOpenChat?.invoke(uuid) } catch (_: Throwable) {} } } catch (_: Throwable) {}
      try { list.addView(row) } catch (_: Throwable) {}
      shown++
    }
    setVisible(R.id.friendsEmpty, shown == 0)
  }
}
