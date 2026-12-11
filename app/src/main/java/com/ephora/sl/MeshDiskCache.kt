package com.ephora.sl

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 8.02 — Caché de mallas 3D en DISCO (persiste entre sesiones).
 *
 * Qué guarda: cada MeshAssets.Mesh ya desempaquetado (FloatBuffers
 * listos para el renderer), en binario directo: nº de caras (Int) y
 * por cara vertexCount (Int, -1 si la cara es null) + bytes crudos del
 * FloatBuffer (vertexCount * 8 * 4 bytes: 3 pos + 3 normal + 2 uv).
 *
 * En la próxima sesión, MeshAssets.fetchAndDecode lo consulta antes de
 * tocar la red: ni descarga ni descomprime de nuevo.
 *
 * 8.03 — Dónde guarda: subcarpeta `meshes` junto al directorio activo
 * de TexDiskCache (o `cacheDir/meshes` como respaldo si la caché de
 * texturas usa carpeta SAF elegida por el usuario o aún no hay
 * contexto). Sin selector en la UI y sin permisos extra: la primera
 * vez migra lo que hubiera en el `cacheDir/mesh_cache` de la 8.02.
 *
 * Disciplina: LRU por lastModified con tope de 150 MB. Nunca lanza.
 */
object MeshDiskCache {
  private const val MAX_DIR_BYTES = 150L * 1024L * 1024L
  private const val MAX_FILE_BYTES = 32L * 1024L * 1024L
  private const val FLOATS_PER_VERT = 8
  private const val MAX_FACES = 1024
  // 8.09: versión del formato en disco (8.07 cambió el orden de LOD a
  // high primero; 8.09 añade el flag hasSkin; 8.13 quita la
  // multiplicación por NormalizedScale como el visor oficial;
  // 8.15 añade el skinning riggeado por cara (paleta + buffers);
  // 8.16 rota las normales con bind_shape (sombreado de la ropa);
  // 8.20 guarda bind_shape_matrix por malla y NO hornea bind_shape
  // en vértices/normales (el shader la aplica vía uBindShapeMatrix,
  // como Lumiya): las mallas 8.02-8.19 se purgan y re-evalúan solas.
  // Qué guarda (8.20): nº de caras (Int), flag hasSkin (Int), flag
  // bindShape (Int 0/1) + 16 floats si 1, y por cara: vertexCount
  // (Int, -1 si null), bytes del FloatBuffer (vertexCount*8*4), flag
  // skin (Int 0/1) y si 1: nº de paleta (Int), huesos (Int[]),
  // corr (Float[]) e idx/wgt (Float[] de vertexCount*2).
  private const val FILE_PREFIX = "v7_"

  @Volatile private var appCtx: Context? = null
  @Volatile private var migratedOnce = false
  @Volatile var diskHits = 0L
    private set
  @Volatile var diskPuts = 0L
    private set
  @Volatile private var lastError = "-"

  /** Llamar al arrancar (junto a TexDiskCache.refresh). */
  fun init(ctx: Context?) {
    try { if (ctx != null) appCtx = ctx.applicationContext } catch (_: Throwable) {}
  }

  private fun dir(): File? {
    return try {
      val ctx = appCtx ?: return null
      // 8.03: `meshes` junto al directorio activo de texturas
      // (cacheDir/textures en modo interno -> cacheDir/meshes); con
      // carpeta SAF o sin dato, el mismo respaldo cacheDir/meshes
      // (las mallas son caché pura: sin permisos extra ni SAF).
      val active = try { TexDiskCache.activeFileDir() } catch (_: Throwable) { null }
      val parent = try { active?.parentFile } catch (_: Throwable) { null }
      val d = if (parent != null) File(parent, "meshes") else File(ctx.cacheDir, "meshes")
      try { d.mkdirs() } catch (_: Throwable) {}
      try { migrateLegacy(ctx, d) } catch (_: Throwable) {}
      d
    } catch (_: Throwable) { null }
  }

  // 8.03: la 8.02 guardaba en cacheDir/mesh_cache (ver 8.07: ya no se
  // migra contenido, se purga por cambio de formato).
  // 8.07: el orden de LOD cambió (high primero): las mallas en disco
  // de la 8.02-8.08 usan el impostor de medium_lod o no traen hasSkin
  // (8.09) y deben regenerarse. 8.13: sin NormalizedScale (como el
  // oficial): las 8.02-8.12 salen gigantes. 8.15: skin riggeado por
  // cara: las 8.02-8.14 no lo traen. 8.16: normales con bind_shape:
  // las 8.02-8.15 sombrean mal la ropa. 8.20: bind_shape en shader
  // (sin horneado) + bind_shape_matrix por malla: las 8.02-8.19 se
  // regeneran solas. Se borran los .mesh sin prefijo vigente del
  // destino y todo el mesh_cache viejo (caché pura: se re-descarga).
  private fun migrateLegacy(ctx: Context, dst: File) {
    if (migratedOnce) return
    migratedOnce = true
    try {
      for (f in dst.listFiles() ?: emptyArray()) {
        try { if (f.isFile && f.name.endsWith(".mesh") && !f.name.startsWith(FILE_PREFIX)) f.delete() } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    val legacy = try { File(ctx.cacheDir, "mesh_cache") } catch (_: Throwable) { return }
    if (legacy.absolutePath == dst.absolutePath) return
    try {
      for (f in legacy.listFiles() ?: emptyArray()) {
        try { if (f.isFile && f.name.endsWith(".mesh")) f.delete() } catch (_: Throwable) {}
      }
      if ((legacy.listFiles()?.size ?: 1) == 0) legacy.delete()
    } catch (_: Throwable) {}
  }

  private fun safeKey(id: String): String? {
    return try {
      val key = id.lowercase().replace(Regex("[^0-9a-f-]"), "")
      if (key.length < 8) null else key
    } catch (_: Throwable) { null }
  }

  fun get(id: String): MeshAssets.Mesh? {
    val key = safeKey(id) ?: return null
    return try {
      val d = dir() ?: return null
      val f = File(d, FILE_PREFIX + key + ".mesh")
      if (!f.exists()) return null
      if (f.length() <= 8L || f.length() > MAX_FILE_BYTES) return null
      val bytes = try { f.readBytes() } catch (_: Throwable) { return null }
      val mesh = try { decode(bytes) } catch (_: Throwable) { null }
      if (mesh == null) {
        try { f.delete() } catch (_: Throwable) {}
        return null
      }
      try { f.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) {}
      diskHits++
      mesh
    } catch (_: Throwable) { null }
  }

  private fun decode(bytes: ByteArray): MeshAssets.Mesh? {
    if (bytes.size < 8) return null
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val faces = bb.int
    if (faces < 0 || faces > MAX_FACES) return null
    // 8.09: flag hasSkin (0/1) tras el nº de caras.
    val skinFlag = bb.int
    if (skinFlag != 0 && skinFlag != 1) return null
    // 8.20: bind_shape_matrix por malla (flag 0/1 + 16 floats si 1).
    var meshBind: FloatArray? = null
    if (bb.remaining() < 4) return null
    val bindFlag = bb.int
    if (bindFlag != 0 && bindFlag != 1) return null
    if (bindFlag == 1) {
      if (bb.remaining() < 16 * 4) return null
      meshBind = FloatArray(16) { bb.float }
    }
    val out = ArrayList<MeshAssets.Face?>(faces)
    var totalVerts = 0
    for (i in 0 until faces) {
      if (bb.remaining() < 4) return null
      val vc = bb.int
      if (vc == -1) {
        out.add(null)
        continue
      }
      if (vc <= 0 || vc > 120000) return null
      val need = vc.toLong() * FLOATS_PER_VERT.toLong() * 4L
      if (need > bb.remaining().toLong()) return null
      totalVerts += vc
      if (totalVerts > 350000) return null
      val raw = ByteArray(need.toInt())
      try { bb.get(raw) } catch (_: Throwable) { return null }
      val nb = ByteBuffer.allocateDirect(raw.size).order(ByteOrder.nativeOrder())
      try { nb.put(raw) } catch (_: Throwable) { return null }
      nb.flip()
      // 8.15: skin riggeado (0 = sin skin).
      var fSkin: AvatarSkinWeights.SkinnedBuffers? = null
      var fBones: IntArray? = null
      var fCorr: FloatArray? = null
      if (bb.remaining() < 4) return null
      val hasFaceSkin = bb.int
      if (hasFaceSkin != 0 && hasFaceSkin != 1) return null
      if (hasFaceSkin == 1) {
        if (bb.remaining() < 4) return null
        val nP = bb.int
        if (nP <= 0 || nP > AvatarSkinning.MAX_BONES) return null
        if (bb.remaining() < nP * 4 + nP * 16 * 4 + vc * 2 * 4 + vc * 2 * 4) return null
        val bones = IntArray(nP) { bb.int }
        val corr = FloatArray(nP * 16)
        for (k in corr.indices) corr[k] = bb.float
        val idxRaw = ByteArray(vc * 2 * 4)
        try { bb.get(idxRaw) } catch (_: Throwable) { return null }
        val wgtRaw = ByteArray(vc * 2 * 4)
        try { bb.get(wgtRaw) } catch (_: Throwable) { return null }
        val ib2 = ByteBuffer.allocateDirect(idxRaw.size).order(ByteOrder.nativeOrder())
        try { ib2.put(idxRaw) } catch (_: Throwable) { return null }
        ib2.flip()
        val wb2 = ByteBuffer.allocateDirect(wgtRaw.size).order(ByteOrder.nativeOrder())
        try { wb2.put(wgtRaw) } catch (_: Throwable) { return null }
        wb2.flip()
        fBones = bones
        fCorr = corr
        fSkin = AvatarSkinWeights.SkinnedBuffers(ib2.asFloatBuffer(), wb2.asFloatBuffer(), vc)
      }
      out.add(MeshAssets.Face(nb.asFloatBuffer(), vc, fSkin, fBones, fCorr))
    }
    if (out.none { it != null }) return null
    return MeshAssets.Mesh(out, skinFlag == 1, meshBind)
  }

  fun put(id: String, mesh: MeshAssets.Mesh) {
    val key = safeKey(id) ?: return
    try {
      val d = dir() ?: return
      val bytes = try { encode(mesh) } catch (_: Throwable) { return }
      if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES) return
      val f = File(d, FILE_PREFIX + key + ".mesh")
      try { f.writeBytes(bytes) } catch (e: Throwable) {
        lastError = e.javaClass.simpleName
        return
      }
      try { f.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) {}
      diskPuts++
      prune(d)
    } catch (_: Throwable) {}
  }

  private fun encode(mesh: MeshAssets.Mesh): ByteArray {
    val faces = mesh.faces
    if (faces.isEmpty() || faces.size > MAX_FACES) return ByteArray(0)
    var total = 8L // 8.09: 4 del nº de caras + 4 del flag hasSkin
    total += 4L // 8.20: flag bindShape
    val meshBind = mesh.bindShape
    val bindOk = meshBind != null && meshBind.size == 16
    if (bindOk) total += 16L * 4L
    for (f in faces) {
      total += 4L
      if (f != null) {
        if (f.vertexCount <= 0 || f.vertexCount > 120000) return ByteArray(0)
        total += f.vertexCount.toLong() * FLOATS_PER_VERT.toLong() * 4L
        // 8.15: flag skin + paleta + corr + idx + wgt.
        total += 4L
        if (f.skin != null && f.skinBones != null && f.skinCorr != null) {
          val nP = f.skinBones.size
          if (nP <= 0 || nP > AvatarSkinning.MAX_BONES) return ByteArray(0)
          if (f.skinCorr.size != nP * 16) return ByteArray(0)
          total += 4L + nP.toLong() * 4L + nP.toLong() * 16L * 4L +
            f.vertexCount.toLong() * 2L * 4L * 2L
        }
        if (total > MAX_FILE_BYTES) return ByteArray(0)
      }
    }
    val bb = ByteBuffer.allocate(total.toInt()).order(ByteOrder.LITTLE_ENDIAN)
    bb.putInt(faces.size)
    bb.putInt(if (mesh.hasSkin) 1 else 0) // 8.09
    // 8.20: bind_shape_matrix por malla.
    if (bindOk) {
      bb.putInt(1)
      for (f in meshBind!!) bb.putFloat(f)
    } else {
      bb.putInt(0)
    }
    for (f in faces) {
      if (f == null) {
        bb.putInt(-1)
        continue
      }
      bb.putInt(f.vertexCount)
      val dup = try { f.vertices.duplicate() } catch (_: Throwable) { return ByteArray(0) }
      try { dup.rewind() } catch (_: Throwable) { return ByteArray(0) }
      val expect = f.vertexCount * FLOATS_PER_VERT
      if (dup.remaining() < expect) return ByteArray(0)
      var i = 0
      while (i < expect) {
        try { bb.putFloat(dup.get()) } catch (_: Throwable) { return ByteArray(0) }
        i++
      }
      // 8.15: skin riggeado por cara.
      val sk = f.skin
      val skB = f.skinBones
      val skC = f.skinCorr
      if (sk != null && skB != null && skC != null && skB.isNotEmpty()) {
        bb.putInt(1)
        bb.putInt(skB.size)
        for (b in skB) bb.putInt(b)
        for (c in skC) bb.putFloat(c)
        val di = try { sk.indices.duplicate() } catch (_: Throwable) { return ByteArray(0) }
        try { di.rewind() } catch (_: Throwable) { return ByteArray(0) }
        val wi = try { sk.weights.duplicate() } catch (_: Throwable) { return ByteArray(0) }
        try { wi.rewind() } catch (_: Throwable) { return ByteArray(0) }
        val expectSW = f.vertexCount * 2
        if (di.remaining() < expectSW || wi.remaining() < expectSW) return ByteArray(0)
        var k = 0
        while (k < expectSW) {
          try { bb.putFloat(di.get()) } catch (_: Throwable) { return ByteArray(0) }
          k++
        }
        k = 0
        while (k < expectSW) {
          try { bb.putFloat(wi.get()) } catch (_: Throwable) { return ByteArray(0) }
          k++
        }
      } else {
        bb.putInt(0)
      }
    }
    return bb.array()
  }

  private fun prune(d: File) {
    try {
      val files = try { d.listFiles() } catch (_: Throwable) { null } ?: return
      var total = 0L
      for (f in files) total += try { f.length() } catch (_: Throwable) { 0L }
      if (total <= MAX_DIR_BYTES) return
      val ordered = try { files.sortedBy { it.lastModified() } } catch (_: Throwable) { return }
      for (f in ordered) {
        if (total <= MAX_DIR_BYTES) break
        val len = try { f.length() } catch (_: Throwable) { 0L }
        try { if (f.delete()) total -= len } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }

  fun shortStats(): String {
    return try { "hits=" + diskHits + " puestos=" + diskPuts + " err=" + lastError } catch (_: Throwable) { "err" }
  }

  fun statusLine(): String {
    return try {
      val d = dir()
      var total = 0L
      var n = 0
      if (d != null) {
        try {
          for (f in d.listFiles() ?: emptyArray()) {
            n++
            total += f.length()
          }
        } catch (_: Throwable) {}
      }
      "MESH-DISK dir=cacheDir/meshes usadasMB=" + "%.1f".format(total.toDouble() / 1048576.0) + " topeMB=150 n=" + n + " " + shortStats()
    } catch (_: Throwable) { "MESH-DISK error" }
  }
}
