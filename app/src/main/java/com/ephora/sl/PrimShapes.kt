package com.ephora.sl
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
// CITA-FUENTES formas reales (Official sources, ver FUENTES-OFICIALES.md formas-7.54):
// - message_template.msg ObjectUpdate High 12: bloque de construcción 23B (ParentID+UpdateFlags+17 params).
// - LibreMetaverse Primitive.cs Type-getter: Line+Circle=Cylinder, Line+Square=Box,
//   Line+Triangulos=Prism, Circle+HalfCircle=Sphere, Circle2+Circle=Sphere,
//   Circle+Circle=Sphere/Torus, Circle+Square=Tube, Circle+EqualTriangle=Ring.
// - OpenSim PrimitiveBaseShape.cs: ProfileShape Circle=0 Square=1 IsoTri=2 EquiTri=3
//   RightTri=4 HalfCircle=5; HollowShape Same=0 Circle=16 Square=32 Triangle=48;
//   Extrusion Straight=16 Curve1=32 Curve2=48 Flexible=128.
// - LSL wiki PRIM_TYPE: que params usa cada tipo (cut/twist/taper/shear/hole_size/...).
// - LibreMetaverse Primitive.cs quanta: CUT/HOLLOW 0.00002, SCALE/SHEAR/TAPER 0.01, REV 0.015.
object PrimShapes {
  data class Params(val path: Int, val prof: Int, val hole: Int, val pathBegin: Float, val pathEnd: Float, val pathScaleX: Float, val pathScaleY: Float, val pathShearX: Float, val pathShearY: Float, val pathTwist: Float, val pathTwistBegin: Float, val pathRadiusOffset: Float, val pathTaperX: Float, val pathTaperY: Float, val pathRevolutions: Float, val pathSkew: Float, val profileBegin: Float, val profileEnd: Float, val profileHollow: Float)
  data class FaceRange(val primFace: Int, val firstVertex: Int, val vertexCount: Int)
  data class Mesh(val buf: java.nio.FloatBuffer, val count: Int, val faceRanges: List<FaceRange> = emptyList())
  private data class Key(val p: Params)
  private val cache = object : LinkedHashMap<Key, Mesh>(128, 0.75f, true) {
    override fun removeEldestEntry(e: MutableMap.MutableEntry<Key, Mesh>): Boolean {
      return size > 256
    }
  }
  @Volatile var budget = 0
  @Volatile var nBuilt = 0L
  @Volatile var nTry = 0L
  @Volatile var nCacheHit = 0L
  @Volatile var nFailPath = 0L
  @Volatile var nFailRango = 0L
  @Volatile var nFailGeo = 0L
  // 7.84 C1(b): caché NEGATIVA de parámetros que build() no pudo
  // construir. Sin ella, cada prim de malla sin geometría reintentaba
  // build() en cada frame (fRango 11k/frame en el reporte 7.83, una de
  // las causas de fps=1). Solo se guarda el fallo de build(); el
  // agotamiento de budget no se cachea (al subir el budget, debe reintentar).
  private val failedKeys = HashSet<Key>()
  fun failedKeyCount(): Int = try { synchronized(failedKeys) { failedKeys.size } } catch(_: Throwable) { 0 }
  // 7.89: histograma de formas (clave path/prof/hole): pedidas/ok/fallo.
  // Dice si el problema es parseo (req sin ok) o render (ok sin verse).
  private val histoReq = LinkedHashMap<String, Long>()
  private val histoOk = LinkedHashMap<String, Long>()
  private val histoFail = LinkedHashMap<String, Long>()
  private fun histoKey(k: Params): String {
    return "" + k.path + "/" + k.prof + "/" + k.hole
  }
  private fun histoBump(m: LinkedHashMap<String, Long>, key: String) {
    try {
      synchronized(m) {
        m[key] = (m[key] ?: 0L) + 1L
      }
    } catch (_: Throwable) {}
  }
  fun histoLine(): String {
    try {
      val snap = synchronized(histoReq) { histoReq.toMap() }
      val top = snap.entries.sortedByDescending { it.value }.take(6)
      val parts = top.map { e ->
        val k = e.key
        val r = e.value
        val ok = try { synchronized(histoOk) { histoOk[k] ?: 0L } } catch (_: Throwable) { 0L }
        val fl = try { synchronized(histoFail) { histoFail[k] ?: 0L } } catch (_: Throwable) { 0L }
        k + "=" + r + "/" + ok + "/" + fl
      }
      val body = if (parts.isEmpty()) "-" else parts.joinToString(" ")
      return "SHAPE-HISTO " + body
    } catch (_: Throwable) {
      return "SHAPE-HISTO err"
    }
  }
  fun faceRangeCount(k: Params): Int {
    return try { obtain(k)?.faceRanges?.size ?: 0 } catch (_: Throwable) { 0 }
  }
  fun status(): String {
    return "SHAPES built=" + nBuilt + " try=" + nTry + " hits=" + nCacheHit + " cached=" + cache.size + " fPath=" + nFailPath + " fRango=" + nFailRango + " fGeo=" + nFailGeo + " fNeg=" + failedKeyCount() + " | " + histoLine()
  }
  fun quantize(path: Int, profCurve: Int, pb: Float, pe: Float, psx: Float, psy: Float, shx: Float, shy: Float, tw: Float, twb: Float, ro: Float, tpx: Float, tpy: Float, rev: Float, sk: Float, qb: Float, qe: Float, qh: Float): Params {
    val prof = profCurve and 0x0F
    val hole = profCurve and 0xF0
    fun q(v: Float): Float {
      return (v * 100f).toInt() / 100f
    }
    return Params(path and 0xF0, prof, hole, q(pb.coerceIn(0f, 1f)), q(pe.coerceIn(0f, 1f)), q(psx.coerceIn(0f, 2f)), q(psy.coerceIn(0f, 2f)), q(shx), q(shy), q(tw), q(twb), q(ro), q(tpx), q(tpy), q(rev), q(sk), q(qb.coerceIn(0f, 1f)), q(qe.coerceIn(0f, 1f)), q(qh.coerceIn(0f, 1f)))
  }
  fun obtain(k: Params): Mesh? {
    try {
      val key = Key(k)
      synchronized(cache) {
        cache[key]?.let {
          nCacheHit++
          try { histoBump(histoOk, histoKey(k)) } catch (_: Throwable) {}
          return it
        }
      }
      // 7.84 C1(b): si build() ya falló con estos parámetros, no volver
      // a intentarlo en cada frame (sin TTL: los parámetros no cambian).
      val negHit = synchronized(failedKeys) { failedKeys.contains(key) }
      if (negHit) {
        try { histoBump(histoFail, histoKey(k)) } catch (_: Throwable) {}
        return null
      }
      try { nTry++ } catch(_: Throwable) {}
      try { histoBump(histoReq, histoKey(k)) } catch (_: Throwable) {}
      if (budget <= 0) return null
      val built = build(k) ?: run {
        try { histoBump(histoFail, histoKey(k)) } catch (_: Throwable) {}
        synchronized(failedKeys) {
          if (failedKeys.size > 10000) failedKeys.clear()
          failedKeys.add(key)
        }
        return null
      }
      val m = toRendererSpace(built)
      budget--
      synchronized(cache) {
        cache[key] = m
      }
      nBuilt++
      try { histoBump(histoOk, histoKey(k)) } catch (_: Throwable) {}
      return m
    } catch (_: Throwable) {
      return null
    }
  }
  // 8.00: solo-caché para el hilo GL cuando el frame ya gastó >4 ms
  // resolviendo formas. Nunca construye (sin build pesado síncrono),
  // no toca el budget ni el histograma (sin locks extra): acierto en
  // caché se devuelve, resto null para reintentar el próximo frame.
  fun obtainIfCached(k: Params): Mesh? {
    return try {
      val hit = synchronized(cache) { cache[Key(k)] }
      if (hit != null) { try { nCacheHit++ } catch (_: Throwable) {} }
      hit
    } catch (_: Throwable) { null }
  }
  private data class V2(val x: Float, val y: Float)
  private fun circleLoop(n: Int): MutableList<V2> {
    val out = mutableListOf<V2>()
    var i = 0
    while (i < n) {
      val a = 2f * PI.toFloat() * i / n
      out.add(V2(cos(a) * 0.5f, sin(a) * 0.5f))
      i++
    }
    return out
  }
  private fun squareLoop(): MutableList<V2> {
    return mutableListOf(V2(-0.5f, -0.5f), V2(0.5f, -0.5f), V2(0.5f, 0.5f), V2(-0.5f, 0.5f))
  }
  private fun equiTriLoop(): MutableList<V2> {
    return mutableListOf(V2(0f, 0.5f), V2(-0.433f, -0.25f), V2(0.433f, -0.25f))
  }
  private fun isoTriLoop(): MutableList<V2> {
    return mutableListOf(V2(0f, 0.5f), V2(-0.3f, -0.5f), V2(0.3f, -0.5f))
  }
  private fun rightTriLoop(): MutableList<V2> {
    return mutableListOf(V2(-0.5f, -0.5f), V2(0.5f, -0.5f), V2(-0.5f, 0.5f))
  }
  private fun halfCircleLoop(n: Int): MutableList<V2> {
    val out = mutableListOf<V2>()
    var i = 0
    while (i <= n) {
      val a = -PI.toFloat() / 2f + PI.toFloat() * i / n
      out.add(V2(cos(a) * 0.5f, sin(a) * 0.5f))
      i++
    }
    return out
  }
  private fun baseLoop(prof: Int, hollowKind: Int, n: Int): MutableList<V2> {
    val kind = if (hollowKind != 0) hollowKind else prof
    if (kind == 16 || (hollowKind == 0 && prof == 0)) return circleLoop(n)
    if (kind == 32 || (hollowKind == 0 && prof == 1)) return squareLoop()
    if (kind == 48) return equiTriLoop()
    if (prof == 2) return isoTriLoop()
    if (prof == 3) return equiTriLoop()
    if (prof == 4) return rightTriLoop()
    if (prof == 5) return halfCircleLoop(n)
    return squareLoop()
  }
  private fun trimLoop(loop: MutableList<V2>, closed: Boolean, b: Float, e: Float, n: Int): MutableList<V2> {
    if (b <= 0f && e >= 1f) return loop
    if (e <= b) return mutableListOf()
    if (closed) {
      val total = loop.size
      val f0 = b * total
      val f1 = e * total
      val out = mutableListOf<V2>()
      var k = f0.toInt()
      out.add(lerpLoop(loop, f0))
      k++
      while (k < f1.toInt() + 1 && out.size < n + 2) {
        out.add(loop[k % total])
        k++
      }
      out.add(lerpLoop(loop, f1))
      return out
    }
    val total = (loop.size - 1).coerceAtLeast(1)
    val f0 = b * total
    val f1 = e * total
    val out = mutableListOf<V2>()
    out.add(lerpOpen(loop, f0))
    var k = f0.toInt() + 1
    while (k <= f1.toInt() && out.size < n + 2) {
      out.add(loop[k])
      k++
    }
    out.add(lerpOpen(loop, f1))
    return out
  }
  private fun lerpLoop(loop: MutableList<V2>, f: Float): V2 {
    val n = loop.size
    val i0 = ((f.toInt() % n) + n) % n
    val i1 = (i0 + 1) % n
    val t = f - f.toInt()
    val a = loop[i0]
    val b = loop[i1]
    return V2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
  }
  private fun lerpOpen(loop: MutableList<V2>, f: Float): V2 {
    val n = loop.size
    val c = f.coerceIn(0f, (n - 1).toFloat())
    val i0 = c.toInt().coerceIn(0, n - 1)
    val i1 = (i0 + 1).coerceAtMost(n - 1)
    val t = c - c.toInt()
    val a = loop[i0]
    val b = loop[i1]
    return V2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
  }
  private fun loopNormals(loop: MutableList<V2>, closed: Boolean): MutableList<V2> {
    val out = mutableListOf<V2>()
    val n = loop.size
    var i = 0
    while (i < n) {
      val a = loop[(i - 1 + n) % n]
      val b = loop[(i + 1) % n]
      var dx = b.x - a.x
      var dy = b.y - a.y
      var nx = dy
      var ny = -dx
      val len = sqrt(nx * nx + ny * ny).coerceAtLeast(1e-6f)
      out.add(V2(nx / len, ny / len))
      i++
    }
    return out
  }
  private class Soup {
    val d = mutableListOf<Float>()
    val triFaces = mutableListOf<Int>()
    var n = 0
    var currentFace = 1
    fun beginFace(face: Int) { currentFace = face.coerceIn(0, 44) }
    fun tri(ax: Float, ay: Float, az: Float, anx: Float, any: Float, anz: Float, au: Float, av: Float, bx: Float, by: Float, bz: Float, bnx: Float, bny: Float, bnz: Float, bu: Float, bv: Float, cx: Float, cy: Float, cz: Float, cnx: Float, cny: Float, cnz: Float, cu: Float, cv: Float) {
      d.add(ax)
      d.add(ay)
      d.add(az)
      d.add(anx)
      d.add(any)
      d.add(anz)
      d.add(au)
      d.add(av)
      d.add(bx)
      d.add(by)
      d.add(bz)
      d.add(bnx)
      d.add(bny)
      d.add(bnz)
      d.add(bu)
      d.add(bv)
      d.add(cx)
      d.add(cy)
      d.add(cz)
      d.add(cnx)
      d.add(cny)
      d.add(cnz)
      d.add(cu)
      d.add(cv)
      triFaces.add(currentFace)
      n++
    }
    fun quad(ax: Float, ay: Float, az: Float, anx: Float, any: Float, anz: Float, au: Float, av: Float, bx: Float, by: Float, bz: Float, bnx: Float, bny: Float, bnz: Float, bu: Float, bv: Float, cx: Float, cy: Float, cz: Float, cnx: Float, cny: Float, cnz: Float, cu: Float, cv: Float, dx: Float, dy: Float, dz: Float, dnx: Float, dny: Float, dnz: Float, du: Float, dv: Float) {
      tri(ax, ay, az, anx, any, anz, au, av, bx, by, bz, bnx, bny, bnz, bu, bv, cx, cy, cz, cnx, cny, cnz, cu, cv)
      tri(ax, ay, az, anx, any, anz, au, av, cx, cy, cz, cnx, cny, cnz, cu, cv, dx, dy, dz, dnx, dny, dnz, du, dv)
    }
  }
  private fun capFan(s: Soup, ring: List<FloatArray>, flip: Boolean, cu: Float, cv: Float) {
    if (ring.size < 3) return
    var cx = 0f
    var cy = 0f
    var cz = 0f
    for (p in ring) {
      cx += p[0]
      cy += p[1]
      cz += p[2]
    }
    cx /= ring.size
    cy /= ring.size
    cz /= ring.size
    var nx = 0f
    var ny = 0f
    var nz = 0f
    val a = ring[0]
    val b = ring[1]
    val c = ring[2]
    val ux = b[0] - a[0]
    val uy = b[1] - a[1]
    val uz = b[2] - a[2]
    val vx = c[0] - a[0]
    val vy = c[1] - a[1]
    val vz = c[2] - a[2]
    nx = uy * vz - uz * vy
    ny = uz * vx - ux * vz
    nz = ux * vy - uy * vx
    val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-9f)
    nx /= len
    ny /= len
    nz /= len
    if (flip) {
      nx = -nx
      ny = -ny
      nz = -nz
    }
    var i = 0
    while (i < ring.size) {
      val p0 = ring[i]
      val p1 = ring[(i + 1) % ring.size]
      // 7.82 C9: UV planar (x+0.5, y+0.5) como capRingWithHole, no
      // (i/size, t): con UV en abanico la textura salía en rayas
      // radiales desde el centro hasta el borde.
      val u0 = p0[0] + 0.5f; val v0 = p0[1] + 0.5f
      val u1 = p1[0] + 0.5f; val v1 = p1[1] + 0.5f
      if (!flip) s.tri(cx, cy, cz, nx, ny, nz, cu, cv, p0[0], p0[1], p0[2], nx, ny, nz, u0, v0, p1[0], p1[1], p1[2], nx, ny, nz, u1, v1)
      else s.tri(cx, cy, cz, nx, ny, nz, cu, cv, p1[0], p1[1], p1[2], nx, ny, nz, u1, v1, p0[0], p0[1], p0[2], nx, ny, nz, u0, v0)
      i++
    }
  }
  fun build(k: Params): Mesh? {
    try {
      if (k.path != 16 && k.path != 32 && k.path != 48 && k.path != 128) { try { nFailPath++ } catch(_: Throwable) {}; return null }
      if (k.pathEnd <= k.pathBegin + 0.001f) { try { nFailRango++ } catch(_: Throwable) {}; return null }
      if (k.profileEnd <= k.profileBegin + 0.001f) { try { nFailRango++ } catch(_: Throwable) {}; return null }
      // Linear prims and flexible prims use a straight extrusion here.
      // Flexible deformation is driven dynamically by the viewer; until that
      // simulation exists, a stable straight base is preferable to a false torus.
      if (k.path == 16 || k.path == 128) return buildStraight(k)
      return buildCircular(k)
    } catch (_: Throwable) {
      return null
    }
  }
  private fun buildStraight(k: Params): Mesh? {
    val n = 20
    val profClosed = k.prof != 5
    var outer = baseLoop(k.prof, 0, n)
    outer = trimLoop(outer, profClosed, k.profileBegin, k.profileEnd, n)
    if (outer.size < 3) { try { nFailGeo++ } catch(_: Throwable) {}; return null }
    val hollowOn = k.profileHollow > 0.001f
    var inner = mutableListOf<V2>()
    if (hollowOn) {
      var hole = baseLoop(k.prof, k.hole, n)
      val hs = (1f - k.profileHollow * 0.5f).coerceIn(0.05f, 1f)
      var i = 0
      while (i < hole.size) {
        hole[i] = V2(hole[i].x * hs, hole[i].y * hs)
        i++
      }
      hole = trimLoop(hole, k.hole == 0 && k.prof != 5, k.profileBegin, k.profileEnd, n)
      if (hole.size >= 3) inner = hole
    }
    val outerOpen = k.profileBegin > 0.001f || k.profileEnd < 0.999f
    val steps = if (k.pathTwist != 0f || k.pathTwistBegin != 0f) 12 else 1
    val s = Soup()
    var si = 0
    val rings = mutableListOf<List<FloatArray>>()
    while (si <= steps) {
      val t = si.toFloat() / steps
      val tt = k.pathBegin + (k.pathEnd - k.pathBegin) * t
      val z = -0.5f + tt
      val tapX = (1f - k.pathTaperX * t).coerceAtLeast(0.02f)
      val tapY = (1f - k.pathTaperY * t).coerceAtLeast(0.02f)
      val ang = (k.pathTwistBegin + t * (k.pathTwist - k.pathTwistBegin)) * 2f * PI.toFloat()
      val ca = cos(ang)
      val sa = sin(ang)
      val shx = k.pathShearX * t
      val shy = k.pathShearY * t
      val ring = mutableListOf<FloatArray>()
      val on = loopNormals(outer, !outerOpen)
      var i = 0
      while (i < outer.size) {
        val p = outer[i]
        var lx = p.x * tapX + shx
        var ly = p.y * tapY + shy
        val rx = lx * ca - ly * sa
        val ry = lx * sa + ly * ca
        val nn = on[i]
        var lnx = nn.x * tapX
        var lny = nn.y * tapY
        val rnx = lnx * ca - lny * sa
        val rny = lnx * sa + lny * ca
        val rl = sqrt(rnx * rnx + rny * rny).coerceAtLeast(1e-6f)
        ring.add(floatArrayOf(rx, ry, z, rnx / rl, rny / rl, 0f, i.toFloat() / outer.size, t))
        i++
      }
      rings.add(ring)
      si++
    }
    val outerFaceCount = when (k.prof) {
      1 -> 4
      2, 3, 4 -> 3
      else -> 1
    }
    val hollowFace = outerFaceCount + 1
    val bottomFace = if (inner.isNotEmpty()) hollowFace + 1 else outerFaceCount + 1
    var i = 0
    while (i < outer.size) {
      val j = (i + 1) % outer.size
      if (outerOpen && j == 0) break
      s.beginFace(if (outerFaceCount == 1) 1 else (i % outerFaceCount) + 1)
      // 7.82 C8: UV por cara completa en perfiles planos (caja/prisma):
      // cada lado muestra la textura entera (u 0..1). En perfiles curvos
      // la textura envuelve el loop (u = i/n); el segmento de cierre va
      // a u=1 para no muestrear el último lado al revés.
      val flatU = outerFaceCount > 1
      val u0 = if (flatU) 0f else i.toFloat() / outer.size
      val u1 = if (flatU) 1f else if (j == 0) 1f else j.toFloat() / outer.size
      var si2 = 0
      while (si2 < steps) {
        val r0 = rings[si2]
        val r1 = rings[si2 + 1]
        val a0 = r0[i]
        val a1 = r0[j]
        val b0 = r1[i]
        val b1 = r1[j]
        s.quad(a0[0], a0[1], a0[2], a0[3], a0[4], 0f, u0, a0[7], a1[0], a1[1], a1[2], a1[3], a1[4], 0f, u1, a1[7], b1[0], b1[1], b1[2], b1[3], b1[4], 0f, u1, b1[7], b0[0], b0[1], b0[2], b0[3], b0[4], 0f, u0, b0[7])
        si2++
      }
      i++
    }
    if (inner.isNotEmpty()) {
      s.beginFace(hollowFace)
      val irings = mutableListOf<List<FloatArray>>()
      var si3 = 0
      while (si3 <= steps) {
        val t = si3.toFloat() / steps
        val t2 = rings[si3]
        val z = t2[0][2]
        val tapX = (1f - k.pathTaperX * t).coerceAtLeast(0.02f)
        val tapY = (1f - k.pathTaperY * t).coerceAtLeast(0.02f)
        val ang = (k.pathTwistBegin + t * (k.pathTwist - k.pathTwistBegin)) * 2f * PI.toFloat()
        val ca = cos(ang)
        val sa = sin(ang)
        val shx = k.pathShearX * t
        val shy = k.pathShearY * t
        val ring = mutableListOf<FloatArray>()
        val on2 = loopNormals(inner, true)
        var ii = 0
        while (ii < inner.size) {
          val p = inner[ii]
          val lx = p.x * tapX + shx
          val ly = p.y * tapY + shy
          val rx = lx * ca - ly * sa
          val ry = lx * sa + ly * ca
          val nn = on2[ii]
          val rnx = -(nn.x * ca - nn.y * sa)
          val rny = -(nn.x * sa + nn.y * ca)
          ring.add(floatArrayOf(rx, ry, z, rnx, rny, 0f, ii.toFloat() / inner.size, t))
          ii++
        }
        irings.add(ring)
        si3++
      }
      // 7.82 C8: igual que los lados exteriores (UV por cara en huecos
      // planos; envolvente en huecos curvos).
      val innerFlat = (k.hole == 32 || k.hole == 48) || (k.hole == 0 && k.prof in 1..4)
      var ii = 0
      while (ii < inner.size) {
        val jj = (ii + 1) % inner.size
        val u0 = if (innerFlat) 0f else ii.toFloat() / inner.size
        val u1 = if (innerFlat) 1f else if (jj == 0) 1f else jj.toFloat() / inner.size
        var si4 = 0
        while (si4 < steps) {
          val r0 = irings[si4]
          val r1 = irings[si4 + 1]
          s.quad(r0[ii][0], r0[ii][1], r0[ii][2], r0[ii][3], r0[ii][4], 0f, u0, r0[ii][7], r0[jj][0], r0[jj][1], r0[jj][2], r0[jj][3], r0[jj][4], 0f, u1, r0[jj][7], r1[jj][0], r1[jj][1], r1[jj][2], r1[jj][3], r1[jj][4], 0f, u1, r1[jj][7], r1[ii][0], r1[ii][1], r1[ii][2], r1[ii][3], r1[ii][4], 0f, u0, r1[ii][7])
          si4++
        }
        ii++
      }
      s.beginFace(bottomFace)
      capRingWithHole(s, rings[0], irings[0], true)
      s.beginFace(0)
      capRingWithHole(s, rings[steps], irings[steps], false)
    } else {
      s.beginFace(bottomFace)
      capFan(s, rings[0].map { floatArrayOf(it[0], it[1], it[2], it[6], it[7]) }, true, 0.5f, 0.5f)
      capFan(s, rings[steps].map { floatArrayOf(it[0], it[1], it[2], it[6], it[7]) }, false, 0.5f, 0.5f)
    }
    if (outerOpen) {
      s.beginFace(bottomFace + 1)
      closeProfileCut(s, rings, 0, true)
      s.beginFace(bottomFace + 2)
      closeProfileCut(s, rings, outer.size - 1, false)
    }
    return soupToMesh(s)
  }
  private fun capRingWithHole(s: Soup, outer: List<FloatArray>, inner: List<FloatArray>, flip: Boolean) {
    val nz = if (flip) -1f else 1f
    var i = 0
    while (i < outer.size) {
      val j = (i + 1) % outer.size
      val k = (i * inner.size / outer.size) % inner.size
      val l = ((i + 1) * inner.size / outer.size) % inner.size
      val a = outer[i]
      val b = outer[j]
      val c = inner[l]
      val d = inner[k]
      if (!flip) s.quad(a[0], a[1], a[2], 0f, 0f, nz, a[0] + 0.5f, a[1] + 0.5f, b[0], b[1], b[2], 0f, 0f, nz, b[0] + 0.5f, b[1] + 0.5f, c[0], c[1], c[2], 0f, 0f, nz, c[0] + 0.5f, c[1] + 0.5f, d[0], d[1], d[2], 0f, 0f, nz, d[0] + 0.5f, d[1] + 0.5f)
      else s.quad(a[0], a[1], a[2], 0f, 0f, nz, a[0] + 0.5f, a[1] + 0.5f, d[0], d[1], d[2], 0f, 0f, nz, d[0] + 0.5f, d[1] + 0.5f, c[0], c[1], c[2], 0f, 0f, nz, c[0] + 0.5f, c[1] + 0.5f, b[0], b[1], b[2], 0f, 0f, nz, b[0] + 0.5f, b[1] + 0.5f)
      i++
    }
  }
  private fun closeProfileCut(s: Soup, rings: List<List<FloatArray>>, idx: Int, first: Boolean) {
    var si = 0
    while (si < rings.size - 1) {
      val r0 = rings[si]
      val r1 = rings[si + 1]
      val a = r0[idx]
      val b = r1[idx]
      val anx = if (first) -1f else 1f
      s.quad(a[0], a[1], a[2], anx, 0f, 0f, 0f, a[7], b[0], b[1], b[2], anx, 0f, 0f, 0f, b[7], b[0] + 0.01f, b[1], b[2], anx, 0f, 0f, 1f, b[7], a[0] + 0.01f, a[1], a[2], anx, 0f, 0f, 1f, a[7])
      si++
    }
  }
  private fun buildCircular(k: Params): Mesh? {
    val n = 18
    val isSphere = k.prof == 5
    var outer = baseLoop(k.prof, 0, n)
    val profClosed = k.prof != 5
    outer = trimLoop(outer, profClosed, k.profileBegin, k.profileEnd, n)
    if (outer.size < 2) { try { nFailGeo++ } catch(_: Throwable) {}; return null }
    val hollowOn = k.profileHollow > 0.001f && !isSphere
    var inner = mutableListOf<V2>()
    if (hollowOn) {
      var hole = baseLoop(k.prof, k.hole, n)
      val hs = (1f - k.profileHollow * 0.5f).coerceIn(0.05f, 1f)
      var i = 0
      while (i < hole.size) {
        hole[i] = V2(hole[i].x * hs, hole[i].y * hs)
        i++
      }
      hole = trimLoop(hole, true, k.profileBegin, k.profileEnd, n)
      if (hole.size >= 3) inner = hole
    }
    val steps = 24
    val s = Soup()
    val hx = k.pathScaleX.coerceIn(0f, 1f)
    val hy = k.pathScaleY.coerceIn(0f, 1f)
    val ringR: Float
    val kRad: Float
    val kVert: Float
    if (isSphere) {
      ringR = 0f
      kRad = 1f
      kVert = 1f
    } else {
      kRad = ((1f - hx) / 2f).coerceAtLeast(0.01f)
      ringR = 0.5f - 0.5f * kRad
      kVert = ((1f - hy) / 2f).coerceIn(0.02f, 0.5f)
    }
    val on = loopNormals(outer, profClosed && k.profileBegin <= 0.001f && k.profileEnd >= 0.999f)
    var si = 0
    val rings = mutableListOf<List<FloatArray>>()
    while (si <= steps) {
      val t = si.toFloat() / steps
      val tt = k.pathBegin + (k.pathEnd - k.pathBegin) * t
      val a = tt * 2f * PI.toFloat()
      val ca = cos(a)
      val sa = sin(a)
      // 7.82 C10: el giro extra es revolutions-1, no revolutions: un
      // torus normal (rev=1.0) no debe retorcerse ninguna vuelta extra
      // (la vuelta del camino ya es la revolución base).
      val spin = (k.pathTwistBegin + t * (k.pathTwist - k.pathTwistBegin) + (k.pathRevolutions - 1f) * t) * 2f * PI.toFloat()
      val cs = cos(spin)
      val ss = sin(spin)
      val rr = ringR + k.pathRadiusOffset * 0.25f
      val tang = k.pathSkew * 0.5f * (t - 0.5f)
      val ring = mutableListOf<FloatArray>()
      var i = 0
      while (i < outer.size) {
        val p = outer[i]
        val pu = p.x * kRad
        var pv = p.y * kVert
        val su = pu * cs - pv * ss
        val sv = pu * ss + pv * cs
        val rad = rr + su
        val x = rad * ca - tang * sa
        val y = rad * sa + tang * ca
        val z = sv
        val nn = on[i]
        var nu = nn.x * cs - nn.y * ss
        var nv = nn.x * ss + nn.y * cs
        var nx = nu * ca
        var ny = nu * sa
        var nz = nv
        val nl = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        ring.add(floatArrayOf(x, y, z, nx / nl, ny / nl, nz / nl, i.toFloat() / outer.size, t))
        i++
      }
      rings.add(ring)
      si++
    }
    val closed = k.pathBegin <= 0.001f && k.pathEnd >= 0.999f
    // Caras oficiales toro/tubo/esfera (wiki Face): sin corte el outside
    // es la cara 0; con corte, 0=cut-end, 1=outside, 2=cut-begin. Antes la
    // pared salia con la cara inicial del Soup (1): textura y repeat de la
    // cara vecina (enorme donde la 0 lleva repeticion y la 1 no).
    s.beginFace(if (closed) 0 else 1)
    val outerFaceCount = when (k.prof) {
      1 -> 4
      2, 3, 4 -> 3
      else -> 1
    }
    var i = 0
    while (i < outer.size) {
      val j = (i + 1) % outer.size
      if (profClosed && j == 0 && (k.profileBegin > 0.001f || k.profileEnd < 0.999f)) {
        i++
        continue
      }
      if (!profClosed && j == 0) {
        i++
        continue
      }
      // 7.82 C8: UV por cara completa en perfiles planos (tubo/prisma);
      // envolvente 0..1 en perfiles curvos (ver buildStraight).
      val flatU = outerFaceCount > 1
      val u0 = if (flatU) 0f else i.toFloat() / outer.size
      val u1 = if (flatU) 1f else if (j == 0) 1f else j.toFloat() / outer.size
      var si2 = 0
      while (si2 < steps) {
        val r0 = rings[si2]
        // Closed circular paths use the duplicated terminal ring. Open paths
        // must connect consecutive rings only and must never wrap back to ring 0.
        val r1 = if (closed) rings[(si2 + 1) % rings.size] else rings[si2 + 1]
        val a0 = r0[i]
        val a1 = r0[j]
        val b0 = r1[i]
        val b1 = r1[j]
        s.quad(a0[0], a0[1], a0[2], a0[3], a0[4], a0[5], u0, a0[7], a1[0], a1[1], a1[2], a1[3], a1[4], a1[5], u1, a1[7], b1[0], b1[1], b1[2], b1[3], b1[4], b1[5], u1, b1[7], b0[0], b0[1], b0[2], b0[3], b0[4], b0[5], u0, b0[7])
        si2++
      }
      i++
    }
    if (!closed) {
      s.beginFace(2)
      capFan(s, rings[0].map { floatArrayOf(it[0], it[1], it[2], it[6], it[7]) }, true, 0.5f, 0.5f)
      s.beginFace(0)
      capFan(s, rings[steps].map { floatArrayOf(it[0], it[1], it[2], it[6], it[7]) }, false, 0.5f, 0.5f)
    }
    return soupToMesh(s)
  }
  private fun toRendererSpace(srcMesh: Mesh): Mesh {
    val src = srcMesh.buf.duplicate()
    src.position(0)
    // 8.21: buffers GL siempre directos (regla Adreno: nada de wrap()).
    val out = ByteBuffer.allocateDirect(srcMesh.count * 8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    repeat(srcMesh.count) {
      val x = src.get(); val y = src.get(); val z = src.get()
      val nx = src.get(); val ny = src.get(); val nz = src.get()
      val u = src.get(); val v = src.get()
      // SL coordinates: X/Y horizontal, Z vertical. Renderer world: X/Z horizontal, Y vertical.
      // MeshAssets uses the same basis conversion: (x, y, z, nx, ny, nz) -> (x, z, -y, nx, nz, -ny).
      out.put(x).put(z).put(-y)
      out.put(nx).put(nz).put(-ny)
      out.put(u).put(v)
    }
    out.position(0)
    return Mesh(out, srcMesh.count, srcMesh.faceRanges)
  }
  private fun soupToMesh(s: Soup): Mesh? {
    if (s.n == 0) { try { nFailGeo++ } catch(_: Throwable) {}; return null }
    if (s.n > 20000) { try { nFailGeo++ } catch(_: Throwable) {}; return null }
    // 8.21: buffers GL siempre directos (regla Adreno: nada de wrap()).
    val bb = ByteBuffer.allocateDirect(s.d.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    for (v in s.d) bb.put(v)
    bb.position(0)
    val ranges = mutableListOf<FaceRange>()
    if (s.triFaces.size == s.n) {
      var triStart = 0
      while (triStart < s.triFaces.size) {
        val face = s.triFaces[triStart]
        var triEnd = triStart + 1
        while (triEnd < s.triFaces.size && s.triFaces[triEnd] == face) triEnd++
        ranges.add(FaceRange(face, triStart * 3, (triEnd - triStart) * 3))
        triStart = triEnd
      }
    }
    return Mesh(bb, s.n * 3, ranges)
  }
}
