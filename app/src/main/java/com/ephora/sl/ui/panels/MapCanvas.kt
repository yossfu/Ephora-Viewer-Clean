package com.ephora.sl.ui.panels

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.ephora.sl.AgentLoop
import kotlin.math.max
import kotlin.math.min

/**
 * Vista de mapa propia de la 7.80 (spec §7.1).
 *
 * Dibuja con Canvas la cuadrícula de la región (0–256 m, norte arriba),
 * el punto propio (AgentLoop.px/py, predicción) y los puntos cercanos
 * (AgentLoop.nearPos, CoarseLocationUpdate ya parseado). Los datos se
 * leen en vivo en onDraw: sin temporizador propio, el PanelHost/panel
 * invalida al abrirse y al centrar o cambiar el zoom.
 *
 * El tap entrega coordenadas de región por onTap; el panel solo las
 * muestra. El teleport por toque llega en H3 (TeleportLocationRequest,
 * Low 63) y NO se ejecuta aquí.
 */
class MapCanvas @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : View(context, attrs) {

  /** (x, y) en coordenadas de región 0–256 al tocar el mapa. */
  var onTap: ((Double, Double) -> Unit)? = null

  var zoom = 1f
    private set

  private var centerX = 128.0
  private var centerY = 128.0

  private var downX = 0f
  private var downY = 0f

  private val bgPaint = Paint().apply { color = Color.rgb(0x0E, 0x14, 0x1E) }
  private val gridPaint = Paint().apply {
    color = Color.rgb(0x2A, 0x34, 0x48)
    strokeWidth = 1f
  }
  private val borderPaint = Paint().apply {
    color = Color.rgb(0x22, 0xD3, 0xEE)
    strokeWidth = 2f
    style = Paint.Style.STROKE
  }
  private val ownPaint = Paint().apply {
    color = Color.rgb(0x22, 0xD3, 0xEE)
    style = Paint.Style.FILL
  }
  private val ownRingPaint = Paint().apply {
    color = Color.rgb(0x22, 0xD3, 0xEE)
    strokeWidth = 2f
    style = Paint.Style.STROKE
  }
  private val nearPaint = Paint().apply {
    color = Color.WHITE
    style = Paint.Style.FILL
  }

  /** Escala px por metro de región, según el tamaño actual y el zoom. */
  private fun scale(): Float {
    val base = min(width, height) / 256f
    return base * zoom
  }

  private fun toScreenX(rx: Double): Float {
    return (width / 2f + ((rx - centerX) * scale()).toFloat())
  }

  private fun toScreenY(ry: Double): Float {
    // Norte arriba: la Y de región crece hacia arriba de la pantalla.
    return (height / 2f - ((ry - centerY) * scale()).toFloat())
  }

  private fun toRegionX(sx: Float): Double {
    return centerX + (sx - width / 2f) / scale()
  }

  private fun toRegionY(sy: Float): Double {
    return centerY - (sy - height / 2f) / scale()
  }

  fun refreshData() {
    invalidate()
  }

  fun centerOnMe() {
    try {
      centerX = AgentLoop.px
      centerY = AgentLoop.py
    } catch (_: Throwable) {}
    invalidate()
  }

  fun zoomIn() {
    zoom = min(4f, zoom * 1.5f)
    invalidate()
  }

  fun zoomOut() {
    zoom = max(0.5f, zoom / 1.5f)
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
    val s = scale()
    if (s <= 0f) return

    // Cuadrícula cada 32 m + borde de la región.
    var g = 0.0
    while (g <= 256.0) {
      canvas.drawLine(toScreenX(g), toScreenY(0.0), toScreenX(g), toScreenY(256.0), gridPaint)
      canvas.drawLine(toScreenX(0.0), toScreenY(g), toScreenX(256.0), toScreenY(g), gridPaint)
      g += 32.0
    }
    canvas.drawRect(
      toScreenX(0.0), toScreenY(256.0), toScreenX(256.0), toScreenY(0.0), borderPaint
    )

    // Gente cercana (coarse). El coarse incluye al propio avatar: se salta
    // cualquier punto a menos de 2 m del punto propio para no dibujarlo dos veces.
    val ownX: Double
    val ownY: Double
    val near: List<Triple<Double, Double, Double>>
    try {
      ownX = AgentLoop.px
      ownY = AgentLoop.py
      near = ArrayList(AgentLoop.nearPos)
    } catch (_: Throwable) {
      return
    }
    for (p in near) {
      val dx = p.first - ownX
      val dy = p.second - ownY
      if (dx * dx + dy * dy < 4.0) continue
      canvas.drawCircle(toScreenX(p.first), toScreenY(p.second), 7f, nearPaint)
    }

    // Punto propio.
    val ox = toScreenX(ownX)
    val oy = toScreenY(ownY)
    canvas.drawCircle(ox, oy, 10f, ownPaint)
    canvas.drawCircle(ox, oy, 15f, ownRingPaint)
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    when (event.action) {
      MotionEvent.ACTION_DOWN -> {
        downX = event.x
        downY = event.y
        return true
      }
      MotionEvent.ACTION_UP -> {
        val moved = kotlin.math.abs(event.x - downX) + kotlin.math.abs(event.y - downY)
        if (moved < 24f) {
          val rx = toRegionX(event.x).coerceIn(0.0, 256.0)
          val ry = toRegionY(event.y).coerceIn(0.0, 256.0)
          try { onTap?.invoke(rx, ry) } catch (_: Throwable) {}
        }
        return true
      }
    }
    return super.onTouchEvent(event)
  }
}
