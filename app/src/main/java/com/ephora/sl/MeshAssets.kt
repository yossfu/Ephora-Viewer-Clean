package com.ephora.sl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/** Fetches Second Life mesh LODs through the region GetMesh2 cap and expands them for GLES. */
object MeshAssets {
  data class Face(
    val vertices: FloatBuffer,
    val vertexCount: Int,
    // 8.15: skinning riggeado (ropa/pelo mesh). skin usa índices COMPACTOS
    // de paleta (como AvatarSkinWeights.makeBuffers); skinBones[p] = hueso
    // del esqueleto; skinCorr[p] = bindMundo*invBindMesh precalculada.
    // Cara sin pesos o con paleta > 52 huesos: todo null (vía rígida).
    val skin: AvatarSkinWeights.SkinnedBuffers? = null,
    val skinBones: IntArray? = null,
    val skinCorr: FloatArray? = null
  )
  // 8.09: hasSkin = el header LLSD trae sección "skin" (Animesh de mundo
  // o Rigged Mesh de avatar): los vértices ya vienen en metros reales.
  // 8.20: bindShape = bind_shape_matrix del header skin (16 floats
  // column-major) o null si es identidad/ausente: NO se hornea en los
  // vértices (como Lumiya); el shader la aplica vía uBindShapeMatrix.
  data class Mesh(val faces: List<Face?>, val hasSkin: Boolean = false, val bindShape: FloatArray? = null)

  private const val MAX_HEADER_BYTES = 4096
  private const val MAX_MESH_BYTES = 16 * 1024 * 1024
  private const val MAX_DECOMPRESSED_BYTES = 32 * 1024 * 1024
  // Keep enough recently-used geometry for the active region view. Visible meshes
  // are pinned separately so background requests cannot evict geometry in use.
  // 8.02: 512 (eran 256): con VBOs activos las mallas cercanas se reusan
  // al girar la cámara; el tope viejo las expulsaba y el giro las
  // re-descargaba de red.
  private const val MAX_CACHE_ENTRIES = 512
  private const val MAX_PENDING = 512
  private const val RETRY_BASE_MS = 2500L
  private const val RETRY_MAX_MS = 60000L
  private const val MAX_VERTICES_PER_FACE = 65535
  private const val MAX_EXPANDED_VERTICES = 350000

  @Volatile private var meshCap = ""
  // 7.82 C11: 3 workers de mesh (era 1 solo). Acceso bajo synchronized(lock).
  private val workers = ArrayList<Job>()
  @Volatile var requested = 0L
    private set
  @Volatile var decoded = 0L
    private set
  @Volatile var failed = 0L
    private set
  @Volatile var last = "-"
  // 8.07: PositionDomain del último LOD decodificado (diagnóstico f2825c51/2f969c77, dentro de `last`).
  @Volatile var lastPd = "-"

  private val lock = Any()
  private var wakeups = Channel<Unit>(Channel.CONFLATED)
  private val backgroundQueue = ArrayDeque<String>()
  private val visibleQueue = ArrayDeque<String>()
  private val scheduled = LinkedHashSet<String>()
  private val visible = LinkedHashSet<String>()
  private val failuresById = HashMap<String, Int>()
  private val failLast = ArrayDeque<String>()
  private val retryAt = HashMap<String, Long>()
  private val cache = LinkedHashMap<String, Mesh>(32, 0.75f, true)
  // 8.00: espejo lock-free para el hilo GL (`mesh()` tomaba `lock`,
  // que los workers retienen al decodificar/insertar). `cacheGen`
  // sube con cada inserción/evicción/limpieza: el renderer re-resuelve
  // la malla del objeto solo cuando cambia, sin locks en el caso común.
  private val fastCache = ConcurrentHashMap<String, Mesh>()
  private val fastAbsent = ConcurrentHashMap.newKeySet<String>()
  @Volatile var cacheGen = 0
    private set
  // 7.94: el Regex se compila UNA vez. Antes se compilaba en cada llamada
  // a isUuid (cientos de veces por frame desde updateVisibleMeshes): con
  // fps 4-5 el GC y la CPU del hilo GL se iban en el filtro de mallas.
  private val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
  // 7.94: último conjunto encolado y cuándo (para no patear a los workers
  // 60 veces por segundo con el mismo conjunto: un solo kick por cambio,
  //  y reintento como mucho cada 5 s para no atascar retryAt vencidos).
  private var lastEnqIds = emptyList<String>()
  private var lastEnqMs = 0L
  private val client = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .callTimeout(60, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()
  // 8.02: escrituras a disco en segundo plano (no bloquean los 3
  // workers de malla mientras serializan).
  private val diskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  fun resetSession() {
    synchronized(lock) {
      meshCap = ""
      workers.forEach { it.cancel() }
      workers.clear()
      wakeups.close()
      wakeups = Channel(Channel.CONFLATED)
      backgroundQueue.clear()
      visibleQueue.clear()
      scheduled.clear()
      visible.clear()
      failuresById.clear()
      retryAt.clear()
      try { failLast.clear() } catch(_: Throwable) {}
      cache.clear()
      // 8.00: espejo y generación (invalida la caché por objeto del GL).
      try { fastCache.clear(); fastAbsent.clear(); cacheGen++ } catch (_: Throwable) {}
      requested = 0L
      decoded = 0L
      failed = 0L
      last = "-"
      lastPd = "-"
    }
  }

  fun start(scope: CoroutineScope, capUrl: String) {
    meshCap = capUrl.trim().trimEnd('/')
    if (meshCap.isBlank()) {
      last = "sin-cap-GetMesh2"
      return
    }
    synchronized(lock) {
      if (workers.any { it.isActive }) return
      val signal = wakeups
      // 7.82 C11: 3 workers (era 1). La caché y las colas ya están bajo
      // synchronized(lock); los 3 comparten el canal de wakeups: cada
      // kick despierta a uno y el resto drena en los siguientes.
      repeat(3) {
        workers += scope.launch(Dispatchers.IO) {
          while (isActive) {
          val id = synchronized(lock) {
            when {
              visibleQueue.isNotEmpty() -> visibleQueue.removeFirst()
              backgroundQueue.isNotEmpty() -> backgroundQueue.removeFirst()
              else -> null
            }
          }
          if (id == null) {
            if (signal.receiveCatching().isClosed) break
            continue
          }
          try {
            val mesh = fetchAndDecode(id)
            synchronized(lock) {
              cache[id] = mesh
              // 8.00: espejo lock-free + generación (el hilo GL re-resuelve).
              try { fastCache[id] = mesh; fastAbsent.remove(id); cacheGen++ } catch (_: Throwable) {}
              failuresById.remove(id)
              retryAt.remove(id)
              trimCacheLocked()
            }
            // 8.02: persistir en disco en segundo plano (la próxima
            // sesión la reutiliza sin red ni descompresión).
            try { diskScope.launch { try { MeshDiskCache.put(id, mesh) } catch (_: Throwable) {} } } catch (_: Throwable) {}
            decoded++
            // 8.07: pd solo para los meshes del reporte 8.06 (dentro de `last`, sin línea nueva).
            last = "ok:$id faces=${mesh.faces.size}" + (if (id.startsWith("f2825c51") || id.startsWith("2f969c77")) " pd=$lastPd" else "")
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            synchronized(lock) {
              val failuresForId = ((failuresById[id] ?: 0) + 1).coerceAtMost(6)
              failuresById[id] = failuresForId
              val delay = (RETRY_BASE_MS shl (failuresForId - 1)).coerceAtMost(RETRY_MAX_MS)
              retryAt[id] = System.currentTimeMillis() + delay
            }
            failed++
            last = "fail:$id ${e.javaClass.simpleName}:${(e.message ?: "").take(80)}"
            try { failLast.addLast(id.take(8) + ":" + e.javaClass.simpleName + ":" + (e.message ?: "").take(48)) } catch(_: Throwable) {}
            try { while (failLast.size > 8) failLast.removeFirst() } catch(_: Throwable) {}
          } finally {
            synchronized(lock) { scheduled.remove(id) }
          }
        }
        }
      }
    }
  }

  fun request(meshId: String) {
    val id = meshId.trim().lowercase(Locale.US)
    if (!isUuid(id) || meshCap.isBlank()) return
    synchronized(lock) {
      if (enqueueLocked(id, prioritize = false)) {
        try { wakeups.trySend(Unit) } catch (_: Throwable) {}
      }
    }
  }

  /** Refresh the active set each render frame; visible misses are queued ahead of background assets. */
  fun updateVisibleMeshes(meshIds: Collection<String>) {
    val ids = meshIds.asSequence().map { it.trim().lowercase(Locale.US) }
      .filter(::isUuid).distinct().take(WorldRenderConfig.MESH_VISIBLE_WINDOW).toList()
    val nowMs = System.currentTimeMillis()
    synchronized(lock) {
      visible.clear()
      visible.addAll(ids)
      trimCacheLocked()
      if (meshCap.isBlank() || workers.none { it.isActive }) return
      // 7.94: sin re-encolar ni patear si el conjunto no cambió (el frame
      // anterior ya lo encoló; los reintentos con retryAt vencido se
      // reintentan en la re-evaluación de cada 5 s, no 60 veces por segundo).
      if (ids == lastEnqIds && nowMs - lastEnqMs < 5000L) return
      lastEnqIds = ids
      lastEnqMs = nowMs
      var kick = false
      for (id in ids) if (enqueueLocked(id, prioritize = true)) kick = true
      if (kick) {
        try { wakeups.trySend(Unit) } catch (_: Throwable) {}
      }
    }
  }

  // 7.94: devuelve true si el estado cambió (nuevo o promovido) y el
  // llamador debe patear a los workers. Ya no patea aquí dentro: el kick
  // es uno solo por lote (updateVisibleMeshes) o por petición (request).
  private fun enqueueLocked(id: String, prioritize: Boolean): Boolean {
    if (cache.containsKey(id)) return false
    if ((retryAt[id] ?: 0L) > System.currentTimeMillis()) return false
    if (workers.none { it.isActive }) return false
    if (scheduled.contains(id)) {
      if (prioritize && backgroundQueue.remove(id)) visibleQueue.addFirst(id)
      return true
    }
    if (scheduled.size >= MAX_PENDING) {
      // Make room for current geometry by dropping the oldest queued background request.
      val stale = backgroundQueue.pollLast()
      if (stale != null) scheduled.remove(stale) else return false
    }
    scheduled.add(id)
    if (prioritize) visibleQueue.addLast(id) else backgroundQueue.addLast(id)
    requested++
    return true
  }

  private fun trimCacheLocked() {
    val limit = maxOf(MAX_CACHE_ENTRIES, visible.size)
    var dropped = 0
    while (cache.size > limit) {
      val victim = cache.keys.firstOrNull { it !in visible } ?: break
      cache.remove(victim)
      // 8.00: el espejo sigue a la evicción (el hilo GL re-resuelve).
      try { fastCache.remove(victim); fastAbsent.remove(victim); dropped++ } catch (_: Throwable) {}
    }
    if (dropped > 0) { try { cacheGen++ } catch (_: Throwable) {} }
  }

  fun mesh(id: String): Mesh? = synchronized(lock) { cache[id.lowercase(Locale.US)] }

  // 8.00: lectura lock-free para el hilo GL (1.800 llamadas/frame).
  // El negativo también se memoiza: una malla ausente no toca `lock`
  // dos veces. Cualquier put/evict/reset sube `cacheGen` e invalida la
  // caché por objeto del renderer, que re-resuelve sin locks viejos.
  fun meshFast(id: String): Mesh? {
    val key = try { id.lowercase(Locale.US) } catch (_: Throwable) { return synchronized(lock) { cache[id] } }
    try { fastCache[key]?.let { return it } } catch (_: Throwable) {}
    try { if (fastAbsent.contains(key)) return null } catch (_: Throwable) {}
    return synchronized(lock) {
      val m = cache[key]
      try {
        if (m != null) { fastCache[key] = m } else { fastAbsent.add(key) }
      } catch (_: Throwable) {}
      m
    }
  }

  fun status(): String = synchronized(lock) {
    "MESH-ASSETS req=$requested decoded=$decoded failed=$failed cache=${cache.size} visible=${visible.size} pending=${scheduled.size} retry=${retryAt.size} last=$last failIds=" + failLast.joinToString(",") + " mDisk=" + MeshDiskCache.shortStats()
  }

  private fun isUuid(s: String): Boolean = s.matches(UUID_RE)

  private data class RangeResult(val code: Int, val bytes: ByteArray)

  private fun fetchRange(url: String, start: Long, length: Int): RangeResult {
    require(start >= 0 && length in 1..MAX_MESH_BYTES) { "rango-invalido" }
    val end = start + length - 1L
    val request = Request.Builder().url(url).get()
      .header("Range", "bytes=$start-$end")
      .header("Accept", "*/*")
      .header("Accept-Encoding", "identity")
      .header("User-Agent", "EPHORASL/" + BuildConfig.VERSION_NAME + " (Android)")
      .build()
    client.newCall(request).execute().use { response ->
      if (!response.isSuccessful) throw IllegalStateException("http-${response.code}")
      val body = response.body ?: throw IllegalStateException("sin-body")
      if (body.contentLength() > MAX_MESH_BYTES && response.code != 200) throw IllegalStateException("respuesta-demasiado-grande")
      val bytes = body.byteStream().use { readBounded(it, MAX_MESH_BYTES) }
      if (bytes.isEmpty() || bytes.size > MAX_MESH_BYTES) throw IllegalStateException("respuesta-demasiado-grande")
      return RangeResult(response.code, bytes)
    }
  }

  private fun fetchAndDecode(id: String): Mesh {
    // 8.02: disco primero (mallas desempaquetadas de sesiones
    // anteriores: ni HTTP ni descompresión LLSD/zlib).
    try {
      MeshDiskCache.get(id)?.let { return it }
    } catch (_: Throwable) {}
    val url = "$meshCap/?mesh_id=$id"
    val first = fetchRange(url, 0L, MAX_HEADER_BYTES)
    val headerReader = LlsdBinary(first.bytes)
    val header = headerReader.read() as? Map<*, *> ?: throw IllegalArgumentException("header-no-es-map")
    val headerSize = headerReader.position
    // 8.07: high_lod primero (muchos muebles traen en medium_lod un impostor/caja de colisión para bajar Land Impact; la geometría real está en high_lod).
    val lodNames = listOf("high_lod", "medium_lod", "low_lod", "lowest_lod")
    // 8.09: Animesh (asientos animados/NPCs) y Rigged Mesh (avatares) traen
    // sección "skin" en el header: la escala del prim es el bbox de
    // animación, no el tamaño visual de la malla.
    val hasSkin = try { header.containsKey("skin") } catch (_: Throwable) { false }
    // 8.15: joints/huesos + matrices de bind del header (ropa/pelo mesh).
    // Si el esqueleto aún no cargó, null y la cara sale sin skin (rígida).
    val skinCtx = if (hasSkin) parseSkinInfo(header) else null
    val causas = mutableListOf<String>()
    for (name in lodNames) {
      val lod = header[name] as? Map<*, *> ?: continue
      try {
        return decodeLod(url, first, headerSize, lod, hasSkin, skinCtx)
      } catch (e: Throwable) {
        try { causas.add(name.take(6) + ":" + (e.message ?: e.javaClass.simpleName)) } catch (_: Throwable) {}
      }
    }
    if (causas.isEmpty()) throw IllegalArgumentException("header-sin-lod")
    throw IllegalArgumentException(causas.joinToString(";"))
  }
  private fun decodeLod(url: String, first: RangeResult, headerSize: Int, lod: Map<*, *>, hasSkin: Boolean = false, skinCtx: SkinCtx? = null): Mesh {
    val offset = (lod["offset"] as? Number)?.toLong() ?: throw IllegalArgumentException("lod-offset")
    val size = (lod["size"] as? Number)?.toInt() ?: throw IllegalArgumentException("lod-size")
    require(offset >= 0 && size in 1..MAX_MESH_BYTES) { "lod-rango=$offset/$size" }
    val absolute = headerSize.toLong() + offset
    val lodBytes = if (first.code == 200 && first.bytes.size.toLong() >= absolute + size) {
      first.bytes.copyOfRange(absolute.toInt(), absolute.toInt() + size)
    } else {
      val response = fetchRange(url, absolute, size)
      if (response.bytes.size >= size) response.bytes.copyOfRange(0, size)
      else throw IllegalStateException("lod-incompleto=${response.bytes.size}/$size")
    }
    val inflated = inflateBounded(lodBytes)
    val faces = LlsdBinary(inflated).read() as? List<*> ?: throw IllegalArgumentException("lod-no-es-lista")
    // 8.11: diagnóstico del dominio real (reporte 8.10: sofá f2825c51
    // estirado porque el fallback [-0.5,0.5] no era su dominio): claves
    // de la cara, tipo/valor crudo de PositionDomain y skin del header.
    // Visible en MESH-ASSETS ... last=pd=... solo para f2825c51*/2f969c77*.
    try {
      val f0 = faces.firstOrNull() as? Map<*, *>
      val dom = f0?.get("PositionDomain") as? Map<*, *>
      val (mn, mx) = domMinMax(dom, 3)
      val keys = try { f0?.keys?.map { it.toString() }?.sorted()?.joinToString(",")?.take(100) } catch (_: Throwable) { "?" }
      val raw = describeRaw(f0?.get("PositionDomain"))
      lastPd = "min=" + (mn?.joinToString(",") ?: "?") + " max=" + (mx?.joinToString(",") ?: "?") +
        " keys=" + (keys ?: "?") + " pd=" + raw + " skin=" + hasSkin
    } catch (_: Throwable) { try { lastPd = "?" } catch (_: Throwable) {} }
    val decodedFaces = faces.map { face -> (face as? Map<*, *>)?.let { unpackFace(it, skinCtx) } }
    if (decodedFaces.none { it != null }) throw IllegalArgumentException("lod-sin-caras")
    if (decodedFaces.sumOf { it?.vertexCount ?: 0 } > MAX_EXPANDED_VERTICES) throw IllegalArgumentException("lod-demasiados-vertices")
    return Mesh(decodedFaces, hasSkin, skinCtx?.bindShape)
  }

  private fun inflateBounded(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(minOf(data.size * 3, 1024 * 1024))
    val input = ByteArrayInputStream(data)
    val stream = if (data.size >= 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()) {
      GZIPInputStream(input)
    } else {
      // Some compatible grids return the same LLSD payload with a zlib wrapper.
      InflaterInputStream(input)
    }
    stream.use {
      val buf = ByteArray(16 * 1024)
      var total = 0
      while (true) {
        val n = it.read(buf)
        if (n < 0) break
        total += n
        if (total > MAX_DECOMPRESSED_BYTES) throw IllegalArgumentException("lod-expandido-demasiado-grande")
        out.write(buf, 0, n)
      }
    }
    return out.toByteArray()
  }

  private fun readBounded(input: java.io.InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream(minOf(limit, 64 * 1024))
    val buf = ByteArray(16 * 1024)
    var total = 0
    while (true) {
      val n = input.read(buf)
      if (n < 0) break
      total += n
      if (total > limit) throw IllegalStateException("respuesta-demasiado-grande")
      out.write(buf, 0, n)
    }
    return out.toByteArray()
  }

  // 8.15: contexto de skinning del header SLM (sección "skin", ver
  // LLMeshSkinInfo::fromLLSD en el visor oficial). jointBones[j] = hueso
  // del esqueleto para joint_names[j]; invBind = joints*16 reales
  // column-major (identidad si no vino o no cuadra); bindShape = 16
  // reales column-major o null si es identidad/ausente.
  private data class SkinCtx(
    val jointBones: IntArray,
    val invBind: FloatArray,
    val bindShape: FloatArray?
  )

  private data class FaceSkin(
    val bufs: AvatarSkinWeights.SkinnedBuffers,
    val bones: IntArray,
    val corr: FloatArray
  )

  // 8.21: joint_names de ropa/pelo .mesh que usan nombres de puntos de
  // anclaje en vez de mBone (como MeshData.java + SLAttachmentPoint de
  // Lumiya: pointsByName antes de descartar el joint). Si boneIndex da
  // -1, se busca aquí; si tampoco está, pelvis (como antes).
  private val ATTACHMENT_JOINT_BONES = mapOf(
    "Chest" to "mChest", "Spine" to "mChest",
    "Skull" to "mHead", "Mouth" to "mHead", "Chin" to "mHead",
    "Left Ear" to "mHead", "Right Ear" to "mHead", "Nose" to "mHead",
    "Left Eyeball" to "mEyeLeft", "Right Eyeball" to "mEyeRight",
    "Pelvis" to "mPelvis", "Stomach" to "mPelvis", "Avatar Center" to "mPelvis",
    "Left Pec" to "mTorso", "Right Pec" to "mTorso",
    "Neck" to "mNeck",
    "Left Shoulder" to "mCollarLeft", "Right Shoulder" to "mCollarRight",
    "L Upper Arm" to "mShoulderLeft", "R Upper Arm" to "mShoulderRight",
    "L Forearm" to "mElbowLeft", "R Forearm" to "mElbowRight",
    "Left Hand" to "mWristLeft", "Right Hand" to "mWristRight",
    "Left Hip" to "mHipLeft", "L Upper Leg" to "mHipLeft",
    "Right Hip" to "mHipRight", "R Upper Leg" to "mHipRight",
    "L Lower Leg" to "mKneeLeft", "R Lower Leg" to "mKneeRight",
    "Left Foot" to "mFootLeft", "Right Foot" to "mFootRight"
  )

  // 8.15: extrae joint_names + inverse_bind_matrix + bind_shape_matrix.
  // null = sin skin utilizable (la malla sale por vía rígida). Nunca lanza.
  private fun parseSkinInfo(header: Map<*, *>): SkinCtx? {
    return try {
      if (!AvatarSkeleton.ready) return null
      val skin = header["skin"] as? Map<*, *> ?: return null
      val names = (skin["joint_names"] as? List<*>)?.mapNotNull {
        try { it?.toString()?.takeIf { s -> s.isNotEmpty() } } catch (_: Throwable) { null }
      } ?: return null
      if (names.isEmpty() || names.size > 512) return null
      val pelvisFb = try { AvatarSkeleton.pelvisIndex().let { if (it >= 0) it else 0 } } catch (_: Throwable) { 0 }
      val bones = IntArray(names.size) { i ->
        try {
          val b = AvatarSkeleton.boneIndex(names[i])
          if (b >= 0) b
          else {
            val mapped = ATTACHMENT_JOINT_BONES[names[i]]
            val mb = if (mapped != null) AvatarSkeleton.boneIndex(mapped) else -1
            if (mb >= 0) mb else pelvisFb
          }
        } catch (_: Throwable) { pelvisFb }
      }
      // inverse_bind_matrix: joints listas de 16 reales column-major. Si
      // falta o no cuadra, identidad (equivale a skinForPalette).
      val invList = skin["inverse_bind_matrix"] as? List<*>
      val inv = FloatArray(names.size * 16)
      var invOk = invList != null && invList.size == names.size
      if (invOk) {
        for (j in names.indices) {
          val r = try { numbers(invList!![j], 16) } catch (_: Throwable) { null }
          if (r == null) { invOk = false; break }
          for (k in 0 until 16) inv[j * 16 + k] = r[k].toFloat()
        }
      }
      if (!invOk) {
        for (j in names.indices) for (k in 0 until 16) inv[j * 16 + k] = if (k % 5 == 0) 1f else 0f
      }
      var bindShape: FloatArray? = null
      try {
        val bs = numbers(skin["bind_shape_matrix"], 16)
        if (bs != null) {
          var ident = true
          for (k in 0 until 16) {
            val e = if (k % 5 == 0) 1.0 else 0.0
            if (kotlin.math.abs(bs[k] - e) > 1e-6) { ident = false; break }
          }
          if (!ident) bindShape = FloatArray(16) { bs[it].toFloat() }
        }
      } catch (_: Throwable) { bindShape = null }
      SkinCtx(bones, inv, bindShape)
    } catch (_: Throwable) { null }
  }

  /**
   * 8.15: pesos de vértices de una cara riggeada ("Weights", formato del
   * visor oficial en llvolume.cpp: por vértice, secuencia de pares
   * U8 joint + U16 LE influencia terminada en 0xFF; influencia/65535
   * acotada a [0.001, 0.999]). Se queda con las 2 influencias mayores
   * por vértice (el shader solo soporta 2), renormalizadas, y compacta
   * los huesos a paleta (8.20: tope 52 = uJointVectors del shader; si
   * se supera, null y la cara sale por vía rígida). Los índices del buffer son COMPACTOS
   * y corr[p] = bindMundo(bone)*invBindMesh(joint) ya multiplicada.
   * 8.17: los índices joint de "Weights" son posiciones en "joint_names"
   * del header skin y se mapean por NOMBRE contra AvatarSkeleton
   * (verificado: mPelvis, mTorso, mChest, mNeck, mHead, mCollarLeft/Right,
   * mShoulderLeft/Right, mElbowLeft/Right, mWristLeft/Right, mHipLeft/Right,
   * mKneeLeft/Right, mAnkleLeft/Right y Bento mFace/mHand si existen en
   * avatar_skeleton.xml; nombre desconocido -> mPelvis). Nunca lanza.
   */
  private fun parseWeights(w: ByteArray, nVerts: Int, count: Int, tri: ByteBuffer, ctx: SkinCtx): FaceSkin? {
    return try {
      val nJ = ctx.jointBones.size
      if (nJ == 0 || nVerts <= 0 || count <= 0) return null
      val jA = IntArray(nVerts); val jB = IntArray(nVerts); val wB = FloatArray(nVerts)
      var idx = 0
      for (v in 0 until nVerts) {
        var b0 = 0; var f0 = -1f; var b1 = 0; var f1 = -1f; var nInf = 0
        var guard = 0
        while (guard < 12) {
          guard++
          if (idx >= w.size) break
          val joint = w[idx++].toInt() and 0xFF
          if (joint == 0xFF) break
          if (idx + 1 >= w.size) return null
          val inf = (w[idx].toInt() and 0xFF) or ((w[idx + 1].toInt() and 0xFF) shl 8)
          idx += 2
          var f = inf.toFloat() / 65535f
          if (f < 0.001f) f = 0.001f else if (f > 0.999f) f = 0.999f
          val jj = if (joint < nJ) joint else 0
          if (f >= f0) { b1 = b0; f1 = f0; b0 = jj; f0 = f }
          else if (f > f1) { b1 = jj; f1 = f }
          nInf++
          // 8.17: hasta 4 influencias por vértice (pares U8 joint + U16
          // peso, formato del visor oficial); si el exportador pone el
          // terminador 0xFF tras la 4ª, se consume para no desalinear
          // el próximo vértice (si no hay FF, el siguiente byte ya es
          // su primer joint). Se conservan las 2 de mayor peso,
          // normalizadas a suma 1.0 (aBoneIndices/aBoneWeights).
          if (nInf >= 4) {
            if (idx < w.size && w[idx] == 0xFF.toByte()) idx++
            break
          }
        }
        if (nInf == 0) { b0 = 0; f0 = 1f; b1 = 0; f1 = 0f }
        else {
          if (f1 < 0f) { f1 = 0f }
          val s = f0 + f1
          if (s <= 0f) { f0 = 1f; f1 = 0f } else { f0 /= s; f1 /= s }
        }
        jA[v] = b0; jB[v] = b1; wB[v] = f1
      }
      if (idx > w.size) return null
      // Compactar huesos a paleta sobre la sopa expandida.
      val palMap = HashMap<Int, Int>()
      val palBones = ArrayList<Int>()
      val palJoint = ArrayList<Int>()
      val maxBones = AvatarSkinning.MAX_BONES
      for (i in 0 until count) {
        val vi = tri.getShort(i * 2).toInt() and 0xffff
        if (vi >= nVerts) return null
        for (t in 0..1) {
          val joint = if (t == 0) jA[vi] else jB[vi]
          val bone = if (joint in 0 until nJ) ctx.jointBones[joint] else ctx.jointBones[0]
          if (!palMap.containsKey(bone)) {
            if (palBones.size >= maxBones) return null
            palMap[bone] = palBones.size
            palBones.add(bone)
            palJoint.add(joint)
          }
        }
      }
      val nP = palBones.size
      if (nP == 0 || nP > maxBones) return null
      val bones = IntArray(nP) { palBones[it] }
      val corr = FloatArray(nP * 16)
      val tmpBind = FloatArray(16)
      for (p in 0 until nP) {
        val joint = palJoint[p]
        val invOk = joint in 0 until nJ && ctx.invBind.size >= (joint + 1) * 16
        val bindOk = try { AvatarSkeleton.bindWorld(bones[p], tmpBind, 0) } catch (_: Throwable) { false }
        if (invOk && bindOk) {
          // corr = bindMundo * invBindMesh (marco SL).
          for (c in 0 until 4) for (r in 0 until 4) {
            var s = 0f
            for (k in 0 until 4) s += tmpBind[k * 4 + r] * ctx.invBind[joint * 16 + c * 4 + k]
            corr[p * 16 + c * 4 + r] = s
          }
        } else {
          for (k in 0 until 16) corr[p * 16 + k] = if (k % 5 == 0) 1f else 0f
        }
      }
      // 8.21: buffers GL siempre directos (regla Adreno: nada de wrap()).
      val idxBuf = ByteBuffer.allocateDirect(count * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
      val wgtBuf = ByteBuffer.allocateDirect(count * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
      for (i in 0 until count) {
        val vi = tri.getShort(i * 2).toInt() and 0xffff
        val c0 = palMap[if (jA[vi] in 0 until nJ) ctx.jointBones[jA[vi]] else ctx.jointBones[0]] ?: 0
        val c1 = palMap[if (jB[vi] in 0 until nJ) ctx.jointBones[jB[vi]] else ctx.jointBones[0]] ?: 0
        idxBuf.put(c0.toFloat()); idxBuf.put(c1.toFloat())
        val f = wB[vi]
        wgtBuf.put(1f - f); wgtBuf.put(f)
      }
      idxBuf.position(0); wgtBuf.position(0)
      FaceSkin(AvatarSkinWeights.SkinnedBuffers(idxBuf, wgtBuf, count), bones, corr)
    } catch (_: Throwable) { null }
  }

  private fun unpackFace(face: Map<*, *>, skinCtx: SkinCtx? = null): Face? {
    if (face.containsKey("NoGeometry")) return null
    val posBytes = face["Position"] as? ByteArray ?: return null
    val triBytes = face["TriangleList"] as? ByteArray ?: return null
    val nVerts = posBytes.size / 6
    if (nVerts !in 1..MAX_VERTICES_PER_FACE || triBytes.size < 6) return null
    val positionDomain = face["PositionDomain"] as? Map<*, *>
    // The mesh specification defaults an omitted position domain to [-0.5, 0.5].
    // 8.11: "Min"/"Max" o "min"/"max" según el exportador (ver domMinMax).
    val (minPL, maxPL) = domMinMax(positionDomain, 3)
    val minP = minPL ?: doubleArrayOf(-0.5, -0.5, -0.5)
    val maxP = maxPL ?: doubleArrayOf(0.5, 0.5, 0.5)
    val uvBytes = face["TexCoord0"] as? ByteArray ?: ByteArray(0)
    val uvDomain = face["TexCoord0Domain"] as? Map<*, *>
    val (minUvL, maxUvL) = domMinMax(uvDomain, 2)
    val minUv = minUvL ?: doubleArrayOf(0.0, 0.0)
    val maxUv = maxUvL ?: doubleArrayOf(1.0, 1.0)
    val normalBytes = face["Normal"] as? ByteArray ?: ByteArray(0)
    val indices = triBytes.size / 2
    val count = indices - indices % 3
    if (count <= 0 || count > 120000) return null
    // 8.21: buffers GL siempre directos (regla Adreno: nada de wrap()).
    val out = ByteBuffer.allocateDirect(count * 8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    val pb = ByteBuffer.wrap(posBytes).order(ByteOrder.LITTLE_ENDIAN)
    val nb = ByteBuffer.wrap(normalBytes).order(ByteOrder.LITTLE_ENDIAN)
    val ub = ByteBuffer.wrap(uvBytes).order(ByteOrder.LITTLE_ENDIAN)
    val ib = ByteBuffer.wrap(triBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until count) {
      val vi = ib.getShort(i * 2).toInt() and 0xffff
      if (vi >= nVerts) return null
      val px = u16(pb, vi * 6) / 65535.0 * (maxP[0] - minP[0]) + minP[0]
      val py = u16(pb, vi * 6 + 2) / 65535.0 * (maxP[1] - minP[1]) + minP[1]
      val pz = u16(pb, vi * 6 + 4) / 65535.0 * (maxP[2] - minP[2]) + minP[2]
      val nx: Double
      val ny: Double
      val nz: Double
      if (normalBytes.size >= (vi + 1) * 6) {
        nx = u16(nb, vi * 6) / 65535.0 * 2.0 - 1.0
        ny = u16(nb, vi * 6 + 2) / 65535.0 * 2.0 - 1.0
        nz = u16(nb, vi * 6 + 4) / 65535.0 * 2.0 - 1.0
      } else { nx = 0.0; ny = 0.0; nz = 1.0 }
      val uv = vi * 4
      val u = if (uvBytes.size >= uv + 4) u16(ub, uv) / 65535.0 * (maxUv[0] - minUv[0]) + minUv[0] else 0.0
      val v = if (uvBytes.size >= uv + 4) u16(ub, uv + 2) / 65535.0 * (maxUv[1] - minUv[1]) + minUv[1] else 0.0
      // 8.13: SIN multiplicar por NormalizedScale (verificado en el
      // visor oficial, indra/llmath/llvolume.cpp unpackVolumeFaces:
      // posiciones = u16/65535*(max-min)+min y las tangentes se
      // calculan subiendo al marco original y volviendo a bajar:
      // el render usa el dominio tal cual y el tamaño final lo pone
      // el Scale del prim). Multiplicar aquí por NormalizedScale
      // (tamaño original del modelo) + el Scale en drawMesh contaba
      // el tamaño DOS veces: muebles gigantes acostados.
      // 8.20: bind_shape_matrix YA NO se hornea aquí (posiciones ni
      // normales): el shader skinned la aplica vía uBindShapeMatrix
      // (arquitectura Lumiya). Hornearla + pasarla al shader la
      // aplicaría DOS veces (ropa estirada). La vía rígida de caras
      // con skin usa los vértices tal cual (bind casi siempre
      // identidad; antes era null y sin coste).
      var qx = px; var qy = py; var qz = pz
      var fnx = nx; var fny = ny; var fnz = nz
      // Simulator coordinates are Z-up; the renderer uses Y-up and negated region Y.
      out.put(qx.toFloat()).put(qz.toFloat()).put((-qy).toFloat())
      out.put(fnx.toFloat()).put(fnz.toFloat()).put((-fny).toFloat())
      out.put(u.toFloat()).put(v.toFloat())
    }
    out.position(0)
    // 8.15: pesos de skinning de la cara ("Weights" por vértice
    // original; ver parseWeights). Sin pesos o con paleta excesiva:
    // cara sin skin (vía rígida con hueso en el renderer).
    var fSkin: AvatarSkinWeights.SkinnedBuffers? = null
    var fBones: IntArray? = null
    var fCorr: FloatArray? = null
    if (skinCtx != null) {
      try {
        val wBytes = face["Weights"] as? ByteArray
        if (wBytes != null && wBytes.isNotEmpty()) {
          val fs = parseWeights(wBytes, nVerts, count, ib, skinCtx)
          if (fs != null) { fSkin = fs.bufs; fBones = fs.bones; fCorr = fs.corr }
        }
      } catch (_: Throwable) { fSkin = null; fBones = null; fCorr = null }
    }
    return Face(out, count, fSkin, fBones, fCorr)
  }

  // 8.11: Min/Max pueden llegar como List LLSD de Number, FloatArray /
  // DoubleArray o ByteArray de floats LE (según el exportador del mesh).
  private fun numbers(value: Any?, count: Int): DoubleArray? {
    if (value == null) return null
    if (value is DoubleArray) {
      if (value.size < count) return null
      return DoubleArray(count) { value[it] }
    }
    if (value is FloatArray) {
      if (value.size < count) return null
      return DoubleArray(count) { value[it].toDouble() }
    }
    if (value is ByteArray) {
      if (value.size < count * 4) return null
      return try {
        val bb = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
        DoubleArray(count) { bb.getFloat(it * 4).toDouble() }
      } catch (_: Throwable) { null }
    }
    val list = value as? List<*> ?: return null
    if (list.size < count) return null
    val result = DoubleArray(count)
    for (i in 0 until count) result[i] = (list[i] as? Number)?.toDouble() ?: return null
    return result
  }

  // 8.11: claves "Min"/"Max" o "min"/"max" según el exportador.
  private fun domMinMax(dom: Map<*, *>?, count: Int): Pair<DoubleArray?, DoubleArray?> {
    if (dom == null) return Pair(null, null)
    val mn = numbers(dom["Min"] ?: dom["min"], count)
    val mx = numbers(dom["Max"] ?: dom["max"], count)
    return Pair(mn, mx)
  }

  // 8.11: describe el valor crudo para el diagnóstico (tipo + contenido
  // acotado, sin volcar arrays enteros en el reporte).
  private fun describeRaw(v: Any?): String {
    return try {
      when (v) {
        null -> "null"
        is List<*> -> "List" + v.size + "=" + v.take(4).joinToString(",") { it.toString().take(14) }
        is ByteArray -> "ByteArray" + v.size
        is FloatArray -> "FloatArray" + v.size + "=" + v.take(4).joinToString(",")
        is DoubleArray -> "DoubleArray" + v.size + "=" + v.take(4).joinToString(",")
        is Map<*, *> -> "Map keys=" + v.keys.map { it.toString() }.sorted().joinToString(",").take(60)
        else -> v.javaClass.simpleName + "=" + v.toString().take(24)
      }
    } catch (_: Throwable) { "?" }
  }

  private fun u16(buffer: ByteBuffer, offset: Int): Double = (buffer.getShort(offset).toInt() and 0xffff).toDouble()

  /** Bounded LLSD binary reader; mesh headers and compressed LODs only need scalar/map/array/binary values. */
  private class LlsdBinary(private val data: ByteArray) {
    var position = 0
      private set
    private var nodes = 0

    init {
      // LLSD writers vary the case and spacing in this XML-style binary header.
      if (data.size >= 4 && data[0] == '<'.code.toByte() && data[1] == '?'.code.toByte()) {
        val close = (2 until minOf(data.size - 1, 128)).firstOrNull {
          data[it] == '?'.code.toByte() && data[it + 1] == '>'.code.toByte()
        }
        if (close != null) {
          val header = String(data, 0, close + 2, Charsets.US_ASCII).lowercase(Locale.US)
          require(header.contains("llsd") && header.contains("binary")) { "llsd-header" }
          position = close + 2
          while (position < data.size && (data[position] == 10.toByte() || data[position] == 13.toByte() || data[position] == 32.toByte() || data[position] == 9.toByte())) position++
        }
      }
    }

    fun read(): Any? = value(0)

    private fun value(depth: Int): Any? {
      require(depth < 32 && ++nodes < 250000) { "llsd-limite" }
      val marker = byte().toInt().toChar()
      return when (marker) {
        '!' -> null
        '0' -> false
        '1' -> true
        'i' -> int32()
        'r' -> java.lang.Double.longBitsToDouble(int64())
        'u' -> uuid()
        's', 'l', 'k' -> string()
        'd' -> java.lang.Double.longBitsToDouble(int64())
        'b' -> binary()
        '[' -> {
          val count = int32()
          require(count in 0..200000) { "llsd-array-count=$count" }
          val out = ArrayList<Any?>()
          repeat(count) { out.add(value(depth + 1)) }
          require(byte().toInt().toChar() == ']') { "llsd-array" }
          out
        }
        '{' -> {
          val count = int32()
          require(count in 0..200000) { "llsd-map-count=$count" }
          val out = LinkedHashMap<String, Any?>()
          repeat(count) {
            require(byte().toInt().toChar() == 'k') { "llsd-map-key" }
            out[string()] = value(depth + 1)
          }
          require(byte().toInt().toChar() == '}') { "llsd-map" }
          out
        }
        else -> throw IllegalArgumentException("llsd-marker=${marker.code}")
      }
    }

    private fun string(): String {
      val len = int32()
      require(len in 0..MAX_MESH_BYTES && position + len <= data.size) { "llsd-string-len=$len" }
      val result = String(data, position, len, Charsets.UTF_8)
      position += len
      return result
    }

    private fun binary(): ByteArray {
      val len = int32()
      require(len in 0..MAX_DECOMPRESSED_BYTES && position + len <= data.size) { "llsd-binary-len=$len" }
      val result = data.copyOfRange(position, position + len)
      position += len
      return result
    }

    private fun uuid(): String {
      require(position + 16 <= data.size) { "llsd-uuid" }
      val b = data.copyOfRange(position, position + 16)
      position += 16
      val h = b.joinToString("") { "%02x".format(it.toInt() and 255) }
      return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20)
    }

    private fun byte(): Byte {
      require(position < data.size) { "llsd-eof" }
      return data[position++]
    }

    private fun int32(): Int {
      require(position + 4 <= data.size) { "llsd-i32" }
      val n = ((data[position].toInt() and 255) shl 24) or ((data[position + 1].toInt() and 255) shl 16) or
        ((data[position + 2].toInt() and 255) shl 8) or (data[position + 3].toInt() and 255)
      position += 4
      return n
    }

    private fun int64(): Long {
      require(position + 8 <= data.size) { "llsd-i64" }
      var n = 0L
      repeat(8) { n = (n shl 8) or (data[position++].toLong() and 255L) }
      return n
    }
  }
}
