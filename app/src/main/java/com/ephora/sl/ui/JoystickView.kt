package com.ephora.sl.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.ephora.sl.R

/**
 * Palanca FIJA de la 7.81 (sustituye a la flotante de la 7.80).
 *
 * La base vive SIEMPRE en el mismo sitio: el centro de esta vista, que el
 * layout ancla abajo a la izquierda con márgenes seguros. No aparece ni
 * desaparece: se dibuja siempre, con la bola en el centro en reposo.
 *
 * Tamaños (R.dimen.joystick_radius / joystick_knob, zona 160x160 dp):
 * base 56 dp de radio (112 dp de diámetro), bola 24 dp de radio. En un
 * POCO X4 Pro (unos 411 dp de ancho en vertical) la base ocupa ~27% del
 * ancho, frente al 54% de la flotante (110 dp de radio). La zona mide
 * 2 x (56 + 24) = 160 dp, así que la bola a máxima deflexión llega justo
 * al borde de la vista y nunca se sale: nada se corta, ni en vertical
 * ni en apaisado, se presione donde se presione dentro de la zona.
 *
 * La vista solo ocupa su zona (160x160 dp): los toques fuera de ella
 * llegan al GLSurfaceView (cámara por arrastre, pellizcar, doble toque
 * para recentrar) sin interferencias, y el segundo dedo no lo consume
 * esta vista (la cámara sigue funcionando mientras se usa la palanca).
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
  // Ancla FIJA: centro de la vista. Se fija en onSizeChanged (y se
  // reasegura antes de dibujar o procesar toques, por si cambia el tamaño
  // al girar sin recrear la activity).
  private var anchorX = 0f
  private var anchorY = 0f
  private var anchorReady = false
  private var knobX = 0f
  private var knobY = 0f
  private var active = false

  private val baseRadius: Float by lazy {
    try { resources.getDimension(R.dimen.joystick_radius) } catch (_: Throwable) { 56f * resources.displayMetrics.density }
  }
  private val knobRadius: Float by lazy {
    try { resources.getDimension(R.dimen.joystick_knob) } catch (_: Throwable) { 24f * resources.displayMetrics.density }
  }

  private val paintBase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = 0x8C0A0F1E.toInt()
  }
  private val paintBaseEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.5f * resources.displayMetrics.density
    color = 0x8038E1FF.toInt()
  }
  private val paintKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = 0xFF38E1FF.toInt()
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    // La base queda centrada en la vista; con la zona de 160 dp y radio
    // 56 dp hay 24 dp de margen a cada lado, así que la base nunca toca
    // el borde de la vista.
    anchorX = w / 2f
    anchorY = h / 2f
    anchorReady = w > 0 && h > 0
    try {
      paintBase.shader = android.graphics.RadialGradient(anchorX, anchorY - baseRadius * 0.3f, baseRadius, 0x2E38E1FF.toInt(), 0x8C0A0F1E.toInt(), android.graphics.Shader.TileMode.CLAMP)
    } catch (_: Throwable) {}
    try {
      paintKnob.shader = android.graphics.LinearGradient(0f, anchorY - knobRadius, 0f, anchorY + knobRadius, 0xFFCFEEFF.toInt(), 0xFF38E1FF.toInt(), android.graphics.Shader.TileMode.CLAMP)
    } catch (_: Throwable) {}
    if (!active) {
      knobX = anchorX
      knobY = anchorY
    }
  }

  private fun ensureAnchor() {
    if (!anchorReady && width > 0 && height > 0) {
      anchorX = width / 2f
      anchorY = height / 2f
      anchorReady = true
      if (!active) {
        knobX = anchorX
        knobY = anchorY
      }
    }
  }

  /** Mueve la bola hacia (x, y) de la vista, con deflexión limitada al radio de la base. */
  private fun deflect(x: Float, y: Float) {
    val dx = x - anchorX
    val dy = y - anchorY
    val len = kotlin.math.sqrt(dx * dx + dy * dy)
    val cl = if (len > baseRadius) baseRadius / len else 1f
    val cx = dx * cl
    val cy = dy * cl
    knobX = anchorX + cx
    knobY = anchorY + cy
    try { onMove?.invoke(cx / baseRadius, cy / baseRadius) } catch (_: Throwable) {}
    invalidate()
  }

  override fun onTouchEvent(e: MotionEvent): Boolean {
    try {
      when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          // Solo el primer dedo dentro de esta zona activa la palanca.
          // El ancla NO se mueve: la bola sigue al dedo desde el centro fijo.
          if (active) return false
          ensureAnchor()
          activePointer = e.getPointerId(0)
          active = true
          deflect(e.getX(0), e.getY(0))
          return true
        }
        MotionEvent.ACTION_MOVE -> {
          if (!active) return false
          val idx = e.findPointerIndex(activePointer)
          if (idx < 0) return true
          deflect(e.getX(idx), e.getY(idx))
          return true
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (!active) return false
          active = false
          activePointer = -1
          knobX = anchorX
          knobY = anchorY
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
    // La palanca fija se dibuja SIEMPRE (en reposo, bola en el centro).
    ensureAnchor()
    if (!anchorReady) return
    try {
      canvas.drawCircle(anchorX, anchorY, baseRadius, paintBase)
      canvas.drawCircle(anchorX, anchorY, baseRadius, paintBaseEdge)
      canvas.drawCircle(knobX, knobY, knobRadius, paintKnob)
    } catch (_: Throwable) {}
  }
}
