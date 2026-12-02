package com.ephora.sl.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.ephora.sl.R

/**
 * Joystick flotante de la 7.80 (spec §4.3, modelo Genshin).
 *
 * No hay un joystick dibujado fijo: al tocar con el pulgar dentro de esta
 * zona (esquina inferior izquierda del mundo), el joystick aparece donde
 * cayó el pulgar (base circular translúcida + bola) y sigue al dedo; al
 * soltar, desaparece. La vista solo ocupa su zona: los toques fuera de
 * ella llegan al GLSurfaceView (cámara por arrastre, pellizcar, doble
 * toque para recentrar) sin interferencias, y el segundo dedo en la mitad
 * derecha sigue moviendo la cámara mientras el joystick está activo.
 *
 * Alimenta el path analógico que ya existe: AgentLoop.setJoystick(x, y).
 * Coordenadas de pantalla (x a la derecha, y hacia abajo): empujar arriba
 * es adelante (moveY negativo -> forward), empujar a la derecha es
 * derecha (moveX positivo -> flag AT_RIGHT). Al borde (>0.82) el tick
 * añade FAST (correr). Al soltar, (0, 0).
 */
class JoystickView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : View(context, attrs) {

  /** (x, y) en [-1, 1]; MainActivity lo conecta a AgentLoop.setJoystick. */
  var onMove: ((Float, Float) -> Unit)? = null
  var onEnd: (() -> Unit)? = null

  private var activePointer = -1
  private var anchorX = 0f
  private var anchorY = 0f
  private var knobX = 0f
  private var knobY = 0f
  private var active = false

  private val baseRadius: Float by lazy {
    try { resources.getDimension(R.dimen.joystick_radius) } catch (_: Throwable) { 110f * resources.displayMetrics.density }
  }
  private val knobRadius: Float by lazy {
    try { resources.getDimension(R.dimen.joystick_knob) } catch (_: Throwable) { 48f * resources.displayMetrics.density }
  }

  private val paintBase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = 0x3322D3EE
  }
  private val paintBaseEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 3f * resources.displayMetrics.density
    color = 0xFF22D3EE.toInt()
  }
  private val paintKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = 0xAA22D3EE.toInt()
  }

  override fun onTouchEvent(e: MotionEvent): Boolean {
    try {
      when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          // Solo el primer dedo dentro de esta zona ancla el joystick.
          if (active) return false
          activePointer = e.getPointerId(0)
          anchorX = e.getX(0)
          anchorY = e.getY(0)
          knobX = anchorX
          knobY = anchorY
          active = true
          invalidate()
          return true
        }
        MotionEvent.ACTION_MOVE -> {
          if (!active) return false
          val idx = e.findPointerIndex(activePointer)
          if (idx < 0) return true
          val dx = e.getX(idx) - anchorX
          val dy = e.getY(idx) - anchorY
          val len = kotlin.math.sqrt(dx * dx + dy * dy)
          val cl = if (len > baseRadius) baseRadius / len else 1f
          val cx = dx * cl
          val cy = dy * cl
          knobX = anchorX + cx
          knobY = anchorY + cy
          try { onMove?.invoke(cx / baseRadius, cy / baseRadius) } catch (_: Throwable) {}
          invalidate()
          return true
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (!active) return false
          val idx = e.findPointerIndex(activePointer)
          if (idx < 0 && e.actionMasked == MotionEvent.ACTION_MOVE) return true
          active = false
          activePointer = -1
          try { onMove?.invoke(0f, 0f) } catch (_: Throwable) {}
          try { onEnd?.invoke() } catch (_: Throwable) {}
          invalidate()
          return true
        }
        MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
          // El segundo dedo no es nuestro: no lo consumimos (la cámara
          // y el pellizcar viven en el GLSurfaceView).
          return false
        }
      }
    } catch (_: Throwable) {}
    return false
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    if (!active) return
    try {
      canvas.drawCircle(anchorX, anchorY, baseRadius, paintBase)
      canvas.drawCircle(anchorX, anchorY, baseRadius, paintBaseEdge)
      canvas.drawCircle(knobX, knobY, knobRadius, paintKnob)
    } catch (_: Throwable) {}
  }
}
