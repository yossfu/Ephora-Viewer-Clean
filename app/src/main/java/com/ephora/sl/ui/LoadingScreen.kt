package com.ephora.sl.ui

import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import com.ephora.sl.R

/**
 * Pantalla de carga con progreso honesto (7.80, spec §6).
 *
 * Cada estado corresponde a un evento real del flujo de entrada; la barra
 * solo avanza cuando ese evento ocurre. Nunca progreso falso.
 *
 * Estados: 1 Conectando · 2 Sesión iniciada · 3 Capacidades · 4 Circuito UDP
 * 5 Entrando a la región · 6 Terreno (n/256, barra determinada) ·
 * 7 Objetos · 8 listo (se desvanece).
 *
 * La misma pantalla sirve en versión compacta para el teleport y el cruce
 * de región: mismo overlay translúcido sobre el mundo, con el texto del
 * destino. Si algo falla, muestra el error real y un botón Reintentar.
 */
class LoadingScreen(private val root: View) {

  private val accountText: TextView? = root.findViewById(R.id.loadAccount)
  private val statusText: TextView? = root.findViewById(R.id.loadStatus)
  private val bar: ProgressBar? = root.findViewById(R.id.loadBar)
  private val terrainText: TextView? = root.findViewById(R.id.loadTerrain)
  private val btnCancel: Button? = root.findViewById(R.id.loadCancel)
  private val errorText: TextView? = root.findViewById(R.id.loadError)
  private val btnRetry: Button? = root.findViewById(R.id.loadRetry)

  /** Lo llama MainActivity al pulsar Cancelar (cancela el login/TP). */
  var onCancel: (() -> Unit)? = null
  var onRetry: (() -> Unit)? = null

  init {
    try { btnCancel?.setOnClickListener { try { onCancel?.invoke() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { btnRetry?.setOnClickListener { try { onRetry?.invoke() } catch (_: Throwable) {} } } catch (_: Throwable) {}
  }

  fun show(account: String) {
    try {
      root.visibility = View.VISIBLE
      errorText?.visibility = View.GONE
      btnRetry?.visibility = View.GONE
      btnCancel?.visibility = View.VISIBLE
      accountText?.text = account
      setState(1)
      setTerrain(0, 256)
    } catch (_: Throwable) {}
  }

  /** Pantalla compacta para TP / cruce de región (mismo overlay, texto propio). */
  fun showCompact(title: String) {
    try {
      root.visibility = View.VISIBLE
      errorText?.visibility = View.GONE
      btnRetry?.visibility = View.GONE
      btnCancel?.visibility = View.VISIBLE
      accountText?.text = title
      setStatus("Teleportando…")
      setTerrain(0, 256)
      terrainText?.visibility = View.GONE
    } catch (_: Throwable) {}
  }

  fun setState(state: Int, detail: String = "") {
    try {
      val txt = when (state) {
        1 -> "Conectando con Second Life…"
        2 -> if (detail.isNotBlank()) "Sesión iniciada como $detail" else "Sesión iniciada"
        3 -> "Obteniendo capacidades…"
        4 -> "Abriendo circuito UDP…"
        5 -> "Entrando a la región…"
        6 -> "Cargando terreno…"
        7 -> "Cargando objetos…"
        else -> "Listo"
      }
      setStatus(txt)
      if (state == 6) terrainText?.visibility = View.VISIBLE
    } catch (_: Throwable) {}
  }

  fun setStatus(text: String) {
    try { statusText?.text = text } catch (_: Throwable) {}
  }

  /** Contador real de parches de terreno (n/256); la barra es determinada. */
  fun setTerrain(n: Int, total: Int = 256) {
    try {
      bar?.max = total
      bar?.progress = n.coerceIn(0, total)
      terrainText?.text = "Terreno $n/$total"
    } catch (_: Throwable) {}
  }

  /** Error real (sin conexión, región sin respuesta, login rechazado…). */
  fun showError(msg: String) {
    try {
      errorText?.visibility = View.VISIBLE
      errorText?.text = msg
      btnRetry?.visibility = View.VISIBLE
      btnCancel?.visibility = View.VISIBLE
      setStatus("No se pudo entrar al mundo")
    } catch (_: Throwable) {}
  }

  fun hide() {
    try { root.visibility = View.GONE } catch (_: Throwable) {}
  }

  fun isVisible(): Boolean = try { root.visibility == View.VISIBLE } catch (_: Throwable) { false }
}
