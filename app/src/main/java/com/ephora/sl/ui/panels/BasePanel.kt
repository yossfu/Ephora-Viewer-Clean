package com.ephora.sl.ui.panels

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.annotation.IdRes

/**
 * Base de todos los paneles de la 7.80 ("Lumiya moderno y mejorado").
 *
 * Cada panel es SOLO interfaz: un layout con su contenido y lectura de los
 * datos que ya existen en el código (AgentLoop, ChatManager, LoginManager,
 * PrimDecoder, AvatarAppearanceState). Ningún panel inventa contenido ni
 * toca el protocolo: lo que aún no está cableado se muestra con un estado
 * vacío honesto ("aún no conectado", "próximamente").
 *
 * El PanelHost infla todos los paneles al arrancar (para que MainActivity
 * pueda encontrar por id las vistas que ya cableaba: chat, consola) y los
 * mantiene GONE hasta que se abren.
 */
abstract class BasePanel(protected val ctx: Context) {
  /** Id estable del panel: "map", "inventory", "search", "outfits",
   *  "landmarks", "chat", "groups", "friends", "settings", "object", "avatar". */
  abstract val id: String
  /** Título que muestra la cabecera del PanelHost. */
  abstract val title: String
  /** Layout del contenido del panel (sin cabecera: la pone el PanelHost). */
  abstract val layoutRes: Int

  /** Vista raíz inflada (disponible tras bind()). */
  lateinit var root: View

  /** Infla el layout una sola vez. Lo llama MainActivity al arrancar. */
  fun bind(inflater: LayoutInflater): View {
    root = inflater.inflate(layoutRes, null)
    onBind()
    return root
  }

  /** Cableado interno del panel (listeners propios, listas iniciales). */
  protected open fun onBind() {}

  /** Se llama cada vez que el panel se abre (refrescar datos). */
  open fun onShow() {}

  /** Se llama al cerrar el panel. */
  open fun onHide() {}

  /** Refresco manual (lo llama MainActivity cuando llegan datos nuevos). */
  open fun refresh() {}

  protected fun <T : View> find(@IdRes resId: Int): T? {
    return try { root.findViewById(resId) } catch (_: Throwable) { null }
  }

  protected fun toast(msg: String) {
    try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
  }

  protected fun setText(@IdRes resId: Int, text: String) {
    try { (root.findViewById<View>(resId) as? android.widget.TextView)?.text = text } catch (_: Throwable) {}
  }

  protected fun setVisible(@IdRes resId: Int, visible: Boolean) {
    try { root.findViewById<View>(resId)?.visibility = if (visible) View.VISIBLE else View.GONE } catch (_: Throwable) {}
  }
}
