package com.ephora.sl

import android.content.Context
import android.opengl.GLUtils
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/** Clean OpenGL ES world view. Network/circuit state stays in AgentLoop and TerrainMesh. */
class SlWorldRenderer(private val ctx: Context) : GLSurfaceView.Renderer {
  var onStats: ((String) -> Unit)? = null
  var initError: String? = null
  var lastFase = "inicio"
  var startOk = false
    private set
  @Volatile private var running = false
  private var view: GLSurfaceView? = null
  private var configuredSurface: GLSurfaceView? = null
  private var width = 1
  private var height = 1
  private var program = 0
  private var posLoc = -1
  private var normalLoc = -1
  private var mvpLoc = -1
  private var colorLoc = -1
  private var uvLoc = -1
  private var uvTransformLoc = -1
  private var uvRotationLoc = -1
  private var texGenLoc = -1
  private var objectScaleLoc = -1
  private var samplerLoc = -1
  private var useTextureLoc = -1
  private var terrainModeLoc = -1
  private var terrainSamplerLocs = IntArray(4) { -1 }
  private var terrainStartLoc = -1
  private var terrainRangeLoc = -1
  // 7.85 animación: programa skinned + ubicaciones (G1a). Si el shader
  // skinned falla, skinProgram queda en 0 y el avatar usa el path rígido.
  private var skinProgram = 0
  private var skinPosLoc = -1
  private var skinNormalLoc = -1
  private var skinUvLoc = -1
  private var skinMvpLoc = -1
  private var skinColorLoc = -1
  private var skinUvTransformLoc = -1
  private var skinUvRotationLoc = -1
  private var skinTexGenLoc = -1
  private var skinObjectScaleLoc = -1
  private var skinSamplerLoc = -1
  private var skinUseTextureLoc = -1
  private var skinTerrainModeLoc = -1
  private var skinBoneIdxLoc = -1
  private var skinBoneWgtLoc = -1
  private var skinBonesLoc = -1
  private var cube: FloatBuffer? = null
  private var sphere: FloatBuffer? = null
  private var cylinder: FloatBuffer? = null
  private var waterPlane: FloatBuffer? = null
  private var avatarUpper: FloatBuffer? = null
  private var avatarLower: FloatBuffer? = null
  private var avatarHead: FloatBuffer? = null
  // 7.84 B6: ojos y pestañas (avatar_eye.llm / avatar_eyelashes.llm,
  // ya descargados por fetchAvatarAssets en cada build).
  private var avatarEye: FloatBuffer? = null
  private var avatarEyelashes: FloatBuffer? = null
  private var avatarUpperVerts = 0
  private var avatarLowerVerts = 0
  private var avatarHeadVerts = 0
  private var avatarEyeVerts = 0
  private var avatarEyelashesVerts = 0
  private var avatarAssetsLoaded = false
  private var avatarAssetState = "-"
  // 7.85 animación: pesos de skinning por malla + buffers GL (S2).
  private var avatarSkinUpper: AvatarSkinWeights.SkinnedMesh? = null
  private var avatarSkinLower: AvatarSkinWeights.SkinnedMesh? = null
  private var avatarSkinHead: AvatarSkinWeights.SkinnedMesh? = null
  private var avatarSkinEye: AvatarSkinWeights.SkinnedMesh? = null
  private var avatarSkinEyelashes: AvatarSkinWeights.SkinnedMesh? = null
  private var avatarSkinUpperBuf: AvatarSkinWeights.SkinnedBuffers? = null
  private var avatarSkinLowerBuf: AvatarSkinWeights.SkinnedBuffers? = null
  private var avatarSkinHeadBuf: AvatarSkinWeights.SkinnedBuffers? = null
  private var avatarSkinEyeBuf: AvatarSkinWeights.SkinnedBuffers? = null
  private var avatarSkinEyelashesBuf: AvatarSkinWeights.SkinnedBuffers? = null
  private var avatarSkinCheckLine = "-"
  private var terrain: FloatBuffer? = null
  private var terrainIndices: ShortBuffer? = null
  private var terrainCount = 0
  private var terrainVersion = -1L
  private var terrainTextureUuid = ""
  private var terrainGpuTextures = 0
  private var terrainBitmapHits = 0
  private var terrainBitmapMisses = 0
  private val projection = FloatArray(16)
  private val camera = FloatArray(16)
  private val model = FloatArray(16)
  private val vp = FloatArray(16)
  private val mvp = FloatArray(16)
  private val identity = FloatArray(16)
  private var targetX = 0.0
  private var targetY = 25.0
  private var targetZ = 0.0
  // 7.85: diagnóstico del follow (para CAM-FOLLOW en GFX-DIAG).
  private var camLastGap = 0.0
  private var camLastKT = 0.0
  private var camLastAvFresh = false
  private var camSnap = false
  private var camLastDesX = 0.0
  private var camLastDesY = 0.0
  private var camLastDesZ = 0.0
  private var orbitYaw = 0.25
  private var orbitPitch = 0.30
  private var orbitDistance = 7.0
  // 7.82 C3/C5: altura de terreno bajo el ojo (para el tope de cámara y
  // el diagnóstico terrEye= en GFX-DIAG). NaN = sin dato de terreno.
  @Volatile private var eyeTerrainH = Float.NaN
  private var downX = 0f
  private var downY = 0f
  private var downSpan = 0f
  private var fpsT0 = 0L
  private var fpsFrames = 0
  private var fps = 0
  private var drawCount = 0
  private var touchCount = 0L
  private var lastTouch = 0L
  private var lastDragMs = 0L    // 7.81 C6: último arrastre/pellizco de cámara
  private var lastFrame = 0L
  // 7.84: ojo REAL del último frame (para GFX-DIAG; antes se imprimía
  // una fórmula sin cos(pitch) en X/Z, que no era el ojo).
  private var lastEyeX = 0.0
  private var lastEyeY = 0.0
  private var lastEyeZ = 0.0
  // 7.84 FPS: estructuras reutilizadas entre frames (antes se alocaban
  // en cada frame: HashMap de objetos, lista de mallas visibles).
  private val objMapReuse = HashMap<Long, PrimDecoder.Prim>(2048)
  private val visibleMeshIdsReuse = ArrayList<String>()
  // 7.84 FPS: scratch reutilizable para el color del drawMesh (antes
  // floatArrayOf por cara y por objeto, ~4000/frame).
  private val scratchColor = FloatArray(4)
  private val scratchWhite = FloatArray(4)
  @Volatile private var firstFrameLatencyMs = -1L
  @Volatile private var glSurfaceCreated = false
  @Volatile private var glSurfaceChanged = false
  private var openStartedAt = 0L
  private var openGeneration = 0
  private var sceneObjects = 0
  private var meshReferences = 0
  private var meshObjects = 0
  // 7.83 C17: la textura GL guarda su AlphaKind junto al id, para que la
  // clasificación de pasadas no tenga que re-escanear el bitmap.
  private data class GlTexture(val id: Int, val alphaKind: ImageAssets.AlphaKind)
  private val glTextures = LinkedHashMap<String, GlTexture>()
  // 7.83 C17/C16: contadores del último frame y de subidas GL fallidas.
  @Volatile private var lastPassOpaque = 0
  @Volatile private var lastPassAlpha = 0
  @Volatile private var lastAlphaTint = 0
  @Volatile private var lastAlphaTex = 0
  @Volatile private var lastAlphaUnknown = 0
  @Volatile private var lastDrawnTexCount = 0
  @Volatile private var glUploadFail = 0
  @Volatile private var lastGlErr = "-"
  @Volatile private var npotCount = 0
  // 7.83: estado del avatar propio en el último frame.
  @Volatile private var ownAvatarFrameState = "sin-3d"
  private var texturedObjects = 0
  @Volatile private var frPub = 0
  @Volatile private var frCull = 0
  @Volatile private var frMesh = 0
  @Volatile private var frShaped = 0
  @Volatile private var frShapedTry = 0
  @Volatile private var frTex = 0
  @Volatile private var frBeige = 0
  @Volatile private var frAvatar = 0
  // 7.84 C2: objetos que quedan invisibles (sin malla ni forma: el
  // `continue` final del bucle) y objetos de malla cuya geometría aún no
  // llegó (meshId no vacío, meshGeometry null). Sin estos contadores no
  // se sabe si "no se dibuja" es por falta de asset o por otra cosa.
  @Volatile private var frInvisible = 0
  @Volatile private var frPendingMesh = 0
  @Volatile private var frMuMesh = "-"
  @Volatile private var frMuShaped = "-"
  @Volatile private var frMuTex = "-"
  @Volatile private var frMuBeige = "-"
  @Volatile private var frDiffLatch = "sin-frame-aun"
  private var frPrev = LinkedHashSet<Long>()
  private var lastFrDiff = 0L
  // 7.83 C17: una cara lista para dibujar en una de las dos pasadas.
  private enum class AlphaReason { NONE, TINT, TEXTURE, UNKNOWN }
  // 7.84 FPS: DrawItem MUTABLE y reutilizable. La 7.83 creaba una
  // instancia data-class por cara y frame (~4000/frame) + 2 ArrayList +
  // 1 FramePass: a fps=1 (reporte 7.83) esa alocación es la sospecha
  // principal. El pool vive en el renderer; cada frame se resetea el
  // cursor y se reutilizan los objetos del frame anterior. El tinte ya
  // no es un FloatArray sino 4 floats (r/g/b/a).
  private class DrawItem {
    var buffer: FloatBuffer? = null
    var vertexCount = 0
    var x = 0.0; var y = 0.0; var z = 0.0
    var sx = 0f; var sy = 0f; var sz = 0f
    var yaw = 0f
    var r = 1f; var g = 1f; var b = 1f; var a = 1f
    var textureUuid = ""
    var scaleS = 1f; var scaleT = 1f; var offsetS = 0f; var offsetT = 0f
    var rotation = 0f; var texGen = 0; var firstVertex = 0
    var qx = 0f; var qy = 0f; var qz = 0f; var qw = 1f
    var transparent = false; var dist2 = 0.0; var seq = 0
    // 7.85 animación: buffers de skinning + matrices de huesos (G2).
    var skin: AvatarSkinWeights.SkinnedBuffers? = null
    var bones: FloatArray? = null
  }
  private val drawItemPool = ArrayList<DrawItem>()
  private var drawItemCursor = 0
  private fun obtainDrawItem(): DrawItem {
    if (drawItemCursor < drawItemPool.size) return drawItemPool[drawItemCursor++]
    val it = DrawItem()
    drawItemPool.add(it)
    drawItemCursor++
    return it
  }
  // 7.84 FPS: comparador estático de la pasada alfa (antes se creaba
  // uno nuevo con sortWith en cada frame).
  private val alphaComparator = compareByDescending<DrawItem> { it.dist2 }.thenBy { it.seq }
  // 7.85 FPS estructural: comparador estático de la pasada opaca por
  // textura (la pasada opaca no depende del orden: depth-test on y
  // depth-write on). Agrupar por textura minimiza los binds.
  private val opaqueComparator = compareBy<DrawItem> { it.textureUuid }.thenBy { it.seq }
  // 7.85 FPS estructural: VBOs. Cada buffer de geometría (cara de mesh,
  // forma de prim, malla de avatar) se sube UNA vez a la GPU; por frame
  // solo se bindea. Sin esto cada draw re-validaba arrays del lado del
  // cliente (~3000 draws/frame a fps=1). La clave es la IDENTIDAD del
  // buffer (dos buffers distintos pueden tener el mismo contenido, y
  // FloatBuffer.equals compara contenido, no identidad).
  private data class VboEntry(val buf: FloatBuffer, val id: Int)
  private val vboCache = LinkedHashMap<Int, VboEntry>()
  @Volatile private var vboCount = 0
  @Volatile private var vboUploads = 0
  // 7.85: planos del frustum (de la VP del frame) para el culling por
  // esfera: sin él todo lo que estaba detrás de la cámara se dibujaba
  // igual (el único descarte era la distancia 2D).
  private val frustumPlanes = FloatArray(24)
  private var frustumValid = false
  @Volatile private var frFrustum = 0
  @Volatile private var frMerged = 0
  // 7.85: caché de estado GL por frame (uniforms y binds): las caras de
  // un mismo objeto comparten modelo, tinte y textura; re-subir ~10
  // uniforms por cara es coste puro. Se invalida al inicio de cada
  // frame (la VP cambia) y al recrear la superficie (programa nuevo).
  private var stValid = false
  private var stX = 0.0; private var stY = 0.0; private var stZ = 0.0
  private var stSx = 0f; private var stSy = 0f; private var stSz = 0f
  private var stQx = 0f; private var stQy = 0f; private var stQz = 0f; private var stQw = 1f
  private var stYaw = 0f
  private var stR = 0f; private var stG = 0f; private var stB = 0f; private var stA = 0f
  private var stTexId = -1
  private var stUseTex = -1
  private var stScaleS = 0f; private var stScaleT = 0f; private var stOffsetS = 0f; private var stOffsetT = 0f
  private var stRotation = 0f; private var stTexGen = -1
  private var stObjSx = 0f; private var stObjSy = 0f; private var stObjSz = 0f
  private var stTerrainMode = -1
  // 7.83 C16/C17: estado por frame de las dos pasadas y del snapshot.
  private class FramePass {
    val opaque = ArrayList<DrawItem>()
    val alpha = ArrayList<DrawItem>()
    val drawnTex = LinkedHashSet<String>()
    var seq = 0
    var alphaTint = 0
    var alphaTex = 0
    var alphaUnknown = 0
    var ownSeen = false
    var ownDrawn = false
    // 7.84 FPS: el FramePass se REUTILIZA (antes `val pass = FramePass()`
    // por frame). Las listas se limpian; los DrawItem del pool se
    // rellenan de nuevo por obtainDrawItem().
    fun reset() {
      opaque.clear(); alpha.clear(); drawnTex.clear()
      seq = 0; alphaTint = 0; alphaTex = 0; alphaUnknown = 0
      ownSeen = false; ownDrawn = false
    }
  }
  private val framePass = FramePass()
  private fun probeTex(o: PrimDecoder.Prim): String {
    try {
      for (tf in o.texFaces) {
        val u = tf.uuid
        if (u.isNotEmpty() && u != NULL_TEXTURE_UUID) return u
      }
    } catch(_: Throwable) {}
    return try { if (o.tex != NULL_TEXTURE_UUID) o.tex else "" } catch(_: Throwable) { "" }
  }
  private fun texHit(o: PrimDecoder.Prim): Boolean {
    try {
      for (tf in o.texFaces) {
        val u = tf.uuid
        if (u.isNotEmpty() && u != NULL_TEXTURE_UUID && glTextures.containsKey(u.lowercase())) return true
      }
    } catch(_: Throwable) {}
    val u = try { o.tex } catch(_: Throwable) { "" }
    return u.isNotEmpty() && u != NULL_TEXTURE_UUID && glTextures.containsKey(u.lowercase())
  }
  // 7.83 C17: alfa real de una textura para la clasificación de pasadas.
  // null = MISSING (UUID válido pero sin bitmap en caché ni textura GL:
  // aún no descargada; no confundir con UNKNOWN).
  private fun textureAlphaKindOrNull(uuid: String): ImageAssets.AlphaKind? {
    val key = uuid.lowercase()
    glTextures[key]?.let { return it.alphaKind }
    if (!ImageAssets.has(key)) return null
    return ImageAssets.alphaKind(key)
  }
  // 7.83 C17: clasificar una cara y encolarla en la pasada opaca o en la
  // pasada alfa. La decisión se toma aquí, con el alfa REAL de la textura
  // y el alfa del tinte; drawMesh ya no decide por tinte. kind AVATAR:
  // base forzada opaca (la ropa/transparencia del avatar es H2).
  private fun enqueueItem(pass: FramePass, eyeX: Double, eyeY: Double, eyeZ: Double,
                          buffer: FloatBuffer?, vertexCount: Int, x: Double, y: Double, z: Double,
                          sx: Float, sy: Float, sz: Float, yaw: Float, tintR: Float, tintG: Float, tintB: Float, tintA: Float, tex: String,
                          scaleS: Float, scaleT: Float, offsetS: Float, offsetT: Float, rotation: Float,
                          texGen: Int, firstVertex: Int, qx: Float, qy: Float, qz: Float, qw: Float,
                          kind: Int, skin: AvatarSkinWeights.SkinnedBuffers? = null, bones: FloatArray? = null) {
    val b = buffer ?: return
    val tintAlpha = tintA
    val texKind: ImageAssets.AlphaKind? = if (kind == KIND_AVATAR) ImageAssets.AlphaKind.OPAQUE
      else if (tex.isEmpty() || tex == NULL_TEXTURE_UUID) null
      else textureAlphaKindOrNull(tex)
    val reason = when {
      tintAlpha < 0.999f -> AlphaReason.TINT
      texKind == ImageAssets.AlphaKind.BLENDED || texKind == ImageAssets.AlphaKind.CUTOUT -> AlphaReason.TEXTURE
      texKind == ImageAssets.AlphaKind.UNKNOWN -> AlphaReason.UNKNOWN
      else -> AlphaReason.NONE
    }
    val transparent = reason != AlphaReason.NONE
    when (reason) {
      AlphaReason.TINT -> pass.alphaTint++
      AlphaReason.TEXTURE -> pass.alphaTex++
      AlphaReason.UNKNOWN -> pass.alphaUnknown++
      AlphaReason.NONE -> {}
    }
    if (tex.isNotEmpty() && tex != NULL_TEXTURE_UUID) {
      try { pass.drawnTex.add(tex.lowercase()) } catch(_: Throwable) {}
    }
    val dx = x - eyeX
    val dy = y - eyeY
    val dz = z - eyeZ
    // 7.84 FPS: DrawItem del pool (sin `new` por cara).
    val item = obtainDrawItem()
    item.buffer = b; item.vertexCount = vertexCount
    item.x = x; item.y = y; item.z = z
    item.sx = sx; item.sy = sy; item.sz = sz
    item.yaw = yaw
    item.r = tintR; item.g = tintG; item.b = tintB; item.a = tintA
    item.textureUuid = tex
    item.scaleS = scaleS; item.scaleT = scaleT; item.offsetS = offsetS; item.offsetT = offsetT
    item.rotation = rotation; item.texGen = texGen; item.firstVertex = firstVertex
    item.qx = qx; item.qy = qy; item.qz = qz; item.qw = qw
    // 7.85 animación: asignar SIEMPRE (los DrawItem se reutilizan del
    // pool; un avatar sin pose debe limpiar el skin del frame anterior).
    item.skin = skin; item.bones = bones
    item.transparent = transparent
    item.dist2 = dx * dx + dy * dy + dz * dz
    item.seq = pass.seq++
    if (transparent) pass.alpha.add(item) else pass.opaque.add(item)
  }
  // 7.83 C16: cuántas texturas del snapshot aún no tienen bitmap ni GL.
  private fun drawnMissCount(): Int {
    return try {
      val ids = lastDrawnTexIds
      var miss = 0
      for (id in ids) {
        val key = id.lowercase()
        if (!ImageAssets.has(key) && !glTextures.containsKey(key)) miss++
      }
      miss
    } catch (_: Throwable) { -1 }
  }
  private fun drawnSnapAgeMs(): Long =
    if (lastDrawnTexAtMs <= 0L) -1L
    else (SystemClock.elapsedRealtime() - lastDrawnTexAtMs).coerceAtLeast(0L)
  private fun sid(s: String, o: PrimDecoder.Prim): String {
    return s + (if (s.isEmpty()) "" else " ") + o.id.toString() + ":" + "%.0f,%.0f,%.0f".format(o.x, o.y, o.z)
  }
  private fun updateFrDiff(objects: List<PrimDecoder.Prim>) {
    val ids = LinkedHashSet<Long>()
    try { for (o in objects) ids.add(o.id) } catch(_: Throwable) {}
    var ap: List<Long> = emptyList()
    try { ap = ids.filter { !frPrev.contains(it) } } catch(_: Throwable) {}
    var go: List<Long> = emptyList()
    try { go = frPrev.filter { !ids.contains(it) } } catch(_: Throwable) {}
    try { frDiffLatch = "pantalla-entra=" + ap.size + " [" + ap.take(3).joinToString(" ") + "] pantalla-sale=" + go.size + " [" + go.take(3).joinToString(" ") + "]" } catch(_: Throwable) {}
    try { frPrev.clear() } catch(_: Throwable) {}
    try { frPrev.addAll(ids) } catch(_: Throwable) {}
  }
  private data class Pose(val x:Double,val y:Double,val z:Double,val qx:Float,val qy:Float,val qz:Float,val qw:Float)
  private fun qMul(ax:Float,ay:Float,az:Float,aw:Float,bx:Float,by:Float,bz:Float,bw:Float)=floatArrayOf(aw*bx+ax*bw+ay*bz-az*by,aw*by-ax*bz+ay*bw+az*bx,aw*bz+ax*by-ay*bx+az*bw,aw*bw-ax*bx-ay*by-az*bz)
  private fun qRotate(qx:Float,qy:Float,qz:Float,qw:Float,x:Double,y:Double,z:Double):DoubleArray{
    val tx=2.0*(qy*z-qz*y);val ty=2.0*(qz*x-qx*z);val tz=2.0*(qx*y-qy*x)
    return doubleArrayOf(x+qw*tx+(qy*tz-qz*ty),y+qw*ty+(qz*tx-qx*tz),z+qw*tz+(qx*ty-qy*tx))
  }
  private fun poseOf(o:PrimDecoder.Prim,map:Map<Long,PrimDecoder.Prim>,depth:Int=0):Pose{
    if(depth>=2||o.parentId<=0L)return Pose(o.x,o.y,o.z,o.rotX,o.rotY,o.rotZ,o.rotW)
    val parent=map[o.parentId]?:return Pose(o.x,o.y,o.z,o.rotX,o.rotY,o.rotZ,o.rotW)
    val p=poseOf(parent,map,depth+1)
    val v=qRotate(p.qx,p.qy,p.qz,p.qw,o.x,o.y,o.z)
    val q=qMul(p.qx,p.qy,p.qz,p.qw,o.rotX,o.rotY,o.rotZ,o.rotW)
    val l=kotlin.math.sqrt(q[0]*q[0]+q[1]*q[1]+q[2]*q[2]+q[3]*q[3]).coerceAtLeast(1e-6f)
    return Pose(p.x+v[0],p.y+v[1],p.z+v[2],q[0]/l,q[1]/l,q[2]/l,q[3]/l)
  }

  fun frameLine(): String {
    return "ADV-FRAME pub=" + frPub + " cull=" + frCull + " frustum=" + frFrustum + " merged=" + frMerged + " vbo=" + vboCount + "/" + vboUploads + " mesh=" + frMesh + " forma=" + frShaped + " formaTry=" + frShapedTry + " tex=" + frTex + " beige=" + frBeige + " avatar=" + frAvatar + " inv=" + frInvisible + " pendMesh=" + frPendingMesh + " pubLine=" + PrimDecoder.pubLast + "/" + PrimDecoder.recsLast + " malla=[" + frMuMesh + "] formaM=[" + frMuShaped + "] texM=[" + frMuTex + "] beigeM=[" + frMuBeige + "] " + frDiffLatch
  }

  fun applyMetrics(w: Int, h: Int) { width = w.coerceAtLeast(1); height = h.coerceAtLeast(1) }

  /** Register the GL renderer before the hidden SurfaceView is first made visible. */
  fun prepare(surface: GLSurfaceView): Boolean {
    return try {
      view = surface
      if (configuredSurface !== surface) {
        surface.setEGLContextClientVersion(2)
        surface.setEGLConfigChooser(8, 8, 8, 0, 24, 8)
        surface.preserveEGLContextOnPause = true
        surface.setRenderer(this)
        configuredSurface = surface
      }
      surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
      true
    } catch (e: Throwable) {
      initError = "prepare " + e.javaClass.simpleName + ":" + (e.message ?: "")
      lastFase = "prepare-error"
      false
    }
  }

  fun start(surface: GLSurfaceView, fw: Int = 0, fh: Int = 0): Boolean {
    return try {
      view = surface
      if (fw > 1 && fh > 1) applyMetrics(fw, fh) else applyMetrics(surface.width, surface.height)
      openGeneration++
      val generation = openGeneration
      openStartedAt = SystemClock.elapsedRealtime()
      firstFrameLatencyMs = -1L
      running = true
      startOk = true
      lastFase = if (glSurfaceCreated && glSurfaceChanged) "GLES-preparado" else "esperando-superficie"
      if (!prepare(surface)) throw IllegalStateException(initError ?: "renderer-prepare")
      surface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
      surface.onResume()
      surface.requestRender()
      surface.post {
        if (running) {
          try { surface.requestRender() } catch (_: Throwable) {}
          requestFirstFrame(surface, generation, 0)
        }
      }
      surface.setOnTouchListener { _, e -> onTouch(e); true }
      true
    } catch (e: Throwable) {
      running = false
      startOk = false
      initError = e.javaClass.simpleName + ":" + (e.message ?: "")
      lastFase = "start"
      false
    }
  }

  /** Keep nudging a newly visible surface while Android completes its first traversal. */
  private fun requestFirstFrame(surface: GLSurfaceView, generation: Int, attempt: Int) {
    if (!running || generation != openGeneration || firstFrameLatencyMs >= 0L || attempt >= 16) return
    try {
      if (!surface.holder.surface.isValid || !surface.isShown) lastFase = "esperando-superficie"
      surface.requestRender()
      surface.postDelayed({ requestFirstFrame(surface, generation, attempt + 1) }, 150L)
    } catch (_: Throwable) {}
  }

  private fun onTouch(e: MotionEvent) {
    try {
      val now = SystemClock.elapsedRealtime()
      touchCount++
      lastTouch = now
      if (e.pointerCount > 1) {
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        val span = kotlin.math.sqrt(dx * dx + dy * dy)
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) downSpan = span
        else if (e.actionMasked == MotionEvent.ACTION_MOVE && downSpan > 0f) {
          // 7.84: ratio por evento acotado [0.8,1.25]: con los dedos
          // juntos el ratio se dispara y la distancia saltaba a 13 m
          // (reporte 7.83: ojo a ~13-14 m del target, no 7 m).
          val ratio = (downSpan / span.coerceAtLeast(1f)).coerceIn(0.8f, 1.25f)
          orbitDistance = (orbitDistance * ratio).coerceIn(3.0, 30.0)
          downSpan = span
          lastDragMs = now
        }
      } else when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
        MotionEvent.ACTION_MOVE -> {
          val dx = e.x - downX; val dy = e.y - downY
          orbitYaw += dx * 0.006
          // 7.84: orbitYaw envuelto a (-PI,PI] para que no crezca sin
          // límite con el arrastre (el diagnóstico AU-ENVIA camYaw=962 era
          // orbitYaw acumulado sin envolver).
          orbitYaw = Math.atan2(Math.sin(orbitYaw), Math.cos(orbitYaw))
          // 7.84: piso de pitch -0.15 -> 0.10: el ojo siempre por encima
          // del target (antes el pitch negativo metía la cámara baja y
          // parecía mirar a los pies/chamorros desde abajo).
          orbitPitch = (orbitPitch + dy * 0.004).coerceIn(0.10, 1.05)
          downX = e.x; downY = e.y
          lastDragMs = now
        }
        MotionEvent.ACTION_UP -> if (now - lastTap < 350L) recenter()
      }
      if (e.actionMasked == MotionEvent.ACTION_UP) lastTap = now
    } catch (_: Throwable) {}
  }
  private var lastTap = 0L
  // 7.84: zoom explícito en pantalla (botones +/−): el pinch no le
  // funciona a Rerir y no había manera de alejar/acercar. zoomBy(0.8)
  // acerca, zoomBy(1.25) aleja; zoomReset() vuelve detrás del avatar
  // (distancia 7 m, pitch 0.30).
  fun zoomBy(factor: Float) {
    try {
      orbitDistance = (orbitDistance * factor).coerceIn(3.0, 30.0)
      lastDragMs = SystemClock.elapsedRealtime()
    } catch(_: Throwable) {}
  }
  fun zoomReset() {
    try {
      orbitDistance = 7.0
      orbitPitch = 0.30
      orbitYaw = Math.PI - AgentLoop.avatarYaw.toDouble()
      lastDragMs = SystemClock.elapsedRealtime()
    } catch(_: Throwable) {}
  }
  private fun recenter() {
    // 7.84: recentrar también resetea la órbita (antes solo tocaba el
    // target, que se sobrescribía cada frame: era un no-op).
    zoomReset()
  }

  override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
    try {
      GLES20.glClearColor(0.34f, 0.55f, 0.78f, 1f)
      GLES20.glEnable(GLES20.GL_DEPTH_TEST)
      GLES20.glDepthFunc(GLES20.GL_LEQUAL)
      GLES20.glDisable(GLES20.GL_BLEND)
      program = linkProgram(VERTEX, FRAGMENT)
      posLoc = GLES20.glGetAttribLocation(program, "aPosition")
      normalLoc = GLES20.glGetAttribLocation(program, "aNormal")
      uvLoc = GLES20.glGetAttribLocation(program, "aUv")
      mvpLoc = GLES20.glGetUniformLocation(program, "uMvp")
      colorLoc = GLES20.glGetUniformLocation(program, "uColor")
      uvTransformLoc = GLES20.glGetUniformLocation(program, "uUvTransform")
      uvRotationLoc = GLES20.glGetUniformLocation(program, "uUvRotation")
      texGenLoc = GLES20.glGetUniformLocation(program, "uTexGen")
      objectScaleLoc = GLES20.glGetUniformLocation(program, "uObjectScale")
      samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")
      useTextureLoc = GLES20.glGetUniformLocation(program, "uUseTexture")
      terrainModeLoc = GLES20.glGetUniformLocation(program, "uTerrainMode")
      terrainSamplerLocs = IntArray(4) { GLES20.glGetUniformLocation(program, "uTerrain$it") }
      terrainStartLoc = GLES20.glGetUniformLocation(program, "uTerrainStart")
      terrainRangeLoc = GLES20.glGetUniformLocation(program, "uTerrainRange")
      // 7.85 animación: programa skinned (G1b). Try/catch propio: si el
      // shader skinned falla, skinProgram queda en 0 y el avatar usa el
      // path rígido (pose T) sin tumbar el renderer.
      // 7.85.1: APAGADO (SKIN_PROGRAM_ENABLED=false) mientras se aísla el
      // crash del primer frame 3D de la 7.85.
      if (SKIN_PROGRAM_ENABLED) {
      try {
        skinProgram = linkProgram(AvatarSkinning.VERTEX_SKINNED, FRAGMENT)
        skinPosLoc = GLES20.glGetAttribLocation(skinProgram, "aPosition")
        skinNormalLoc = GLES20.glGetAttribLocation(skinProgram, "aNormal")
        skinUvLoc = GLES20.glGetAttribLocation(skinProgram, "aUv")
        skinBoneIdxLoc = GLES20.glGetAttribLocation(skinProgram, AvatarSkinning.ATTR_BONE_INDICES)
        skinBoneWgtLoc = GLES20.glGetAttribLocation(skinProgram, AvatarSkinning.ATTR_BONE_WEIGHTS)
        skinMvpLoc = GLES20.glGetUniformLocation(skinProgram, "uMvp")
        skinColorLoc = GLES20.glGetUniformLocation(skinProgram, "uColor")
        skinUvTransformLoc = GLES20.glGetUniformLocation(skinProgram, "uUvTransform")
        skinUvRotationLoc = GLES20.glGetUniformLocation(skinProgram, "uUvRotation")
        skinTexGenLoc = GLES20.glGetUniformLocation(skinProgram, "uTexGen")
        skinObjectScaleLoc = GLES20.glGetUniformLocation(skinProgram, "uObjectScale")
        skinSamplerLoc = GLES20.glGetUniformLocation(skinProgram, "uTexture")
        skinUseTextureLoc = GLES20.glGetUniformLocation(skinProgram, "uUseTexture")
        skinTerrainModeLoc = GLES20.glGetUniformLocation(skinProgram, "uTerrainMode")
        skinBonesLoc = GLES20.glGetUniformLocation(skinProgram, AvatarSkinning.UNIFORM_BONES)
      } catch (_: Throwable) { skinProgram = 0 }
      }
      glTextures.clear()
      // 7.85: la superficie nueva pierde también los VBOs (los nombres
      // GL mueren con el contexto) y la caché de estado GL.
      vboCache.clear()
      vboCount = 0
      frustumValid = false
      invalidateDrawState()
      // 7.83 C16: la superficie nueva pierde todas las texturas GL.
      lastDrawnTexIds = emptyList()
      lastDrawnTexAtMs = 0L
      lastDrawnTexSeq = 0L
      cube = makeCube()
      sphere = makeSphere()
      cylinder = makeCylinder()
      waterPlane = makeWaterPlane()
      terrainVersion = -1L
      glSurfaceCreated = true
      glSurfaceChanged = false
      lastFase = "GLES-contexto"
    } catch (e: Throwable) {
      initError = "GLES " + e.javaClass.simpleName + ":" + (e.message ?: "")
      lastFase = "GLES-error"
    }
  }

  override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
    width = w.coerceAtLeast(1); height = h.coerceAtLeast(1)
    GLES20.glViewport(0, 0, width, height)
    Matrix.perspectiveM(projection, 0, 60f, width.toFloat() / height.toFloat(), 0.25f, 512f)
    glSurfaceChanged = true
    lastFase = "GLES-superficie-${width}x$height"
  }

  override fun onDrawFrame(gl: GL10?) {
    if (!running || program == 0) return
    try {
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
      GLES20.glUseProgram(program)
      val objects = AgentLoop.objetos
      // 7.79: el avatar propio se identifica aquí para el filtro de
      // appearance y para el objetivo de cámara; TODOS los avatares se
      // dibujan en el bucle de objetos.
      val ownAvatarRec = try { AgentLoop.ownAvatar() } catch(_: Throwable) { null }
      // 7.84: el objetivo usa la z REAL del avatar propio (ObjectUpdate),
      // no la z predicha (cuantizada a pasos de 4 m por el Coarse y nunca
      // reconciliada en movimiento): el reporte 7.83 mostraba el target
      // en 1001.1 con los pies en 1001.8 (1.8 m bajo la pelvis). Si el
      // registro propio no es fresco (<5 s), se usa la predicción. El
      // objetivo se suaviza hacia el deseado (k=1-exp(-6*dt)) para no
      // saltar con cada terse.
      val avRec = ownAvatarRec
      val avFresh = avRec != null && (System.currentTimeMillis() - avRec.seen) < 5000L
      // 7.85: av.z es la PELVIS, no los pies (la posición del avatar en
      // ObjectUpdate es su joint raíz mPelvis). Por eso el target es
      // pelvis + 0.3 m (pecho), no pies + 1.1 m como ponía la 7.84: con
      // +1.1 la cámara apuntaba 1.1 m por encima de la pelvis, por encima
      // de la cabeza (1.87 m). Ver punto 3 en drawRealAvatar.
      val desX = if (avFresh && avRec != null) avRec.x - 128.0 else AgentLoop.px - 128.0
      val desY = if (avFresh && avRec != null) avRec.z + 0.3 else AgentLoop.pz + 0.3
      val desZ = if (avFresh && avRec != null) -(avRec.y - 128.0) else -(AgentLoop.py - 128.0)
      // 7.85: el follow de la 7.84 no convergía (reporte 7.84: target 11 m
      // atrás del avatar pese a kT≈0.95 en teoría; la causa exacta no se
      // pudo probar estáticamente: el código, leído, debería converger).
      // Tres garantías por construcción: (1) si el hueco es >1.5 m se
      // ENGANCHA directo al deseado, sin suavizado; (2) dtT tiene piso de
      // 100 ms, así que kT nunca cae por debajo de 0.45 aunque el reloj
      // de frame se comporte raro; (3) CAM-FOLLOW en GFX-DIAG muestra
      // des/target/hueco/avFresh/kT/snap para que la próxima prueba lo
      // demuestre. A 1 fps caminando el hueco por frame es ~3.2 m y el
      // enganche mantiene la cámara pegada al avatar (antes el avatar
      // salía de cámara); a fps alto el hueco es pequeño y suaviza normal.
      val gapX = desX - targetX
      val gapY = desY - targetY
      val gapZ = desZ - targetZ
      val gap = kotlin.math.sqrt(gapX * gapX + gapY * gapY + gapZ * gapZ)
      camLastGap = gap
      camLastAvFresh = avFresh
      camLastDesX = desX; camLastDesY = desY; camLastDesZ = desZ
      if (lastFrame <= 0L || gap > 1.5) { targetX = desX; targetY = desY; targetZ = desZ; camSnap = true; camLastKT = 1.0 }
      else {
        val dtT = ((SystemClock.elapsedRealtime() - lastFrame).coerceIn(100L, 500L)) / 1000.0
        val kT = 1.0 - kotlin.math.exp(-6.0 * dtT)
        targetX += gapX * kT
        targetY += gapY * kT
        targetZ += gapZ * kT
        camSnap = false
        camLastKT = kT
      }
      // 7.81 C6: cámara follow estilo Genshin: con movimiento activo y sin
      // haber arrastrado la cámara en >1.5 s, la órbita tiende a quedar
      // detrás del avatar (orbitYaw -> PI - avatarYaw). Cualquier arrastre
      // pone lastDragMs=ahora y cancela el follow hasta reanudar el movimiento.
      try {
        if (AgentLoop.lastMovementFlags != 0 && lastFrame > 0L) {
          val nowF = SystemClock.elapsedRealtime()
          if (nowF - lastDragMs > 1500L) {
            val target = Math.PI - AgentLoop.avatarYaw.toDouble()
            val d = kotlin.math.atan2(kotlin.math.sin(target - orbitYaw), kotlin.math.cos(target - orbitYaw))
            val dtF = ((nowF - lastFrame).coerceIn(0L, 500L)) / 1000.0
            // 7.84: el follow era 1.2/s siempre: con el avatar girado >90°
            // la cámara tardaba demasiado y "rebasaba" al avatar. A 2.5/s
            // cuando el desfase es grande, 1.2/s para el ajuste fino.
            val rate = if (kotlin.math.abs(d) > 1.57) 2.5 else 1.2
            orbitYaw += d * (1.0 - kotlin.math.exp(-rate * dtF)).coerceIn(0.0, 1.0)
          }
        }
      } catch(_: Throwable) {}
      val cp = cos(orbitPitch); val sp = sin(orbitPitch)
      val eyeX = targetX + cos(orbitYaw) * cp * orbitDistance
      var eyeY = targetY + sp * orbitDistance
      val eyeZ = targetZ + sin(orbitYaw) * cp * orbitDistance
      // 7.82 C3: el ojo nunca bajo el terreno + 0.5 m (antes el pitch
      // -1.15 lo metía ~11 m bajo el terreno y la vista se iba al suelo).
      // Sin dato de terreno (NaN) no se aplica el tope.
      try {
        val egx = (eyeX + 128.0).toInt().coerceIn(0, 255)
        val egy = (-eyeZ + 128.0).toInt().coerceIn(0, 255)
        val th = TerrainMesh.heightAtFilled(egx, egy, targetY.toFloat())
        eyeTerrainH = th
        if (th.isFinite()) eyeY = maxOf(eyeY, th.toDouble() + 0.5)
      } catch(_: Throwable) {}
      // 7.84: guardar el ojo REAL (tras el tope de terreno) para GFX-DIAG.
      try { lastEyeX = eyeX; lastEyeY = eyeY; lastEyeZ = eyeZ } catch(_: Throwable) {}
      Matrix.setLookAtM(camera, 0, eyeX.toFloat(), eyeY.toFloat(), eyeZ.toFloat(), targetX.toFloat(), targetY.toFloat(), targetZ.toFloat(), 0f, 1f, 0f)
      val slEx = eyeX + 128.0
      val slEy = -eyeZ + 128.0
      val slEz = eyeY
      val slTx = targetX + 128.0
      val slTy = -targetZ + 128.0
      val slTz = targetY
      var cax = slTx - slEx
      var cay = slTy - slEy
      var caz = slTz - slEz
      var cal = Math.sqrt(cax * cax + cay * cay + caz * caz)
      if (cal < 1e-6) cal = 1.0
      cax /= cal
      cay /= cal
      caz /= cal
      var crx = cay
      var cry = -cax
      var crz = 0.0
      var crl = Math.sqrt(crx * crx + cry * cry)
      if (crl < 1e-6) crx = 1.0
      if (crl < 1e-6) cry = 0.0
      if (crl < 1e-6) crl = 1.0
      crx /= crl
      cry /= crl
      val cux = cry * caz - crz * cay
      val cuy = crz * cax - crx * caz
      val cuz = crx * cay - cry * cax
      try {
        AgentLoop.camVec = floatArrayOf(
          slEx.toFloat(), slEy.toFloat(), slEz.toFloat(),
          cax.toFloat(), cay.toFloat(), caz.toFloat(),
          (-crx).toFloat(), (-cry).toFloat(), (-crz).toFloat(),
          cux.toFloat(), cuy.toFloat(), cuz.toFloat()
        )
        // Orbit yaw is the angle of the CAMERA POSITION around the avatar.
        // Movement forward must follow the CAMERA VIEW direction: with the
        // SL view axis AtAxis.xy = (-cos o, +sin o), the yaw that matches it
        // is PI - orbitYaw (orbitYaw + PI flips the Y sign and the avatar
        // would walk toward the camera instead of away from it).
        // 7.84: cameraYaw normalizado a (-PI,PI] (orbitYaw ya se envuelve
        // en onTouch, pero el follow lo acumula: el diagnóstico camYaw=962
        // era yaw sin normalizar; el yaw real que se envía es el mismo,
        // solo el diagnóstico se veía mal).
        AgentLoop.cameraYaw = Math.atan2(Math.sin(Math.PI - orbitYaw), Math.cos(Math.PI - orbitYaw)).toFloat()
      } catch(_: Throwable) {}
      Matrix.multiplyMM(vp, 0, projection, 0, camera, 0)
      // 7.85: planos del frustum del frame para el culling por esfera.
      extractFrustumPlanes()
      drawCount = 0
      PrimShapes.budget = 1000
      texturedObjects = 0
      meshReferences = 0
      meshObjects = 0
      // 7.83 C17: el terreno es opaco; fijar el estado antes de dibujarlo
      // (las pasadas lo cambian y lo restauran, pero el primer frame no).
      GLES20.glDisable(GLES20.GL_BLEND)
      GLES20.glDepthMask(true)
      updateTerrain()
      drawTerrain()
      if (DRAW_WATER_SURFACE) drawWater()
      // 7.79: el avatar propio ya se identificó arriba (para el objetivo
      // de cámara); TODOS los avatares se dibujan en el bucle de objetos
      // (antes solo se dibujaba el más cercano y los demás desaparecían).
      val n = objects.size.coerceAtMost(WorldRenderConfig.OBJECT_PUBLISH_BUDGET)
      // Keep rendering bounded by the same progressive interest distance sent to
      // the simulator. This prevents the mobile GPU from processing distant work
      // that is not supposed to be fully streamed yet.
      val renderRadius = minOf(WorldRenderConfig.VISUAL_RADIUS_METERS, WorldRenderConfig.serverFarMeters.toDouble())
      val renderRadius2 = renderRadius * renderRadius
      // 7.84 FPS: el mapa de objetos se reutiliza entre frames (antes un
      // HashMap nuevo por frame).
      objMapReuse.clear()
      for(o in objects) objMapReuse[o.id]=o
      visibleMeshIdsReuse.clear()
      for(i in 0 until n){
        val o=objects[i]
        // 7.84 FPS: sin Pose para objetos sin padre (la inmensa mayoría).
        val pose=if (o.parentId > 0L) poseOf(o,objMapReuse) else null
        val x=(pose?.x ?: o.x)-128.0
        val z=-((pose?.y ?: o.y)-128.0)
        val dx=x-eyeX
        val dz=z-eyeZ
        if(o.tipo!=47&&o.meshId.isNotEmpty()&&dx*dx+dz*dz<=renderRadius2) {
          visibleMeshIdsReuse.add(o.meshId)
        }
      }
      MeshAssets.updateVisibleMeshes(visibleMeshIdsReuse)
      frPub = n
      frCull = 0
      frFrustum = 0
      frMerged = 0
      frMesh = 0
      frShaped = 0
      frShapedTry = 0
      frTex = 0
      frBeige = 0
      frAvatar = 0
      frInvisible = 0
      frPendingMesh = 0
      var sMeshIds = ""
      var sShapedIds = ""
      var sTexIds = ""
      var sBeigeIds = ""
      // 7.83 C16/C17: las caras se encolan en la pasada opaca o en la
      // pasada alfa; el snapshot de texturas dibujadas se publica tras
      // completar ambas pasadas.
      // 7.83 C16/C17: las caras se encolan en la pasada opaca o en la
      // pasada alfa; el snapshot de texturas dibujadas se publica tras
      // completar ambas pasadas.
      // 7.84 FPS: FramePass y pool de DrawItem reutilizados (antes un
      // FramePass nuevo y ~4000 DrawItem nuevos por frame).
      // 7.85: reset de la caché de estado GL (terreno/agua ya tocaron
      // los uniforms; la primera cara del frame lo sube todo).
      resetDrawState()
      framePass.reset()
      drawItemCursor = 0
      val pass = framePass
      for (i in 0 until n) {
        val o = objects[i]
        // 7.84 FPS: sin Pose para objetos sin padre (la inmensa mayoría):
        // los campos del registro son la pose.
        val pose = if (o.parentId > 0L) poseOf(o, objMapReuse) else null
        val x = (pose?.x ?: o.x) - 128.0
        val y = pose?.z ?: o.z
        val z = -((pose?.y ?: o.y) - 128.0)
        val pqx = pose?.qx ?: o.rotX
        val pqy = pose?.qy ?: o.rotY
        val pqz = pose?.qz ?: o.rotZ
        val pqw = pose?.qw ?: o.rotW
        val sx = o.sx.coerceIn(0.05f, 64f); val sy = o.sy.coerceIn(0.05f, 64f); val sz = o.sz.coerceIn(0.05f, 64f)
        val isAvatar = o.tipo == 47
        val dx=x-eyeX; val dz=z-eyeZ
        if (dx*dx+dz*dz > renderRadius2) { try { frCull++ } catch(_: Throwable) {}; continue }
        // 7.85: frustum culling por esfera (posición mundo + semidiagonal
        // de escala; conservador ante rotación). Antes solo había descarte
        // por distancia 2D y todo lo que estaba detrás de la cámara se
        // encolaba y se dibujaba igual. El avatar se mide desde los pies:
        // su malla sube 1.87 m, así que el centro sube 0.9 m y el radio
        // mínimo es 1.1 m (un avatar en el borde del frustum no se corta).
        val diagR = 0.5 * kotlin.math.sqrt((sx * sx + sy * sy + sz * sz).toDouble())
        val cullCy = if (isAvatar) y + 0.9 else y
        val cullR = if (isAvatar) maxOf(diagR, 1.1) else diagR
        if (!sphereInFrustum(x, cullCy, z, cullR)) { frFrustum++; continue }
        // 7.84 FPS: el tinte son 4 floats, no un FloatArray por objeto.
        val cr: Float; val cg: Float; val cb: Float; val ca: Float
        when {
          isAvatar -> { cr = 0.12f; cg = 0.74f; cb = 0.86f; ca = 1f }
          o.tex.isNotEmpty() -> { cr = o.texR; cg = o.texG; cb = o.texB; ca = o.texA }
          o.tipo == 9 -> { cr = 0.72f; cg = 0.66f; cb = 0.52f; ca = 1f }
          o.mat == 3 -> { cr = 0.55f; cg = 0.35f; cb = 0.20f; ca = 1f }
          o.mat == 1 -> { cr = 0.57f; cg = 0.62f; cb = 0.66f; ca = 1f }
          else -> { cr = 0.66f; cg = 0.63f; cb = 0.58f; ca = 1f }
        }
        val isSphere = isAvatar || (o.pathCurve == 0x20 || o.pathCurve == 0x21) && (o.profileCurve and 0x0f) == 0
        val isCylinder = !isSphere && o.pathCurve == 0x10 && (o.profileCurve and 0x0f) == 0
        val mesh = if (isSphere) sphere else if (isCylinder) cylinder else cube
        val vertexCount = if (isSphere) SPHERE_VERTS else if (isCylinder) CYLINDER_VERTS else CUBE_VERTS
        val meshGeometry = if (!isAvatar && o.meshId.isNotEmpty()) MeshAssets.mesh(o.meshId) else null
        // 7.84 C1(a): no llamar a obtain() si el objeto es de malla (la
        // rama shaped exige meshId vacío: el resultado se descartaba y
        // obtain() reintentaba build() cada frame).
        val shaped = if (!isAvatar && o.hasShape && o.meshId.isEmpty()) PrimShapes.obtain(PrimShapes.quantize(o.pathCurve, o.profileCurve, o.shPb, o.shPe, o.shPsx, o.shPsy, o.shShx, o.shShy, o.shTw, o.shTwb, o.shRo, o.shTpx, o.shTpy, o.shRev, o.shSk, o.shQb, o.shQe, o.shQh)) else null
        if (!isAvatar && o.meshId.isNotEmpty()) meshReferences++
        try { if (!isAvatar && o.hasShape) frShapedTry++ } catch(_: Throwable) {}
        // 7.84 FPS: texHit una sola vez por objeto (antes hasta 3).
        val texH = if (!isAvatar) texHit(o) else false
        // 7.84 C2: malla pedida pero sin geometría todavía.
        try { if (!isAvatar && o.meshId.isNotEmpty() && meshGeometry == null) frPendingMesh++ } catch(_: Throwable) {}
        if (isAvatar) frAvatar++
        else if (meshGeometry != null) frMesh++
        else if (shaped != null) frShaped++
        else if (texH) frTex++ else frBeige++
        try { if (!isAvatar && meshGeometry != null && frMesh <= 3) sMeshIds = sid(sMeshIds, o) } catch(_: Throwable) {}
        try { if (!isAvatar && meshGeometry == null && shaped != null && frShaped <= 3) sShapedIds = sid(sShapedIds, o) } catch(_: Throwable) {}
        try { if (!isAvatar && meshGeometry == null && shaped == null && texH && frTex <= 3) sTexIds = sid(sTexIds, o) } catch(_: Throwable) {}
        try { if (!isAvatar && meshGeometry == null && shaped == null && !texH && frBeige <= 3) sBeigeIds = sid(sBeigeIds, o) } catch(_: Throwable) {}
        if (meshGeometry != null) {
          meshObjects++
          for ((faceIndex, face) in meshGeometry.faces.withIndex()) {
            if (face == null) continue
            val tf = o.texFaces.getOrNull(faceIndex) ?: o.texFaces.firstOrNull()
            val tex = tf?.uuid?.takeUnless { it == NULL_TEXTURE_UUID } ?: o.tex
            enqueueItem(pass, eyeX, eyeY, eyeZ, face.vertices, face.vertexCount, x, y, z, sx, sy, sz, o.yaw, tf?.r ?: cr, tf?.g ?: cg, tf?.b ?: cb, tf?.a ?: ca, tex,
              tf?.scaleS ?: o.texScaleS, tf?.scaleT ?: o.texScaleT,
              tf?.offsetS ?: o.texOffsetS, tf?.offsetT ?: o.texOffsetT, tf?.rotation ?: o.texRotation,
              tf?.texGen ?: 0, 0, pqx, pqy, pqz, pqw, KIND_OBJECT)
          }
        } else if (o.meshId.isEmpty() && shaped != null) {
          val face0 = o.texFaces.firstOrNull()
          if (shaped.faceRanges.isEmpty()) {
            val tex0 = face0?.uuid?.takeUnless { it == NULL_TEXTURE_UUID } ?: o.tex
            enqueueItem(pass, eyeX, eyeY, eyeZ, shaped.buf, shaped.count, x, y, z, sx, sy, sz, o.yaw, face0?.r ?: cr, face0?.g ?: cg, face0?.b ?: cb, face0?.a ?: ca, tex0,
              face0?.scaleS ?: o.texScaleS, face0?.scaleT ?: o.texScaleT,
              face0?.offsetS ?: o.texOffsetS, face0?.offsetT ?: o.texOffsetT,
              face0?.rotation ?: o.texRotation, face0?.texGen ?: 0, 0, pqx, pqy, pqz, pqw, KIND_OBJECT)
          } else {
            // 7.85: fusionar rangos de cara adyacentes con el mismo estado
            // de dibujo (textura, tinte, UV, texGen) en un solo draw: una
            // caja con una textura pasa de 6 draws a 1. Los rangos son
            // contiguos y en orden (PrimShapes.soupToMesh), así que
            // fusionar es ampliar [first, first+count). frMerged cuenta
            // los draws ahorrados.
            var runTex = ""; var runR = 0f; var runG = 0f; var runB = 0f; var runA = 0f
            var runSS = 1f; var runST = 1f; var runOS = 0f; var runOT = 0f; var runRot = 0f; var runTg = 0
            var runFirst = 0; var runCount = 0; var runRanges = 0; var runActive = false
            for (range in shaped.faceRanges) {
              val tf = o.texFaces.getOrNull(range.primFace) ?: face0
              val tex = tf?.uuid?.takeUnless { it == NULL_TEXTURE_UUID } ?: o.tex
              val rr = tf?.r ?: cr; val rg = tf?.g ?: cg; val rb = tf?.b ?: cb; val ra = tf?.a ?: ca
              val rss = tf?.scaleS ?: o.texScaleS; val rst = tf?.scaleT ?: o.texScaleT
              val ros = tf?.offsetS ?: o.texOffsetS; val roT = tf?.offsetT ?: o.texOffsetT
              val rrot = tf?.rotation ?: o.texRotation; val rtg = tf?.texGen ?: 0
              val same = runActive && tex == runTex && rr == runR && rg == runG && rb == runB && ra == runA &&
                rss == runSS && rst == runST && ros == runOS && roT == runOT && rrot == runRot && rtg == runTg &&
                range.firstVertex == runFirst + runCount
              if (same) {
                runCount += range.vertexCount; runRanges++
              } else {
                if (runActive) {
                  enqueueItem(pass, eyeX, eyeY, eyeZ, shaped.buf, runCount, x, y, z, sx, sy, sz, o.yaw, runR, runG, runB, runA, runTex,
                    runSS, runST, runOS, runOT, runRot, runTg, runFirst, pqx, pqy, pqz, pqw, KIND_OBJECT)
                  if (runRanges > 1) frMerged += runRanges - 1
                }
                runTex = tex; runR = rr; runG = rg; runB = rb; runA = ra
                runSS = rss; runST = rst; runOS = ros; runOT = roT; runRot = rrot; runTg = rtg
                runFirst = range.firstVertex; runCount = range.vertexCount; runRanges = 1; runActive = true
              }
            }
            if (runActive) {
              enqueueItem(pass, eyeX, eyeY, eyeZ, shaped.buf, runCount, x, y, z, sx, sy, sz, o.yaw, runR, runG, runB, runA, runTex,
                runSS, runST, runOS, runOT, runRot, runTg, runFirst, pqx, pqy, pqz, pqw, KIND_OBJECT)
              if (runRanges > 1) frMerged += runRanges - 1
            }
          }
        } else if (isAvatar) {
          // 7.79: dibujar TODOS los avatares con su malla .llm real (antes
          // solo se dibujaba el más cercano y los demás desaparecían al
          // segundo). Nunca una esfera/cápsula sustituta.
          drawRealAvatar(o, o.id == ownAvatarRec?.id, pass, eyeX, eyeY, eyeZ)
        } else {
          // Never fabricate a cube for a real-world object. Until its primitive
          // shape or mesh LOD is decoded, keep it pending/invisible. This avoids
          // the misleading “all cubes” scene and lets the world converge to the
          // actual Second Life geometry as assets arrive.
          // 7.84 C2: contar los invisibles (antes el `continue` no dejaba
          // marca y no se sabía cuántos objetos no se dibujaban).
          try { frInvisible++ } catch(_: Throwable) {}
          continue
        }
      }
      // 7.85: la pasada opaca se ordena por textura (el orden no afecta
      // al resultado con depth-test/write): los binds de textura se
      // agrupan y la caché de estado de drawMesh los salta.
      pass.opaque.sortWith(opaqueComparator)
      // 7.83 C17: dos pasadas. Opaca primero (blend off, depth-write);
      // alfa después, de lejos a cerca (blend on, sin depth-write).
      // El estado se fija una vez por pasada, no por cada drawMesh.
      try {
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDepthMask(true)
        for (item in pass.opaque) drawMesh(item)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDepthMask(false)
        // 7.84 FPS: comparador estático (antes uno nuevo por frame).
        pass.alpha.sortWith(alphaComparator)
        for (item in pass.alpha) drawMesh(item)
      } finally {
        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_BLEND)
      }
      lastPassOpaque = pass.opaque.size
      lastPassAlpha = pass.alpha.size
      lastAlphaTint = pass.alphaTint
      lastAlphaTex = pass.alphaTex
      lastAlphaUnknown = pass.alphaUnknown
      // 7.83 C16: el snapshot de texturas dibujadas se publica solo tras
      // completar ambas pasadas; si el frame lanzó excepción, no se
      // publica un snapshot parcial.
      try {
        lastDrawnTexIds = pass.drawnTex.take(WorldRenderConfig.TEXTURE_IDS_WINDOW)
        lastDrawnTexAtMs = SystemClock.elapsedRealtime()
        lastDrawnTexSeq++
        lastDrawnTexCount = pass.drawnTex.size
      } catch(_: Throwable) {}
      // 7.83: estado del avatar propio en este frame.
      ownAvatarFrameState = when {
        ownAvatarRec == null -> "oculto"
        !pass.ownSeen -> "oculto"
        !pass.ownDrawn -> "sin-buffers"
        else -> "visible"
      }
      try { frMuMesh = if (sMeshIds.isEmpty()) "-" else sMeshIds } catch(_: Throwable) {}
      try { frMuShaped = if (sShapedIds.isEmpty()) "-" else sShapedIds } catch(_: Throwable) {}
      try { frMuTex = if (sTexIds.isEmpty()) "-" else sTexIds } catch(_: Throwable) {}
      try { frMuBeige = if (sBeigeIds.isEmpty()) "-" else sBeigeIds } catch(_: Throwable) {}
      val nowFr = SystemClock.elapsedRealtime()
      try { if (nowFr - lastFrDiff >= 5000L) { lastFrDiff = nowFr; updateFrDiff(objects) } } catch(_: Throwable) {}
      sceneObjects = n
      fpsFrames++
      val now = SystemClock.elapsedRealtime()
      if (fpsT0 == 0L) fpsT0 = now
      if (now - fpsT0 >= 3000L) { fps = (fpsFrames * 1000L / (now - fpsT0).coerceAtLeast(1L)).toInt(); fpsFrames = 0; fpsT0 = now }
      lastFrame = now
      if (firstFrameLatencyMs < 0L) {
        firstFrameLatencyMs = (now - openStartedAt).coerceAtLeast(0L)
        lastFase = "GLES-ok"
      }
      if (now - lastStats >= 5000L) { lastStats = now; try { onStats?.invoke(gfxLine()) } catch (_: Throwable) {} }
    } catch (e: Throwable) {
      initError = "frame " + e.javaClass.simpleName + ":" + (e.message ?: "")
      lastFase = "frame-error"
    }
  }
  private var lastStats = 0L

  // 7.83 C17: transparent ya viene decidido por enqueueItem (alfa REAL
  // de la textura + alfa del tinte). drawMesh ya no decide por tinte ni
  // cambia el estado de blend/depth: lo fijan las pasadas una vez cada
  // una (drawWater, fuera de las pasadas, fija su propio estado antes).
  private fun drawMesh(buffer: FloatBuffer?, vertexCount: Int, x: Double, y: Double, z: Double, sx: Float, sy: Float, sz: Float, yaw: Float, color: FloatArray,
                       textureUuid: String = "", scaleS: Float = 1f, scaleT: Float = 1f, offsetS: Float = 0f, offsetT: Float = 0f, rotation: Float = 0f, texGen: Int = 0, firstVertex: Int = 0, qx: Float = 0f, qy: Float = 0f, qz: Float = 0f, qw: Float = 1f, transparent: Boolean = false) {
    val b = buffer ?: return
    // 7.85: la matriz modelo/MVP solo se recalcula y se sube si cambió
    // respecto al draw anterior (las caras de un mismo objeto la
    // comparten: mismo x/y/z, escala, cuaternión y yaw).
    val modelSame = stValid && stX == x && stY == y && stZ == z && stSx == sx && stSy == sy && stSz == sz &&
      stQx == qx && stQy == qy && stQz == qz && stQw == qw && stYaw == yaw
    if (!modelSame) {
      Matrix.setIdentityM(model, 0)
      Matrix.translateM(model, 0, x.toFloat(), y.toFloat(), z.toFloat())
      val qrx=qx; val qry=qz; val qrz=-qy
      val qlen=kotlin.math.sqrt(qrx*qrx+qry*qry+qrz*qrz+qw*qw).coerceAtLeast(1e-6f)
      val nqx=qrx/qlen; val nqy=qry/qlen; val nqz=qrz/qlen; val nqw=qw/qlen
      val half=Math.acos(nqw.toDouble().coerceIn(-1.0,1.0))
      val sh=Math.sin(half)
      if(sh>1e-5) Matrix.rotateM(model,0,Math.toDegrees(half*2.0).toFloat(),nqx,nqy,nqz)
      else Matrix.rotateM(model,0,Math.toDegrees(yaw.toDouble()).toFloat(),0f,1f,0f)
      // Prim scale is stored in Second Life coordinates X/Y/Z. The renderer
      // uses X/Z/-Y, so its scale order is X, Z, Y.
      Matrix.scaleM(model, 0, sx, sz, sy)
      Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
      GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0)
      stX = x; stY = y; stZ = z; stSx = sx; stSy = sy; stSz = sz
      stQx = qx; stQy = qy; stQz = qz; stQw = qw; stYaw = yaw
    }
    val texId = if (textureUuid.isNotEmpty()) textureFor(textureUuid) else 0
    // A missing streaming texture must not turn a valid object into black.
    // Keep the real TextureEntry tint whenever the texture actually uploaded;
    // otherwise use white so the geometry remains visible until the asset arrives.
    // 7.84 FPS: el blanco también usa un scratch reutilizable (antes un
    // floatArrayOf por drawMesh con textura faltante).
    val effectiveColor = if (textureUuid.isNotEmpty() && texId == 0) {
      // 7.83 C17: placeholder blanco con el alfa del tinte cuando falta
      // la textura (antes forzaba alfa 1 y una cara transparente se veía
      // blanca opaca). El tinte opaco sigue dando blanco opaco.
      scratchWhite[0] = 1f; scratchWhite[1] = 1f; scratchWhite[2] = 1f
      scratchWhite[3] = if (transparent) color[3] else 1f
      scratchWhite
    } else {
      color
    }
    // 7.85: el resto de uniforms solo se sube si cambió respecto al draw
    // anterior (mismo objeto/cara: tinte, UV y texGen se repiten).
    if (!stValid || stR != effectiveColor[0] || stG != effectiveColor[1] || stB != effectiveColor[2] || stA != effectiveColor[3]) {
      GLES20.glUniform4fv(colorLoc, 1, effectiveColor, 0)
      stR = effectiveColor[0]; stG = effectiveColor[1]; stB = effectiveColor[2]; stA = effectiveColor[3]
    }
    if (!stValid || stTerrainMode != 0) { GLES20.glUniform1i(terrainModeLoc, 0); stTerrainMode = 0 }
    if (!stValid || stScaleS != scaleS || stScaleT != scaleT || stOffsetS != offsetS || stOffsetT != offsetT) {
      GLES20.glUniform4f(uvTransformLoc, scaleS, scaleT, offsetS, offsetT)
      stScaleS = scaleS; stScaleT = scaleT; stOffsetS = offsetS; stOffsetT = offsetT
    }
    if (!stValid || stRotation != rotation) { GLES20.glUniform1f(uvRotationLoc, rotation); stRotation = rotation }
    if (!stValid || stTexGen != texGen) { GLES20.glUniform1i(texGenLoc, texGen); stTexGen = texGen }
    if (!stValid || stObjSx != sx || stObjSy != sy || stObjSz != sz) {
      GLES20.glUniform3f(objectScaleLoc, sx, sy, sz)
      stObjSx = sx; stObjSy = sy; stObjSz = sz
    }
    if (texId != 0) texturedObjects++
    val useTex = if (texId != 0) 1 else 0
    if (!stValid || stUseTex != useTex || stTexId != texId) {
      GLES20.glUniform1i(useTextureLoc, useTex)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
      stUseTex = useTex; stTexId = texId
    }
    stValid = true
    // 7.83 C17: sin cambios de blend/depth por dibujo; el estado lo fija
    // la pasada (opaca: blend off + depth-write; alfa: blend on, sin
    // depth-write). El shader ya emite base.a (textura x uColor).
    // 7.85: con VBO los punteros son offsets (0/12/24) sobre el buffer
    // subido una vez; sin VBO (fallo de subida) se usa el camino viejo
    // de arrays del lado del cliente. Tras el draw con VBO se desbindea
    // ARRAY_BUFFER para que el terreno (arrays del cliente) no lea
    // offsets como punteros en el siguiente frame.
    val vbo = vboFor(b)
    if (vbo != 0) {
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
      GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, STRIDE, 0)
      GLES20.glVertexAttribPointer(normalLoc, 3, GLES20.GL_FLOAT, false, STRIDE, 12)
      GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, STRIDE, 24)
      GLES20.glEnableVertexAttribArray(posLoc); GLES20.glEnableVertexAttribArray(normalLoc); GLES20.glEnableVertexAttribArray(uvLoc)
      GLES20.glDrawArrays(GLES20.GL_TRIANGLES, firstVertex, vertexCount)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    } else {
      b.position(0)
      GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
      b.position(3)
      GLES20.glVertexAttribPointer(normalLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
      b.position(6)
      GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, STRIDE, b)
      GLES20.glEnableVertexAttribArray(posLoc); GLES20.glEnableVertexAttribArray(normalLoc); GLES20.glEnableVertexAttribArray(uvLoc)
      GLES20.glDrawArrays(GLES20.GL_TRIANGLES, firstVertex, vertexCount)
    }
    drawCount++
  }
  private fun drawMesh(item: DrawItem) {
    // 7.85 animación: desviar al path skinned (guarda MAX_BONES: no
    // subir más matrices que el uniform uBones[32]).
    val bones = item.bones
    if (item.skin != null && bones != null && skinProgram != 0 &&
        bones.size / 16 <= AvatarSkinning.MAX_BONES) {
      drawSkinnedMesh(item)
      return
    }
    // 7.84 FPS: el color va en el scratch reutilizable (el DrawItem ya
    // no lleva FloatArray).
    scratchColor[0] = item.r; scratchColor[1] = item.g; scratchColor[2] = item.b; scratchColor[3] = item.a
    drawMesh(item.buffer, item.vertexCount, item.x, item.y, item.z, item.sx, item.sy, item.sz, item.yaw, scratchColor,
      item.textureUuid, item.scaleS, item.scaleT, item.offsetS, item.offsetT, item.rotation, item.texGen,
      item.firstVertex, item.qx, item.qy, item.qz, item.qw, item.transparent)
  }
  // 7.85 animación: dibujo skinned (mismo fragment shader, programa skinned).
  // Espejo de drawMesh(buffer,…) con el programa skinned; restaura `program`
  // al final porque el frame usa el programa por defecto. Los atributos usan
  // arrays del cliente: se desbindea ARRAY_BUFFER antes (el path rígido usa
  // VBOs y un buffer bindeado haría que los punteros se leyeran como offsets).
  private fun drawSkinnedMesh(item: DrawItem) {
    val b = item.buffer ?: return
    val skin = item.skin ?: return
    val bones = item.bones ?: return
    Matrix.setIdentityM(model, 0)
    Matrix.translateM(model, 0, item.x.toFloat(), item.y.toFloat(), item.z.toFloat())
    val qrx=item.qx; val qry=item.qz; val qrz=-item.qy
    val qlen=kotlin.math.sqrt(qrx*qrx+qry*qry+qrz*qrz+item.qw*item.qw).coerceAtLeast(1e-6f)
    val nqx=qrx/qlen; val nqy=qry/qlen; val nqz=qrz/qlen; val nqw=item.qw/qlen
    val half=Math.acos(nqw.toDouble().coerceIn(-1.0,1.0))
    val sh=Math.sin(half)
    if(sh>1e-5) Matrix.rotateM(model,0,Math.toDegrees(half*2.0).toFloat(),nqx,nqy,nqz)
    else Matrix.rotateM(model,0,Math.toDegrees(item.yaw.toDouble()).toFloat(),0f,1f,0f)
    Matrix.scaleM(model, 0, item.sx, item.sz, item.sy)
    Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
    GLES20.glUseProgram(skinProgram)
    GLES20.glUniformMatrix4fv(skinMvpLoc, 1, false, mvp, 0)
    scratchColor[0] = item.r; scratchColor[1] = item.g; scratchColor[2] = item.b; scratchColor[3] = item.a
    val texId = if (item.textureUuid.isNotEmpty()) textureFor(item.textureUuid) else 0
    val effectiveColor = if (item.textureUuid.isNotEmpty() && texId == 0) {
      scratchWhite[0] = 1f; scratchWhite[1] = 1f; scratchWhite[2] = 1f
      scratchWhite[3] = if (item.transparent) item.a else 1f
      scratchWhite
    } else scratchColor
    GLES20.glUniform4fv(skinColorLoc, 1, effectiveColor, 0)
    GLES20.glUniform1i(skinTerrainModeLoc, 0)
    GLES20.glUniform4f(skinUvTransformLoc, item.scaleS, item.scaleT, item.offsetS, item.offsetT)
    GLES20.glUniform1f(skinUvRotationLoc, item.rotation)
    GLES20.glUniform1i(skinTexGenLoc, item.texGen)
    GLES20.glUniform3f(skinObjectScaleLoc, item.sx, item.sy, item.sz)
    if (texId != 0) texturedObjects++
    GLES20.glUniform1i(skinUseTextureLoc, if (texId != 0) 1 else 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
    GLES20.glUniform1i(skinSamplerLoc, 0)
    GLES20.glUniformMatrix4fv(skinBonesLoc, bones.size / 16, false, bones, 0)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    b.position(0)
    GLES20.glVertexAttribPointer(skinPosLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
    b.position(3)
    GLES20.glVertexAttribPointer(skinNormalLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
    b.position(6)
    GLES20.glVertexAttribPointer(skinUvLoc, 2, GLES20.GL_FLOAT, false, STRIDE, b)
    skin.indices.position(0)
    GLES20.glVertexAttribPointer(skinBoneIdxLoc, 2, GLES20.GL_FLOAT, false, 0, skin.indices)
    skin.weights.position(0)
    GLES20.glVertexAttribPointer(skinBoneWgtLoc, 2, GLES20.GL_FLOAT, false, 0, skin.weights)
    GLES20.glEnableVertexAttribArray(skinPosLoc); GLES20.glEnableVertexAttribArray(skinNormalLoc); GLES20.glEnableVertexAttribArray(skinUvLoc)
    GLES20.glEnableVertexAttribArray(skinBoneIdxLoc); GLES20.glEnableVertexAttribArray(skinBoneWgtLoc)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLES, item.firstVertex, item.vertexCount)
    drawCount++
    GLES20.glDisableVertexAttribArray(skinBoneIdxLoc); GLES20.glDisableVertexAttribArray(skinBoneWgtLoc)
    GLES20.glUseProgram(program)
  }
  // 7.85: VBO por buffer de geometría (subida una sola vez). Solo hilo
  // GL. Si el buffer ya tiene VBO se reutiliza; si la clave de
  // identidad colisiona con otro buffer, se borra el VBO viejo. Tope
  // de 1024 entradas con desalojo del más antiguo (los buffers de
  // MeshAssets/PrimShapes se evictan y recrean; el VBO huérfano se
  // purga aquí, no crece sin límite). Los buffers no se mutan tras
  // crearse (PrimShapes/MeshAssets/avatar los construyen una vez), así
  // que subir una vez es válido.
  private fun vboFor(b: FloatBuffer): Int {
    // 7.85.1: VBOs apagados (ver SKIN_PROGRAM_ENABLED): el draw usa el
    // camino 7.84 de arrays del cliente.
    if (!VBO_ENABLED) return 0
    if (program == 0) return 0
    val key = System.identityHashCode(b)
    val hit = vboCache[key]
    if (hit != null) {
      if (hit.buf === b) return hit.id
      try { GLES20.glDeleteBuffers(1, intArrayOf(hit.id), 0) } catch (_: Throwable) {}
    }
    val names = IntArray(1)
    GLES20.glGenBuffers(1, names, 0)
    val id = names[0]
    if (id == 0) return 0
    val dup = b.duplicate()
    dup.position(0)
    dup.limit(dup.capacity())
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, id)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, dup.capacity() * 4, dup, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    while (vboCache.size >= VBO_CACHE_MAX) {
      val eldest = vboCache.entries.firstOrNull() ?: break
      vboCache.remove(eldest.key)
      try { GLES20.glDeleteBuffers(1, intArrayOf(eldest.value.id), 0) } catch (_: Throwable) {}
    }
    vboCache[key] = VboEntry(b, id)
    vboCount = vboCache.size
    vboUploads++
    return id
  }
  // 7.85: extraer los 6 planos del frustum de la VP del frame (matriz
  // column-major de android.opengl.Matrix: la fila i es
  // (vp[i], vp[4+i], vp[8+i], vp[12+i])). Planos normalizados; un
  // punto está dentro si a*x+b*y+c*z+d >= 0.
  private fun extractFrustumPlanes() {
    val m = vp
    val r0x = m[0]; val r0y = m[4]; val r0z = m[8]; val r0w = m[12]
    val r1x = m[1]; val r1y = m[5]; val r1z = m[9]; val r1w = m[13]
    val r2x = m[2]; val r2y = m[6]; val r2z = m[10]; val r2w = m[14]
    val r3x = m[3]; val r3y = m[7]; val r3z = m[11]; val r3w = m[15]
    fun setPlane(pi: Int, a: Float, b: Float, c: Float, d: Float) {
      val l = kotlin.math.sqrt(a * a + b * b + c * c).coerceAtLeast(1e-6f)
      frustumPlanes[pi * 4] = a / l; frustumPlanes[pi * 4 + 1] = b / l
      frustumPlanes[pi * 4 + 2] = c / l; frustumPlanes[pi * 4 + 3] = d / l
    }
    setPlane(0, r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w) // izquierda
    setPlane(1, r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w) // derecha
    setPlane(2, r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w) // abajo
    setPlane(3, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w) // arriba
    setPlane(4, r3x + r2x, r3y + r2y, r3z + r2z, r3w + r2w) // cerca
    setPlane(5, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w) // lejos
    frustumValid = true
  }
  // 7.85: esfera (centro mundo + radio) dentro del frustum. El radio
  // es la semidiagonal de la escala: conservador ante rotación (la
  // esfera no depende de ella). Sin frustum válido, no descarta nada.
  private fun sphereInFrustum(cx: Double, cy: Double, cz: Double, r: Double): Boolean {
    if (!frustumValid) return true
    var i = 0
    while (i < 6) {
      val d = frustumPlanes[i * 4] * cx + frustumPlanes[i * 4 + 1] * cy + frustumPlanes[i * 4 + 2] * cz + frustumPlanes[i * 4 + 3]
      if (d < -r) return false
      i++
    }
    return true
  }
  // 7.85: invalidar la caché de estado GL (sin tocar GL: se usa al
  // recrear la superficie, donde no hay programa en uso).
  private fun invalidateDrawState() {
    stValid = false
    stTexId = -1; stUseTex = -1; stTexGen = -1; stTerrainMode = -1
  }
  // 7.85: reset de la caché de estado al inicio del bucle de objetos
  // (tras terreno/agua, que tocan los uniforms). El sampler de objetos
  // es siempre la unidad 0: se fija una vez por frame.
  private fun resetDrawState() {
    invalidateDrawState()
    GLES20.glUniform1i(samplerLoc, 0)
  }
  private fun textureFor(uuid: String): Int {
    val key = uuid.lowercase()
    glTextures[key]?.let { return it.id }
    // Take a stable CPU-side copy before uploading. ImageAssets may evict/recycle
    // its LRU bitmap on another thread while the GL thread is uploading.
    // 7.83 C17: la copia viene con su AlphaKind, en la misma lectura
    // sincronizada, para que la textura GL guarde el metadato.
    val (bitmap, kind) = ImageAssets.bitmapCopyWithKind(key) ?: return 0
    val names = IntArray(1)
    GLES20.glGenTextures(1, names, 0)
    val id = names[0]
    if (id == 0) return 0
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
    val pot = fun(v: Int): Boolean = v > 0 && (v and (v - 1)) == 0
    val isPot = pot(bitmap.width) && pot(bitmap.height)
    try {
      // Clear a stale GL error first; otherwise an unrelated previous draw call
      // can make a perfectly valid texture upload look like a failure.
      while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { }
      GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
      GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      if (isPot) {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
      } else {
        // GLES2 does not guarantee REPEAT+mipmap for NPOT textures.
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
      }
      val err = GLES20.glGetError()
      if (err != GLES20.GL_NO_ERROR) {
        // 7.83: contar el fallo y guardar el código: un bitmap que falla
        // al subir se veía como beige, indistinguible de "aún no descargada".
        glUploadFail++
        lastGlErr = "0x" + err.toString(16).uppercase()
        GLES20.glDeleteTextures(1, intArrayOf(id), 0)
        try { bitmap.recycle() } catch(_: Throwable) {}
        return 0
      }
    } catch (_: Throwable) {
      glUploadFail++
      try { GLES20.glDeleteTextures(1, intArrayOf(id), 0) } catch(_: Throwable) {}
      try { bitmap.recycle() } catch(_: Throwable) {}
      return 0
    }
    if (!isPot) npotCount++
    try { bitmap.recycle() } catch(_: Throwable) {}
    glTextures[key] = GlTexture(id, kind)
    // 7.82 C12: tope de texturas GL 256 (era 192), a juego con la
    // caché de bitmaps de 384.
    while (glTextures.size > 256) {
      val oldestKey = glTextures.keys.firstOrNull { it !in TerrainComposition.textureIds().map(String::lowercase) } ?: break
      val oldest = glTextures.remove(oldestKey) ?: continue
      GLES20.glDeleteTextures(1, intArrayOf(oldest.id), 0)
      // 7.85: la textura desalojada pudo ser la bindeada; forzar re-bind.
      stTexId = -1
    }
    return id
  }

  private fun loadAvatarAssets() {
    if (avatarAssetsLoaded) return
    avatarAssetsLoaded = true
    try {
      // 7.85 animación (S1): esqueleto + descargador de .anim.
      try { AvatarSkeleton.load(ctx) } catch (_: Throwable) {}
      try { AnimAssetFetcher.init(ctx) } catch (_: Throwable) {}
      fun make(asset: String): Triple<java.nio.FloatBuffer?, Int, LegacyAvatarMesh.Mesh?> {
        val mesh = LegacyAvatarMesh.load(ctx, asset) ?: return Triple(null, 0, null)
        val data = LegacyAvatarMesh.expand(mesh)
        val fb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(data)
        fb.position(0)
        return Triple(fb, data.size / 8, mesh)
      }
      val up = make("avatar_upper_body.llm")
      val lo = make("avatar_lower_body.llm")
      val he = make("avatar_head.llm")
      // 7.84 B6: ojos y pestañas (la baked de ojos ya se parsea en
      // AvatarAppearanceState: TEX_EYES_BAKED=11).
      val ey = make("avatar_eye.llm")
      val el = make("avatar_eyelashes.llm")
      // 7.85 animación (S3): pesos de skinning por malla (paleta compacta
      // + buffers GL). Si una malla no decodifica, su avatarSkin* queda
      // null y esa malla usa el path rígido.
      try {
        avatarSkinUpper = up.third?.let { AvatarSkinWeights.decode(it, AvatarSkeleton.expandedFor(it)) }
        avatarSkinLower = lo.third?.let { AvatarSkinWeights.decode(it, AvatarSkeleton.expandedFor(it)) }
        avatarSkinHead = he.third?.let { AvatarSkinWeights.decode(it, AvatarSkeleton.expandedFor(it)) }
        avatarSkinEye = ey.third?.let { AvatarSkinWeights.decode(it, AvatarSkeleton.expandedFor(it)) }
        avatarSkinEyelashes = el.third?.let { AvatarSkinWeights.decode(it, AvatarSkeleton.expandedFor(it)) }
        avatarSkinUpperBuf = avatarSkinUpper?.let { AvatarSkinWeights.makeBuffers(it) }
        avatarSkinLowerBuf = avatarSkinLower?.let { AvatarSkinWeights.makeBuffers(it) }
        avatarSkinHeadBuf = avatarSkinHead?.let { AvatarSkinWeights.makeBuffers(it) }
        avatarSkinEyeBuf = avatarSkinEye?.let { AvatarSkinWeights.makeBuffers(it) }
        avatarSkinEyelashesBuf = avatarSkinEyelashes?.let { AvatarSkinWeights.makeBuffers(it) }
        avatarSkinCheckLine = listOfNotNull(up.third, lo.third, he.third, ey.third, el.third)
          .joinToString(" | ") { AvatarSkinWeights.check(it) }
      } catch (_: Throwable) { avatarSkinCheckLine = "SKEL-WEIGHTS error" }
      avatarUpper = up.first; avatarUpperVerts = up.second
      avatarLower = lo.first; avatarLowerVerts = lo.second
      avatarHead = he.first; avatarHeadVerts = he.second
      avatarEye = ey.first; avatarEyeVerts = ey.second
      avatarEyelashes = el.first; avatarEyelashesVerts = el.second
      // 7.82 C7: diagnóstico del .llm — vértices y rango Z por malla (tras
      // el C6 deben ser Z 0..1.87 sobre los pies) y la cabecera leída
      // (pos/scale/rot). Si un día el asset trae scale != 1 o rot != 0,
      // se verá aquí antes de tocar nada.
      val ref = up.third ?: he.third ?: lo.third
      avatarAssetState = "head=" + he.second + " z=[" + meshZRange(he.third) + "] upper=" + up.second + " z=[" + meshZRange(up.third) + "] lower=" + lo.second + " z=[" + meshZRange(lo.third) + "] eye=" + ey.second + " lash=" + el.second + " pos=" + vec3Str(ref?.posOffset) + " scale=" + vec3Str(ref?.scale) + " rot=" + vec3Str(ref?.rotAngles)
    } catch (e: Throwable) {
      avatarAssetState = "error=" + e.javaClass.simpleName
    }
  }

  private fun meshZRange(m: LegacyAvatarMesh.Mesh?): String {
    if (m == null) return "-"
    var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE
    var i = 2
    while (i < m.pos.size) {
      val v = m.pos[i]
      if (v < mn) mn = v
      if (v > mx) mx = v
      i += 3
    }
    return if (mn == Float.MAX_VALUE) "-" else "%.2f,%.2f".format(mn, mx)
  }

  private fun fmtF(v: Float): String {
    val s = "%.2f".format(v)
    val t = s.trimEnd('0').trimEnd('.')
    return if (t.isEmpty() || t == "-") "0" else t
  }

  private fun vec3Str(a: FloatArray?): String {
    if (a == null || a.size < 3) return "-"
    return "(" + fmtF(a[0]) + "," + fmtF(a[1]) + "," + fmtF(a[2]) + ")"
  }

  // 7.83 C17: el avatar ya no dibuja directo: encola sus 3 mallas en la
  // pasada opaca (base forzada opaca; la ropa/transparencia es H2).
  // Marca en pass si el avatar propio se vio en el frame y si llegó a
  // encolarse (sin buffers = "sin-buffers" en GFX-DIAG).
  // 7.85 punto 3: altura de la pelvis sobre los pies (mPelvis en
  // avatar_skeleton.xml: pos 0,0,1.067). La posición del avatar en
  // ObjectUpdate/terse es su joint raíz (la pelvis), pero la malla .llm
  // tiene los pies en Z=0 (rango 0..1.87 "sobre los pies", C7 7.82).
  // Dibujar la malla con su origen en av.z la dejaba flotando 1.07 m
  // (reporte 7.84: pos z=23.1, terreno 22.0, hueco 1.1 m; mismo hueco
  // en Warbunton 7.83: dos regiones, mismo valor = sistemático, no un
  // piso prim). La malla baja esta altura para que los pies queden en
  // av.z - 1.067, sobre el terreno. Sin visualParams (después de 7.85)
  // es la altura base; un avatar más alto variará ligeramente.
  private val avatarPelvisHeight = 1.067f

  private fun drawRealAvatar(av: PrimDecoder.Prim, isOwn: Boolean = false, pass: FramePass, eyeX: Double, eyeY: Double, eyeZ: Double) {
    loadAvatarAssets()
    val x = av.x - 128.0
    val y = av.z - avatarPelvisHeight.toDouble()
    val z = -(av.y - 128.0)
    // 7.79: baked por agente. Si el rec tiene UUID (full/comp), se usan SUS
    // baked; si no (solo terse) y es el avatar propio, las del singleton
    // (que solo guarda la appearance propia); si no, sin textura (blanco).
    // Nunca las baked de otro avatar. Los placeholders IMG_USE_BAKED_* ya
    // los filtran texture()/textureFor() (-> "").
    val agentUuid = try { PrimDecoder.uuidForLocal(av.id) } catch(_: Throwable) { null }
    fun tex(face: Int): String {
      if (agentUuid != null) return AvatarAppearanceState.textureFor(agentUuid, face)
      if (isOwn) return AvatarAppearanceState.texture(face)
      return ""
    }
    val upperTex = tex(AvatarAppearanceState.TEX_UPPER_BAKED)
    val lowerTex = tex(AvatarAppearanceState.TEX_LOWER_BAKED)
    val headTex = tex(AvatarAppearanceState.TEX_HEAD_BAKED)
    val eyesTex = tex(AvatarAppearanceState.TEX_EYES_BAKED)
    // 7.85 animación (G4): pose muestreada UNA vez por avatar y frame
    // (reloj monótono; el mismo valor para update() y samplePose()).
    val animNowMs = SystemClock.elapsedRealtime()
    var animPose: AvatarAnimator.PoseResult? = null
    if (agentUuid != null && AvatarSkeleton.ready) {
      try {
        AvatarAnimator.update(agentUuid, animNowMs)
        animPose = AvatarAnimator.samplePose(agentUuid, animNowMs)
      } catch (_: Throwable) { animPose = null }
    }
    fun skinFor(skinned: AvatarSkinWeights.SkinnedMesh?): FloatArray? {
      val pose = animPose ?: return null
      val skinnedMesh: AvatarSkinWeights.SkinnedMesh = skinned ?: return null
      return try { AvatarAnimator.skinForPalette(pose, skinnedMesh.palette, null) } catch (_: Throwable) { null }
    }
    if (isOwn) pass.ownSeen = true
    var enqueued = false
    if (avatarUpper != null && avatarUpperVerts > 0) {
      enqueueItem(pass, eyeX, eyeY, eyeZ, avatarUpper, avatarUpperVerts, x, y, z, 1f, 1f, 1f, av.yaw, 1f, 1f, 1f, 1f, upperTex, 1f, 1f, 0f, 0f, 0f, 0, 0, av.rotX, av.rotY, av.rotZ, av.rotW, KIND_AVATAR, avatarSkinUpperBuf, skinFor(avatarSkinUpper))
      enqueued = true
    }
    if (avatarLower != null && avatarLowerVerts > 0) {
      enqueueItem(pass, eyeX, eyeY, eyeZ, avatarLower, avatarLowerVerts, x, y, z, 1f, 1f, 1f, av.yaw, 1f, 1f, 1f, 1f, lowerTex, 1f, 1f, 0f, 0f, 0f, 0, 0, av.rotX, av.rotY, av.rotZ, av.rotW, KIND_AVATAR, avatarSkinLowerBuf, skinFor(avatarSkinLower))
      enqueued = true
    }
    if (avatarHead != null && avatarHeadVerts > 0) {
      enqueueItem(pass, eyeX, eyeY, eyeZ, avatarHead, avatarHeadVerts, x, y, z, 1f, 1f, 1f, av.yaw, 1f, 1f, 1f, 1f, headTex, 1f, 1f, 0f, 0f, 0f, 0, 0, av.rotX, av.rotY, av.rotZ, av.rotW, KIND_AVATAR, avatarSkinHeadBuf, skinFor(avatarSkinHead))
      enqueued = true
    }
    // 7.84 B6: ojos y pestañas con la baked de ojos (TEX_EYES_BAKED).
    // Sin bake llegan blancos como el resto del avatar; con bake, los
    // ojos dejan de ser gris liso.
    if (avatarEye != null && avatarEyeVerts > 0) {
      enqueueItem(pass, eyeX, eyeY, eyeZ, avatarEye, avatarEyeVerts, x, y, z, 1f, 1f, 1f, av.yaw, 1f, 1f, 1f, 1f, eyesTex, 1f, 1f, 0f, 0f, 0f, 0, 0, av.rotX, av.rotY, av.rotZ, av.rotW, KIND_AVATAR, avatarSkinEyeBuf, skinFor(avatarSkinEye))
      enqueued = true
    }
    if (avatarEyelashes != null && avatarEyelashesVerts > 0) {
      enqueueItem(pass, eyeX, eyeY, eyeZ, avatarEyelashes, avatarEyelashesVerts, x, y, z, 1f, 1f, 1f, av.yaw, 1f, 1f, 1f, 1f, eyesTex, 1f, 1f, 0f, 0f, 0f, 0, 0, av.rotX, av.rotY, av.rotZ, av.rotW, KIND_AVATAR, avatarSkinEyelashesBuf, skinFor(avatarSkinEyelashes))
      enqueued = true
    }
    if (isOwn && enqueued) pass.ownDrawn = true
  }

  private fun drawTerrain() {
    val b = terrain ?: return
    val ib = terrainIndices ?: return
    terrainTextureUuid = TerrainComposition.baseTexture()
    Matrix.setIdentityM(mvp, 0); Matrix.multiplyMM(mvp, 0, vp, 0, mvp, 0)
    GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0)
    GLES20.glUniform4f(colorLoc, 0.38f, 0.48f, 0.29f, 1f)
    GLES20.glUniform4f(uvTransformLoc, 1f, 1f, 0f, 0f)
    GLES20.glUniform1f(uvRotationLoc, 0f)
    val terrainIds = TerrainComposition.detailTextures().take(4)
    val fallbackId = terrainIds.firstOrNull { it.isNotEmpty() } ?: terrainTextureUuid
    terrainBitmapHits = 0
    terrainBitmapMisses = 0
    val fallbackTexture = if (fallbackId.isNotEmpty()) textureFor(fallbackId) else 0
    val textureIds = IntArray(4) { i ->
      val uuid = terrainIds.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: fallbackId
      if (uuid.isNotEmpty()) {
        if (ImageAssets.has(uuid)) terrainBitmapHits++ else terrainBitmapMisses++
        textureFor(uuid).takeIf { it != 0 } ?: fallbackTexture
      } else fallbackTexture
    }
    val hasTerrainTexture = textureIds.any { it != 0 }
    terrainGpuTextures = textureIds.count { it != 0 }
    GLES20.glUniform4f(colorLoc, if (hasTerrainTexture) 1f else 0.38f, if (hasTerrainTexture) 1f else 0.48f, if (hasTerrainTexture) 1f else 0.29f, 1f)
    fun corners(values: List<Float>, fallback: Float): FloatArray =
      if (values.size < 4) floatArrayOf(fallback, fallback, fallback, fallback)
      else floatArrayOf(values[0], values[1], values[2], values[3])
    GLES20.glUniform4fv(terrainStartLoc, 1, corners(TerrainComposition.startHeights(), 0f), 0)
    GLES20.glUniform4fv(terrainRangeLoc, 1, corners(TerrainComposition.heightRanges(), 40f), 0)
    GLES20.glUniform1i(terrainModeLoc, if (hasTerrainTexture) 1 else 0)
    GLES20.glUniform1i(useTextureLoc, 0)
    for (i in 0 until 4) {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureIds[i])
      GLES20.glUniform1i(terrainSamplerLocs[i], i)
    }
    // 7.85: el terreno usa arrays del lado del cliente; si un VBO quedó
    // bindeado del frame anterior, estos punteros se leerían como
    // offsets. (drawMesh desbindea tras cada draw, esto es defensa.)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    b.position(0); GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
    b.position(3); GLES20.glVertexAttribPointer(normalLoc, 3, GLES20.GL_FLOAT, false, STRIDE, b)
    b.position(6); GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, STRIDE, b)
    GLES20.glEnableVertexAttribArray(posLoc); GLES20.glEnableVertexAttribArray(normalLoc); GLES20.glEnableVertexAttribArray(uvLoc)
    ib.position(0)
    GLES20.glDrawElements(GLES20.GL_TRIANGLES, terrainCount, GLES20.GL_UNSIGNED_SHORT, ib)
    GLES20.glUniform1i(terrainModeLoc, 0)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    drawCount++
  }
  private fun drawWater() {
    val b = waterPlane ?: return
    GLES20.glEnable(GLES20.GL_BLEND)
    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    GLES20.glDepthMask(false)
    drawMesh(b, 6, 0.0, WATER_LEVEL.toDouble(), 0.0, 256f, 1f, 256f, 0f, floatArrayOf(0.10f, 0.34f, 0.50f, 0.48f), "", 1f, 1f, 0f, 0f, 0f, 0, 0, 0f, 0f, 0f, 1f, true)
    GLES20.glDepthMask(true)
    GLES20.glDisable(GLES20.GL_BLEND)
  }
  private fun updateTerrain() {
    if (terrainVersion == TerrainMesh.version && terrain != null) return
    val n = TERRAIN_RES
    val mean = TerrainMesh.meanH().takeIf { it.isFinite() } ?: 22f
    val values = FloatArray(n * n)
    for (j in 0 until n) for (i in 0 until n) {
      values[j * n + i] = TerrainMesh.heightAtFilled(i * TERRAIN_STEP, j * TERRAIN_STEP, mean)
    }
    val vertices = ByteBuffer.allocateDirect(n * n * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
    for (j in 0 until n) for (i in 0 until n) {
      val h = values[j * n + i]
      val hx = values[j * n + (i + 1).coerceAtMost(n - 1)] - values[j * n + (i - 1).coerceAtLeast(0)]
      val hz = values[(j + 1).coerceAtMost(n - 1) * n + i] - values[(j - 1).coerceAtLeast(0) * n + i]
      var nx = -hx; var ny = 4f; var nz = hz
      val len = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(0.001f)
      nx /= len; ny /= len; nz /= len
      // SL terrain detail textures repeat in world space. A 16 m repeat prevents the
      // severe stretching caused by mapping one 256 m region across a single image.
      vertices.put(i * TERRAIN_STEP - 128f).put(h).put(-(j * TERRAIN_STEP - 128f)).put(nx).put(ny).put(nz).put(i * TERRAIN_STEP / 16f).put(j * TERRAIN_STEP / 16f)
    }
    vertices.position(0)
    val inds = ByteBuffer.allocateDirect((n - 1) * (n - 1) * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
    for (j in 0 until n - 1) for (i in 0 until n - 1) {
      val a = j * n + i; val b = a + 1; val c = a + n; val d = c + 1
      inds.put(a.toShort()).put(c.toShort()).put(b.toShort()); inds.put(b.toShort()).put(c.toShort()).put(d.toShort())
    }
    inds.position(0)
    terrain = vertices; terrainIndices = inds; terrainCount = inds.capacity(); terrainVersion = TerrainMesh.version
    terrainTextureUuid = TerrainComposition.baseTexture()
  }

  private fun makeCube(): FloatBuffer {
    val faces = arrayOf(
      floatArrayOf(0f,1f,0f, -.5f,.5f,-.5f, -.5f,.5f,.5f, .5f,.5f,.5f, .5f,.5f,-.5f),
      floatArrayOf(0f,-1f,0f, -.5f,-.5f,.5f, -.5f,-.5f,-.5f, .5f,-.5f,-.5f, .5f,-.5f,.5f),
      floatArrayOf(0f,0f,1f, -.5f,-.5f,.5f, .5f,-.5f,.5f, .5f,.5f,.5f, -.5f,.5f,.5f),
      floatArrayOf(1f,0f,0f, .5f,-.5f,-.5f, .5f,.5f,-.5f, .5f,.5f,.5f, .5f,-.5f,.5f),
      floatArrayOf(0f,0f,-1f, .5f,-.5f,-.5f, -.5f,-.5f,-.5f, -.5f,.5f,-.5f, .5f,.5f,-.5f),
      floatArrayOf(-1f,0f,0f, -.5f,-.5f,.5f, -.5f,.5f,.5f, -.5f,.5f,-.5f, -.5f,-.5f,-.5f))
    val uv = floatArrayOf(0f,0f, 1f,0f, 1f,1f, 0f,1f)
    val out = ByteBuffer.allocateDirect(CUBE_VERTS * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
    for (f in faces) {
      val ids = intArrayOf(0,1,2,0,2,3)
      for (id in ids) { val k = 3 + id * 3; out.put(f[k]).put(f[k+1]).put(f[k+2]).put(f[0]).put(f[1]).put(f[2]).put(uv[id*2]).put(uv[id*2+1]) }
    }
    out.position(0); return out
  }
  private fun makeWaterPlane(): FloatBuffer {
    val out = ByteBuffer.allocateDirect(6 * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
    val v = arrayOf(
      floatArrayOf(-0.5f, 0f, -0.5f, 0f, 1f, 0f, 0f, 0f),
      floatArrayOf( 0.5f, 0f, -0.5f, 0f, 1f, 0f, 1f, 0f),
      floatArrayOf( 0.5f, 0f,  0.5f, 0f, 1f, 0f, 1f, 1f),
      floatArrayOf(-0.5f, 0f, -0.5f, 0f, 1f, 0f, 0f, 0f),
      floatArrayOf( 0.5f, 0f,  0.5f, 0f, 1f, 0f, 1f, 1f),
      floatArrayOf(-0.5f, 0f,  0.5f, 0f, 1f, 0f, 0f, 1f))
    for (vertex in v) out.put(vertex)
    out.position(0)
    return out
  }
  private fun makeSphere(): FloatBuffer {
    val out = ByteBuffer.allocateDirect(SPHERE_VERTS * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
    val latN = 12; val lonN = 16
    fun vertex(lat: Int, lon: Int) {
      val a = Math.PI * lat / latN; val b = 2.0 * Math.PI * lon / lonN
      val x = (sin(a) * cos(b)).toFloat(); val y = cos(a).toFloat(); val z = (sin(a) * sin(b)).toFloat()
      out.put(x*.5f).put(y*.5f).put(z*.5f).put(x).put(y).put(z).put(lon.toFloat()/lonN).put(lat.toFloat()/latN)
    }
    for (la in 0 until latN) for (lo in 0 until lonN) {
      vertex(la,lo); vertex(la+1,lo); vertex(la+1,lo+1)
      vertex(la,lo); vertex(la+1,lo+1); vertex(la,lo+1)
    }
    out.position(0); return out
  }
  private fun makeCylinder(): FloatBuffer {
    val segments = 16
    val out = ByteBuffer.allocateDirect(CYLINDER_VERTS * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
    fun v(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float, u: Float, t: Float) {
      out.put(x).put(y).put(z).put(nx).put(ny).put(nz).put(u).put(t)
    }
    for (i in 0 until segments) {
      val a0 = 2.0 * Math.PI * i / segments
      val a1 = 2.0 * Math.PI * (i + 1) / segments
      val x0 = (0.5 * kotlin.math.cos(a0)).toFloat(); val z0 = (0.5 * kotlin.math.sin(a0)).toFloat()
      val x1 = (0.5 * kotlin.math.cos(a1)).toFloat(); val z1 = (0.5 * kotlin.math.sin(a1)).toFloat()
      val n0x = (2.0 * x0).toFloat(); val n0z = (2.0 * z0).toFloat()
      val n1x = (2.0 * x1).toFloat(); val n1z = (2.0 * z1).toFloat()
      val u0 = i.toFloat() / segments; val u1 = (i + 1).toFloat() / segments
      v(x0,-0.5f,z0,n0x,0f,n0z,u0,0f); v(x0,0.5f,z0,n0x,0f,n0z,u0,1f); v(x1,0.5f,z1,n1x,0f,n1z,u1,1f)
      v(x0,-0.5f,z0,n0x,0f,n0z,u0,0f); v(x1,0.5f,z1,n1x,0f,n1z,u1,1f); v(x1,-0.5f,z1,n1x,0f,n1z,u1,0f)
      v(0f,0.5f,0f,0f,1f,0f,0.5f,0.5f); v(x1,0.5f,z1,0f,1f,0f,0.5f+x1,0.5f+z1); v(x0,0.5f,z0,0f,1f,0f,0.5f+x0,0.5f+z0)
      v(0f,-0.5f,0f,0f,-1f,0f,0.5f,0.5f); v(x0,-0.5f,z0,0f,-1f,0f,0.5f+x0,0.5f+z0); v(x1,-0.5f,z1,0f,-1f,0f,0.5f+x1,0.5f+z1)
    }
    out.position(0)
    return out
  }
  private fun linkProgram(vs: String, fs: String): Int {
    fun compile(type: Int, src: String): Int { val sh = GLES20.glCreateShader(type); GLES20.glShaderSource(sh, src); GLES20.glCompileShader(sh); val ok = IntArray(1); GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0); if (ok[0] == 0) throw IllegalStateException(GLES20.glGetShaderInfoLog(sh)); return sh }
    val v = compile(GLES20.GL_VERTEX_SHADER, vs); val f = compile(GLES20.GL_FRAGMENT_SHADER, fs); val p = GLES20.glCreateProgram()
    GLES20.glAttachShader(p,v); GLES20.glAttachShader(p,f); GLES20.glLinkProgram(p); val ok = IntArray(1); GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,ok,0); if (ok[0] == 0) throw IllegalStateException(GLES20.glGetProgramInfoLog(p)); GLES20.glDeleteShader(v); GLES20.glDeleteShader(f); return p
  }
  fun gfxLine(): String = "GFX-DIAG backend=GLES fps=$fps firstFrameMs=$firstFrameLatencyMs surfaceCreated=" + (if (glSurfaceCreated) "si" else "no") + " surfaceChanged=" + (if (glSurfaceChanged) "si" else "no") + " holderValid=" + (if (try { view?.holder?.surface?.isValid == true } catch (_: Throwable) { false }) "si" else "no") + " shown=" + (if (try { view?.isShown == true } catch (_: Throwable) { false }) "si" else "no") + " obj=$sceneObjects meshRef=$meshReferences meshReady=$meshObjects tex=" + texturedObjects + " terrainTex=" + (if (terrainTextureUuid.isNotEmpty()) terrainTextureUuid.take(8) else "-") + " terrainGpu=$terrainGpuTextures terrainBmp=$terrainBitmapHits/$terrainBitmapMisses" + " cacheGPU=" + glTextures.size + " draws=$drawCount passes=" + lastPassOpaque + "/" + lastPassAlpha + " alphaWhy=tint:" + lastAlphaTint + ",tex:" + lastAlphaTex + ",unknown:" + lastAlphaUnknown + " avatar=" + ownAvatarFrameState + " drawnTex=" + lastDrawnTexCount + " drawnMiss=" + drawnMissCount() + " snapAgeMs=" + drawnSnapAgeMs() + " glUploadFail=" + glUploadFail + " lastGlErr=" + lastGlErr + " npot=" + npotCount + " water=" + (if (DRAW_WATER_SURFACE) "on" else "off") + " frameAgeMs=" + frameAgeMs() + " startOk=" + (if (startOk) "si" else "no") + " fase=$lastFase initErr=" + (initError ?: "-") + " eye=" + "%.1f,%.1f,%.1f".format(lastEyeX, lastEyeY, lastEyeZ) + " camDist=" + "%.1f".format(orbitDistance) + " target=" + "%.1f,%.1f,%.1f".format(targetX,targetY,targetZ) + " camFollow=des:" + "%.1f,%.1f,%.1f".format(camLastDesX,camLastDesY,camLastDesZ) + " gap=" + "%.2f".format(camLastGap) + " kT=" + "%.2f".format(camLastKT) + " snap=" + (if (camSnap) "si" else "no") + " avFresh=" + (if (camLastAvFresh) "si" else "no") + " terrEye=" + (if (eyeTerrainH.isFinite()) "%.1f".format(eyeTerrainH) else "-") + " " + TerrainComposition.status() + " " + ImageAssets.status() + " " + TexFetch.status() + " " + MeshAssets.status() + " " + PrimShapes.status()
  fun sunState(): String = "WORLD-SCENE backend=GLES mesh=real-sl avatarMesh=" + avatarAssetState + " terrainPatches=" + TerrainMesh.patchesGot() + " " + avatarSkinCheckLine
  fun frameAgeMs(): Long = if (lastFrame > 0L) (SystemClock.elapsedRealtime() - lastFrame).coerceAtLeast(0L) else -1L
  fun touchAgeMs(): Long = if (lastTouch > 0L) (SystemClock.elapsedRealtime() - lastTouch).coerceAtLeast(0L) else -1L
  fun isAlive(): Boolean = running
  fun stop() {
    running = false
    // 7.83 C16: sin renderer no hay snapshot válido.
    lastDrawnTexIds = emptyList()
    lastDrawnTexAtMs = 0L
    lastDrawnTexSeq = 0L
    ownAvatarFrameState = "sin-3d"
    try { view?.setOnTouchListener(null); view?.onPause() } catch (_: Throwable) {}
  }

  companion object {
    private const val STRIDE = 8 * 4
    private const val CUBE_VERTS = 36
    private const val SPHERE_VERTS = 12 * 16 * 6
    private const val CYLINDER_VERTS = 16 * 12
    private const val WATER_LEVEL = 20f
    private const val DRAW_WATER_SURFACE = false
    private const val TERRAIN_RES = 129
    private const val TERRAIN_STEP = 2
    // 7.84: MAX_OBJECTS era una const que copiaba OBJECT_PUBLISH_BUDGET
    // en tiempo de compilación; el panel de gráficos lo cambia en caliente
    // y la const no se enteraba. Se lee WorldRenderConfig directamente.
    private const val NULL_TEXTURE_UUID = "00000000-0000-0000-0000-000000000000"
    // 7.85: tope de VBOs cacheados (formas 256 + caras de mesh 256 +
    // avatar + built-ins; 1024 deja margen sin crecer sin límite).
    private const val VBO_CACHE_MAX = 1024
    // 7.85.1: el primer frame 3D de la 7.85 crashea al entrar al mundo y
    // no deja CRASH-PREVIO (crash nativo, no excepción Java). Los dos
    // caminos GL nuevos de la 7.85 (programa skinned + VBOs) quedan
    // APAGADOS hasta aislar el culpable: el render vuelve al camino 7.84
    // (arrays del cliente + avatar rígido). El resto de la 7.85 (bake en
    // sesión reanudada, receptor TP, cámara follow, paredes, texturas en
    // segundo plano) sigue activo.
    private const val SKIN_PROGRAM_ENABLED = false
    private const val VBO_ENABLED = false
    private const val KIND_OBJECT = 0
    private const val KIND_AVATAR = 1
    // 7.83 C16: último snapshot de texturas de geometría dibujada.
    // Lo lee AgentLoop.textureNeeds() (hilo IO); lo escribe el hilo GL.
    // Se publica solo tras completar un frame entero; se limpia en stop()
    // y al recrear la superficie (las texturas GL se pierden ahí).
    @Volatile var lastDrawnTexIds: List<String> = emptyList()
    @Volatile var lastDrawnTexAtMs = 0L
    @Volatile var lastDrawnTexSeq = 0L
    fun drawnTexFresh(): Boolean =
      lastDrawnTexIds.isNotEmpty() &&
        lastDrawnTexAtMs > 0L &&
        (SystemClock.elapsedRealtime() - lastDrawnTexAtMs) <= WorldRenderConfig.DRAWN_TEX_MAX_AGE_MS
    private const val VERTEX = """
      attribute vec3 aPosition; attribute vec3 aNormal; attribute vec2 aUv; uniform mat4 uMvp; varying vec3 vNormal; varying vec2 vUv; varying vec3 vTerrainPos; varying vec3 vLocalPos;
      void main(){ gl_Position=uMvp*vec4(aPosition,1.0); vNormal=aNormal; vUv=vec2(aUv.x,1.0-aUv.y); vTerrainPos=aPosition; vLocalPos=aPosition; }
    """
    private const val FRAGMENT = """
      precision mediump float;
      uniform vec4 uColor; uniform vec4 uUvTransform; uniform float uUvRotation; uniform int uTexGen; uniform vec3 uObjectScale;
      uniform sampler2D uTexture; uniform int uUseTexture; uniform int uTerrainMode;
      uniform sampler2D uTerrain0; uniform sampler2D uTerrain1; uniform sampler2D uTerrain2; uniform sampler2D uTerrain3;
      uniform vec4 uTerrainStart; uniform vec4 uTerrainRange;
      varying vec3 vNormal; varying vec2 vUv; varying vec3 vTerrainPos; varying vec3 vLocalPos;
      vec2 slPlanar(vec3 p, vec3 n){
        float d=n.x;
        vec3 b;
        if(abs(d)>=0.5) b=vec3(0.0,d<0.0?-1.0:1.0,0.0);
        else b=vec3(n.y>0.0?-1.0:1.0,0.0,0.0);
        vec3 t=normalize(cross(b,n));
        return vec2(1.0+(dot(b,p)*2.0-0.5), -(dot(t,p)*2.0-0.5));
      }
      vec2 slCylindrical(vec3 p){
        float u=atan(p.y,p.x)/(6.28318530718)+0.5;
        float v=p.z+0.5;
        return vec2(u,v);
      }
      vec2 slSpherical(vec3 p){
        float r=max(length(p),0.0001);
        float u=atan(p.y,p.x)/(6.28318530718)+0.5;
        float v=asin(clamp(p.z/r,-1.0,1.0))/3.14159265359+0.5;
        return vec2(u,v);
      }
      void main(){
        // Mesh/prim normals are not guaranteed to be populated on every
        // incoming LOD. normalize(vec3(0)) produces undefined/NaN lighting on
        // GLES; clamp invalid/degenerate normals to a valid world-up normal.
        float nl=length(vNormal);
        vec3 n=(nl>0.001 && nl<100.0)?(vNormal/nl):vec3(0.0,1.0,0.0);
        vec3 sun=normalize(vec3(-0.35,0.88,0.28));
        float nd=max(dot(n,sun),0.0);
        float l=0.55+0.45*nd;
        vec4 base;
        if(uTerrainMode==1){
          float x=clamp((vTerrainPos.x+128.0)/256.0,0.0,1.0);
          float y=clamp((128.0-vTerrainPos.z)/256.0,0.0,1.0);
          float sh=mix(mix(uTerrainStart.x,uTerrainStart.y,x),mix(uTerrainStart.z,uTerrainStart.w,x),y);
          float hr=mix(mix(uTerrainRange.x,uTerrainRange.y,x),mix(uTerrainRange.z,uTerrainRange.w,x),y);
          float layer=clamp((vTerrainPos.y-sh)*4.0/max(hr,0.01),0.0,3.0);
          vec4 t0=texture2D(uTerrain0,vUv); vec4 t1=texture2D(uTerrain1,vUv);
          vec4 t2=texture2D(uTerrain2,vUv); vec4 t3=texture2D(uTerrain3,vUv);
          if(layer<1.0) base=mix(t0,t1,layer);
          else if(layer<2.0) base=mix(t1,t2,layer-1.0);
          else base=mix(t2,t3,layer-2.0);
          base*=uColor;
        } else {
          // Convert renderer-local coordinates back to scaled Second Life volume
          // coordinates before applying non-default texgen.
          vec3 slPos=vec3(vLocalPos.x*uObjectScale.x,
                          -vLocalPos.z*uObjectScale.y,
                          vLocalPos.y*uObjectScale.z);
          vec3 slNormal=normalize(vec3(vNormal.x/max(uObjectScale.x,0.001),
                                        -vNormal.z/max(uObjectScale.y,0.001),
                                        vNormal.y/max(uObjectScale.z,0.001)));
          vec2 baseUv=vUv;
          if(uTexGen==2) baseUv=slPlanar(slPos,slNormal);
          else if(uTexGen==4) baseUv=slSpherical(slPos);
          else if(uTexGen==6) baseUv=slCylindrical(slPos);
          vec2 p=(baseUv-vec2(0.5))*uUvTransform.xy;
          float c=cos(uUvRotation); float s=sin(uUvRotation);
          p=mat2(c,s,-s,c)*p+vec2(0.5)+uUvTransform.zw;
          base=uUseTexture==1?texture2D(uTexture,p)*uColor:uColor;
        }
        gl_FragColor=vec4(base.rgb*l,base.a);
      }
    """
  }
}
